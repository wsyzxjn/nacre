package dev.nacre.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import dev.nacre.MetalWorld;
import dev.nacre.SceneLights;
import dev.nacre.VisualOptions;
import dev.nacre.VisualProfile;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelExtractor.class)
abstract class LightExtraction {
    @Shadow @Final private LevelRenderer levelRenderer;
    @Shadow @Final private LevelRenderState levelRenderState;

    @Inject(method = "extractVisibleEntities", at = @At("HEAD"))
    private void nacre$begin(CallbackInfo callback) {
        MetalWorld.lights.begin();
        MetalWorld.motion.begin();
        MetalWorld.secondary.begin();
    }

    @Inject(method = "isEntityVisible", at = @At("RETURN"))
    private void nacre$light(Entity entity, Frustum frustum, double eyeX, double eyeY, double eyeZ, float partial,
                             long fade, CallbackInfoReturnable<Boolean> callback) {
        MetalWorld.lights.consider(entity, eyeX, eyeY, eyeZ, partial);
        MetalWorld.motion.consider(entity, eyeX, eyeY, eyeZ, partial);
        if (!callback.getReturnValueZ()) MetalWorld.secondary.consider(entity, eyeX, eyeY, eyeZ, partial);
    }

    @Inject(method = "extract", at = @At("RETURN"))
    private void nacre$finish(DeltaTracker tracker, Camera camera, float partial, CallbackInfo callback) {
        MetalWorld.lights.finish(levelRenderState);
        MetalWorld.secondary.extract(levelRenderState, camera, levelRenderer.entityRenderDispatcher());
    }
}

@Mixin(EntityRenderer.class)
abstract class ItemGlow {
    @ModifyReturnValue(method = "getBlockLightLevel", at = @At("RETURN"))
    private int nacre$emission(int light, Entity entity) {
        if (entity instanceof ItemEntity dropped && VisualOptions.current().advanced().contains(VisualProfile.Feature.DYNAMIC_LIGHTS))
            return Math.max(light, SceneLights.emission(dropped.getItem()));
        return light;
    }
}

@Mixin(PreparedRenderType.class)
abstract class EntityGeometry {
    @Inject(method = "draw", at = @At("RETURN"))
    private void nacre$geometry(StagedVertexBuffer.ExecuteInfo draw, RenderPass pass, RenderPipeline pipeline,
                                CallbackInfo callback) {
        if (!MetalWorld.capturingModels() || draw.topology() != PrimitiveTopology.QUADS || draw.indexCount() <= 0
                || pipeline.getVertexFormatBinding(0) != DefaultVertexFormat.ENTITY
                || pipeline.getDepthStencilState() == null || !pipeline.getDepthStencilState().writeDepth()) return;
        for (var texture : ((PreparedRenderType) (Object) this).textures()) {
            if (texture.name().equals("Sampler0")) {
                MetalWorld.model(draw, texture.textureView().texture());
                return;
            }
        }
    }
}
