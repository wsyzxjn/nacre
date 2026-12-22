package dev.nacre.metal;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Optional allocation reductions in the chunk workers. Only specialize the 26.4 call sites we recognize. */
public final class WorkerHooks implements IMixinConfigPlugin {
    @Override
    public boolean shouldApplyMixin(String target, String name) {
        String knob = switch (name.substring(name.lastIndexOf('.') + 1)) {
            case "PaletteScope" -> "PaletteScratch";
            case "SoundPriority" -> "ThreadQos";
            case "ModelCallbacks" -> "SodiumBlockCallbacks";
            case "FluidScope", "FluidContext" -> "FluidCallbacks";
            default -> null;
        };
        return knob == null || !Boolean.getBoolean("nacre.disable" + knob);
    }

    @Override
    public void postApply(String target, ClassNode node, String name, IMixinInfo info) {
        if (name.endsWith(".ModelCallbacks")) hoistCallbacks(node);
        if (name.endsWith(".PaletteScope")) scratchAllocation(node);
    }

    // Move the two method-reference factories from the block loop to the renderer constructor.
    // Their sole capture is this. The underlying virtual dispatch is still Sodium's.
    private static void hoistCallbacks(ClassNode node) {
        var constructors = node.methods.stream().filter(m -> m.name.equals("<init>")).toList();
        if (constructors.size() != 1) return;
        var constructor = constructors.getFirst();
        var returns = java.util.stream.Stream.of(constructor.instructions.toArray())
                .filter(i -> i.getOpcode() == Opcodes.RETURN).toList();
        if (returns.size() != 1) return;
        for (var method : node.methods) {
            if (!method.name.equals("renderModel")) continue;
            for (var instruction : method.instructions.toArray()) {
                if (!(instruction instanceof InvokeDynamicInsnNode call)
                        || !call.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory")
                        || call.bsmArgs.length != 3 || !(call.bsmArgs[1] instanceof Handle impl)
                        || !(impl.getName().equals("bufferDefaultModel") || impl.getName().equals("isFaceCulled"))
                        || !call.desc.startsWith("(L" + node.name + ";)L")) continue;
                var receiver = call.getPrevious();
                while (receiver != null && receiver.getOpcode() < 0) receiver = receiver.getPrevious();
                if (!(receiver instanceof VarInsnNode load) || load.getOpcode() != Opcodes.ALOAD || load.var != 0) continue;
                String field = "nacre$" + impl.getName();
                if (node.fields.stream().anyMatch(existing -> existing.name.equals(field))) continue;
                String type = Type.getReturnType(call.desc).getDescriptor();
                node.fields.add(new FieldNode(Opcodes.ACC_FINAL | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_PRIVATE,
                        field, type, null, null));
                method.instructions.set(call,new FieldInsnNode(Opcodes.GETFIELD,node.name,field,type));
                var init = new InsnList();
                init.add(new VarInsnNode(Opcodes.ALOAD,0));
                init.add(new InsnNode(Opcodes.DUP));
                init.add(call);
                init.add(new FieldInsnNode(Opcodes.PUTFIELD,node.name,field,type));
                constructor.instructions.insertBefore(returns.getFirst(),init);
                constructor.maxStack = Math.max(2,constructor.maxStack);
            }
        }
    }

    // Keep the game's palette conversion, replace only the int[] filled by BitStorage.unpack.
    private static void scratchAllocation(ClassNode node) {
        for (var method : node.methods) {
            if (!method.name.equals("reencodeContents")) continue;
            for (var op : method.instructions.toArray()) {
                if (!(op instanceof IntInsnNode array) || op.getOpcode() != Opcodes.NEWARRAY || array.operand != Opcodes.T_INT)
                    continue;
                if (!(op.getPrevious() instanceof MethodInsnNode length) || !length.name.equals("getSize")
                        || !length.owner.equals("net/minecraft/util/BitStorage")) continue;
                method.instructions.set(op, new MethodInsnNode(Opcodes.INVOKESTATIC,
                        "dev/nacre/metal/PaletteBuffer","acquire","(I)[I",false));
                return;
            }
        }
    }

    @Override public void onLoad(String name) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String target, ClassNode node, String name, IMixinInfo info) {}
}
