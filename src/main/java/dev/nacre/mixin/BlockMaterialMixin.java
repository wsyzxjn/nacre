package dev.nacre.mixin;

import dev.nacre.TerrainMaterial;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.BlockRenderer;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import com.llamalad7.mixinextras.sugar.Local;

@Mixin(BlockRenderer.class)
abstract class BlockMaterialMixin {
    @Unique private int nacre$material;

    @Inject(method = "renderModel", at = @At("HEAD"))
    private void nacre$classify(CallbackInfo callback, @Local(argsOnly = true) BlockState state) {
        nacre$material = TerrainMaterial.block(state);
    }

    @ModifyArg(method = "bufferQuad", index = 1, at = @At(value = "INVOKE",
        target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/vertex/builder/ChunkMeshBufferBuilder;push([Lnet/caffeinemc/mods/sodium/client/render/chunk/vertex/format/ChunkVertexEncoder$Vertex;I)V"))
    private int nacre$encode(int bits) {
        return bits | nacre$material;
    }
}
