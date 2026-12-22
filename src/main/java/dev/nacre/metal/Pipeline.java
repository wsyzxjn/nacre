package dev.nacre.metal;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.*;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline.CreateInfo;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.EnumMap;
import java.util.HashMap;

final class Pipeline implements BackendRenderPipeline {
    // The enum values sent here are the platform-independent Metal compare operation codes.
    private static int compare(CompareOp op) {
        return switch (op) {
            case NEVER_PASS -> 0;
            case LESS_THAN -> 1;
            case EQUAL -> 2;
            case LESS_THAN_OR_EQUAL -> 3;
            case GREATER_THAN -> 4;
            case NOT_EQUAL -> 5;
            case GREATER_THAN_OR_EQUAL -> 6;
            case ALWAYS_PASS -> 7;
        };
    }

    record Depth(CompareOp test, boolean write, StencilTest stencil) {
        private static void face(int[] values, int first, StencilTest.PerFace face) {
            values[first] = compare(face.compare());
            values[first + 1] = face.fail().ordinal();
            values[first + 2] = face.depthFail().ordinal();
            values[first + 3] = face.pass().ordinal();
            values[first + 4] = Byte.toUnsignedInt(face.compareMask());
            values[first + 5] = Byte.toUnsignedInt(face.writeMask());
        }
        long make() {
            int[] faces = null;
            if (stencil != null) {
                faces = new int[12];
                face(faces, 0, stencil.front());
                face(faces, 6, stencil.back());
            }
            return Bridge.depth(compare(test), write, faces);
        }
    }

    private final Driver driver;
    final Bindings bindings;
    final String name;
    final PrimitiveTopology topology;
    final int mode;
    final boolean cull, wire;
    private final DepthStencilState tests;
    private final EnumMap<ShaderType, Shader.Source> sources = new EnumMap<>(ShaderType.class);
    private final HashMap<Depth, Long> states = new HashMap<>();
    private final long graphics;
    private final Depth withDepth, withoutDepth, combined, stencilOnly;
    private boolean closed;

    Pipeline(Driver driver, CreateInfo info) {
        this.driver = driver;
        name = info.name();
        topology = info.primitiveTopology();
        mode = switch (topology) {
            case POINTS -> 0;
            case DEBUG_LINES -> 1;
            case DEBUG_LINE_STRIP -> 2;
            case TRIANGLES, QUADS, LINES, TRIANGLE_FAN -> 3;
            case TRIANGLE_STRIP -> 4;
        };
        cull = info.cull();
        wire = info.polygonMode() == PolygonMode.WIREFRAME;
        tests = info.depthStencilState();
        bindings = new Bindings(info.uniforms());
        var stencil = tests == null ? null : tests.stencilTest();
        var compare = tests == null ? CompareOp.ALWAYS_PASS : tests.depthTest();
        withDepth = new Depth(compare, tests != null && tests.writeDepth(), null);
        withoutDepth = new Depth(CompareOp.ALWAYS_PASS, false, null);
        combined = stencil == null ? withDepth : new Depth(compare, withDepth.write, stencil);
        stencilOnly = stencil == null ? withoutDepth : new Depth(CompareOp.ALWAYS_PASS, false, stencil);
        long vertex = 0, fragment = 0;
        try {
            for (var module : info.shaders()) {
                var source = Shader.translate(module, bindings, topology == PrimitiveTopology.POINTS);
                if (sources.containsKey(module.type())) throw new IllegalArgumentException("Duplicate shader stage");
                long function = driver.functions.retain(source);
                sources.put(module.type(), source);
                if (module.type() == ShaderType.VERTEX) vertex = function;
                else fragment = function;
            }
            if (vertex == 0) throw new IllegalArgumentException("Missing vertex function");
            graphics = Bridge.graphics(name, vertex, fragment, recipe(info));
        } catch (RuntimeException | Error ex) {
            sources.values().forEach(driver.functions::drop);
            throw ex;
        }
    }

    // Layout is read by graphics() once. Color slots follow the subpass, not the layout array.
    private int[] recipe(CreateInfo info) {
        IntArrayList data = new IntArrayList();
        var subpass = info.subpass();
        var colors = subpass.colorAttachments();
        data.add(mode);
        data.add(info.vertexBuffers().size());
        data.add(info.attribBindings().size());
        data.add(colors.size());
        for (var buffer : info.vertexBuffers()) {
            data.add(Bindings.VERTICES + buffer.bufferSlot());
            data.add(buffer.stride());
            data.add(buffer.stepRate());
        }
        for (var input : info.attribBindings()) {
            data.add(input.location());
            data.add(Bindings.VERTICES + input.bufferSlot());
            data.add(Formats.attribute(input.format()));
            data.add(input.offset());
        }
        var formats = subpass.renderPassLayout().attachmentFormats();
        for (int i = 0; i < colors.size(); i++) {
            int slot = Byte.toUnsignedInt(colors.getByte(i));
            var state = i < info.colorTargetStates().size() ? info.colorTargetStates().get(i) : null;
            int format = slot < formats.size() && state != null ? Formats.pixel(formats.get(slot)) : 0;
            data.add(format);
            if (format == 0) continue;
            data.add(state.writeMask());
            var blend = state.blendFunction();
            data.add(blend.isPresent() ? 1 : 0);
            if (blend.isPresent()) {
                for (var eq : new BlendEquation[]{blend.get().color(), blend.get().alpha()}) {
                    data.add(eq.op().ordinal());
                    data.add(eq.sourceFactor().ordinal());
                    data.add(eq.destFactor().ordinal());
                }
            }
        }
        return data.toIntArray();
    }

    private Depth attachment(GpuFormat format) {
        if (format == null) return withoutDepth;
        if (format.hasStencilAspect()) return format.hasDepthAspect() ? combined : stencilOnly;
        return withDepth;
    }

    void apply(GpuFormat format) {
        var depth = attachment(format);
        long state = states.computeIfAbsent(depth, driver.depths::retain);
        int reference = depth.stencil == null ? -1 : Byte.toUnsignedInt(depth.stencil.front().reference());
        Bridge.program(graphics, state, reference, cull, wire,
                tests == null ? 0 : tests.depthBiasConstant(), tests == null ? 0 : tests.depthBiasScaleFactor());
    }

    @Override public boolean isClosed() { return closed; }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        Bridge.release(graphics);
        states.keySet().forEach(driver.depths::drop);
        sources.values().forEach(driver.functions::drop);
    }
}
