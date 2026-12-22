package dev.nacre.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.nacre.TerrainMaterial;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.DefaultFluidRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.material.Material;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.builder.ChunkMeshBufferBuilder;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(DefaultFluidRenderer.class)
abstract class FluidMaterialMixin {
    @Unique private int nacre$material;

    @Inject(method = "render", at = @At("HEAD"))
    private void nacre$classify(CallbackInfo callback, @Local(argsOnly = true) FluidState fluid) {
        nacre$material = fluid.is(Fluids.WATER) ? TerrainMaterial.WATER
                : fluid.createLegacyBlock().getLightEmission() > 0 ? TerrainMaterial.EMISSIVE : 0;
    }

    @WrapOperation(method = "writeQuad", at = @At(value = "INVOKE",
        target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/vertex/builder/ChunkMeshBufferBuilder;push([Lnet/caffeinemc/mods/sodium/client/render/chunk/vertex/format/ChunkVertexEncoder$Vertex;Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/material/Material;)V"))
    private void nacre$encode(ChunkMeshBufferBuilder builder, ChunkVertexEncoder.Vertex[] vertices,
            Material material, Operation<Void> original, @Local(argsOnly = true) boolean flip) {
        if (nacre$material != 0) {
            int tag = nacre$material == TerrainMaterial.WATER && flip ? TerrainMaterial.WATER_INNER : nacre$material;
            builder.push(vertices, material.bits() | tag);
        }
        else original.call(builder, vertices, material);
    }
}
