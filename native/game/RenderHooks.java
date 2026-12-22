package dev.nacre.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.CrossFrameResourcePool;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.nacre.metal.WorldFrame;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.*;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Modified for Nacre to coordinate render scaling with the world pass. See NOTICE.
@Mixin(GameRenderer.class)
abstract class RenderHooks {
    @Shadow @Final private Minecraft minecraft;
    @Shadow @Final private GameRenderState gameRenderState;
    @Shadow @Final private RenderTarget mainRenderTarget;
    @Shadow @Final private RenderTarget hud3DTarget;
    @Shadow @Final private CrossFrameResourcePool resourcePool;
    @Shadow @Final private List<PostChain> appliedPostEffects;
    @Unique private Runnable nacre$restoreUniforms;

    @Inject(method = "resize", at = @At("HEAD"))
    private void nacre$resize(int width, int height, CallbackInfo ci) {
        WorldFrame.restore(mainRenderTarget);
    }

    @Inject(method = "render", at = @At("HEAD"))
    private void nacre$prepare(CallbackInfo ci) {
        WorldFrame.prepare(minecraft, mainRenderTarget, hud3DTarget, resourcePool, gameRenderState.shouldRenderLevel);
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/GlobalSettingsUniform;update(IIDJFILnet/minecraft/world/phys/Vec3;Z)V"))
    private void nacre$screenSize(GlobalSettingsUniform uniform, int width, int height, double glint, long time,
                                  float partial, int blur, Vec3 camera, boolean rgss, Operation<Void> update) {
        if (WorldFrame.scaled()) {
            nacre$restoreUniforms = () -> update.call(uniform, width, height, glint, time, partial, blur, camera, rgss);
            update.call(uniform, WorldFrame.width(), WorldFrame.height(), glint, time, partial, blur, camera, rgss);
        } else {
            update.call(uniform, width, height, glint, time, partial, blur, camera, rgss);
        }
    }

    @Inject(method = "render", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/GameRenderer;renderLevel()V"))
    private void nacre$begin(CallbackInfo ci) {
        WorldFrame.begin(mainRenderTarget, gameRenderState.guiRenderState.clearColorOverride);
    }

    @Inject(method = "renderLevel", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/GameRenderer;render3dHud(Lnet/minecraft/client/renderer/state/level/CameraRenderState;" +
        "Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lnet/minecraft/client/renderer/state/OptionsRenderState;Z)V"))
    private void nacre$resolve(CallbackInfo ci) {
        WorldFrame.beforeHand(mainRenderTarget);
    }

    @WrapOperation(method = "render3dHud", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lnet/minecraft/client/renderer/Projection;)" +
        "Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"))
    private GpuBufferSlice nacre$hand(ProjectionMatrixBuffer buffer, Projection projection, Operation<GpuBufferSlice> original) {
        if (!WorldFrame.temporal()) return original.call(buffer, projection);
        return buffer.getBuffer(WorldFrame.hand(projection.getMatrix(new Matrix4f())));
    }

    @Inject(method = "render", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/fog/FogRenderer;endFrame()V"))
    private void nacre$compose(CallbackInfo ci) {
        WorldFrame.end(mainRenderTarget, appliedPostEffects.isEmpty() ? mainRenderTarget : hud3DTarget);
        if (nacre$restoreUniforms != null) {
            nacre$restoreUniforms.run();
            nacre$restoreUniforms = null;
        }
    }
}

// Submit the same jittered matrix to Sodium's projection capture and to RenderPearl.
@Mixin(value = GameRenderer.class, priority = 1500)
abstract class ProjectionHook {
    @Shadow @Final private ProjectionMatrixBuffer levelProjectionMatrixBuffer;
    @Shadow @Final private GameRenderState gameRenderState;

    @WrapOperation(method = "renderLevel", at = @At(value = "INVOKE", ordinal = 0, target =
        "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)" +
        "Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"))
    private GpuBufferSlice nacre$upload(ProjectionMatrixBuffer slot, Matrix4f projection, Operation<GpuBufferSlice> upload) {
        if (slot == levelProjectionMatrixBuffer)
            projection = WorldFrame.camera(projection, gameRenderState.levelRenderState.cameraRenderState);
        return upload.call(slot, projection);
    }
}

@Mixin(LevelRenderer.class)
abstract class CoverageHook {
    @Shadow @Final private GameRenderer gameRenderer;

    @Inject(method = "executeClassicTransparency", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;executeTranslucentAfterTerrain(" +
        "Lcom/mojang/renderpearl/api/commands/RenderPass;)V"))
    private void nacre$particles(CallbackInfo ci) {
        WorldFrame.translucentBoundary(gameRenderer.mainRenderTarget());
    }
}
