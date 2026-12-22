package dev.nacre.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.serialization.DataResult;
import dev.nacre.metal.FluidBinding;
import dev.nacre.metal.PaletteBuffer;
import java.util.IdentityHashMap;
import net.caffeinemc.mods.sodium.client.gpu.arena.ArenaAggregator;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.BlockRenderer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlockRenderer.class)
abstract class ModelCallbacks {}

// Modified for Nacre to scope palette storage to one conversion. See NOTICE.
@Mixin(PalettedContainer.class)
abstract class PaletteScope<T> {
    @WrapMethod(method = "pack")
    private PalettedContainerRO.PackedData<T> nacre$pack(Strategy<T> strategy, Operation<PalettedContainerRO.PackedData<T>> op) {
        PaletteBuffer.enter();
        try { return op.call(strategy); }
        finally { PaletteBuffer.leave(); }
    }

    @WrapMethod(method = "unpack")
    private static <T> DataResult<PalettedContainer<T>> nacre$unpack(Strategy<T> strategy,
            PalettedContainerRO.PackedData<T> data, Operation<DataResult<PalettedContainer<T>>> op) {
        PaletteBuffer.enter();
        try { return op.call(strategy,data); }
        finally { PaletteBuffer.leave(); }
    }
}

@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.fabric.render.FluidRendererImpl$DefaultRenderContext", remap = false)
abstract class FluidContext implements FluidBinding {
    @Unique private ScopedValue<Object> nacre$key;
    @Unique private ScopedValue.Carrier nacre$carrier;

    @Override public ScopedValue.Carrier nacre$bind(ScopedValue<Object> key) {
        if (nacre$key != key) {
            nacre$carrier = ScopedValue.where(key,this);
            nacre$key = key;
        }
        return nacre$carrier;
    }
}

@Pseudo
@Mixin(targets = "net.fabricmc.fabric.impl.client.rendering.fluid.FluidRenderingImpl", remap = false)
abstract class FluidScope {
    @Unique private static ScopedValue.Carrier nacre$defaultFluid;

    @WrapOperation(method = "render", at = @At(value = "INVOKE",
            target = "Ljava/lang/ScopedValue;where(Ljava/lang/ScopedValue;Ljava/lang/Object;)Ljava/lang/ScopedValue$Carrier;"),
            require = 0)
    private static ScopedValue.Carrier nacre$binding(ScopedValue<Object> key, Object renderer, Operation<ScopedValue.Carrier> op) {
        return renderer instanceof FluidBinding cache ? cache.nacre$bind(key) : op.call(key,renderer);
    }

    @WrapOperation(method = "renderVanillaDefault", at = @At(value = "INVOKE",
            target = "Ljava/lang/ScopedValue;where(Ljava/lang/ScopedValue;Ljava/lang/Object;)Ljava/lang/ScopedValue$Carrier;"),
            require = 0)
    private static ScopedValue.Carrier nacre$defaults(ScopedValue<Object> key, Object value, Operation<ScopedValue.Carrier> op) {
        if (value != null) return op.call(key,value);
        if (nacre$defaultFluid == null) nacre$defaultFluid = op.call(key,null);
        return nacre$defaultFluid;
    }
}

@Mixin(value = ArenaAggregator.class, remap = false)
abstract class ArenaBudget {
    @Shadow @Final private GpuBuffer[] freeBuffers;
    @Shadow private int freeBufferCount;
    @Unique private final IdentityHashMap<GpuBuffer,Long> nacre$free = new IdentityHashMap<>();

    @Inject(method = "releaseBufferForReuse", at = @At("RETURN"))
    private void nacre$retire(GpuBuffer buffer, CallbackInfo ci) {
        if (!buffer.isClosed()) nacre$free.put(buffer,System.nanoTime());
        nacre$trim();
    }

    @Inject(method = "update", at = @At("TAIL"))
    private void nacre$age(CallbackInfo ci) { nacre$trim(); }

    @Unique private void nacre$trim() {
        if (freeBufferCount == 0) {
            nacre$free.clear();
            return;
        }
        long now = System.nanoTime();
        long total = 0;
        for (int i = 0; i < freeBuffers.length; ++i) {
            var buffer = freeBuffers[i];
            if (buffer == null) continue;
            Long released = nacre$free.get(buffer);
            if (released == null) nacre$free.put(buffer,now);
            else if (now - released >= 10_000_000_000L) {
                nacre$evict(i);
                continue;
            }
            total += buffer.size();
        }
        while (total > 64L << 20) {
            int max = -1;
            for (int i = 0; i < freeBuffers.length; ++i) {
                if (freeBuffers[i] != null && (max < 0 || freeBuffers[i].size() > freeBuffers[max].size())) max = i;
            }
            total -= freeBuffers[max].size();
            nacre$evict(max);
        }
        if (nacre$free.size() > freeBufferCount) nacre$free.keySet().retainAll(java.util.Arrays.asList(freeBuffers));
    }

    @Unique private void nacre$evict(int i) {
        var buffer = freeBuffers[i];
        freeBuffers[i] = null;
        --freeBufferCount;
        nacre$free.remove(buffer);
        buffer.close();
    }
}
