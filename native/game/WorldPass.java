package dev.nacre.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeLibrariesBootstrap;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuBackend;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import dev.nacre.MetalWorld;
import dev.nacre.metal.NacreFrame;
import dev.nacre.metal.NacreBackend;
import java.util.Collection;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.PreferredGraphicsApi;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.environment.WaterFogEnvironment;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(NativeLibrariesBootstrap.class)
abstract class Libraries {
    @Inject(method = "tryLoadingVulkan", at = @At("HEAD"), cancellable = true)
    private static void nacre$skipUnusedLoader(CallbackInfoReturnable<Boolean> callback) {
        callback.setReturnValue(false);
    }
}

@Mixin(FrontendRenderPass.class)
abstract class IndirectLayout {
    @Redirect(method = "drawIndexedIndirect", at = @At(value = "FIELD",
            target = "Lorg/lwjgl/vulkan/VkDrawIndexedIndirectCommand;SIZEOF:I"))
    private int nacre$indexedStride() {
        return NacreFrame.INDEXED_BYTES;
    }

    @Redirect(method = "drawIndirect", at = @At(value = "FIELD",
            target = "Lorg/lwjgl/vulkan/VkDrawIndirectCommand;SIZEOF:I"))
    private int nacre$drawStride() {
        return NacreFrame.DRAW_BYTES;
    }
}

@Mixin(PreferredGraphicsApi.class)
abstract class Host {
    @Inject(method = "getBackendsToTry", at = @At("HEAD"), cancellable = true)
    private void nacre$metalOnly(CallbackInfoReturnable<GpuBackend[]> callback) {
        callback.setReturnValue(new GpuBackend[]{new NacreBackend()});
    }
}

@Mixin(RenderRegionManager.class)
abstract class Upload {
    @Inject(method = "uploadResults(Ljava/util/Collection;Lnet/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager;)V",
            at = @At("HEAD"), cancellable = true)
    private void nacre$upload(Collection<BuilderTaskOutput> outputs, UniformBufferManager uniforms, CallbackInfo callback) {
        MetalWorld.upload(outputs);
        callback.cancel();
    }
}

@Mixin(RenderSection.class)
abstract class Unload {
    @Inject(method = "delete", at = @At("HEAD"))
    private void nacre$remove(CallbackInfo callback) {
        MetalWorld.remove((RenderSection) (Object) this);
    }
}

@Mixin(DefaultChunkRenderer.class)
abstract class Terrain {
    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void nacre$replaceTerrain(CallbackInfo callback) {
        callback.cancel();
    }
}

@Mixin(RenderSectionManager.class)
abstract class Visibility {
    @Shadow protected abstract float getSearchDistance(FogParameters fog);

    @Inject(method = "finalizeRenderLists", at = @At("RETURN"))
    private void nacre$visibleSections(Camera camera, Viewport viewport, FogParameters fog, boolean outside,
                                       CallbackInfo callback) {
        MetalWorld.visibility(((RenderSectionManager) (Object) this).getRenderLists(), getSearchDistance(fog));
    }

    @Inject(method = "connectNeighborNodes", at = @At("HEAD"))
    private void nacre$newSection(RenderSection section, CallbackInfo callback) {
        MetalWorld.added(section);
    }

    @Inject(method = "updateSectionInfo", at = @At("HEAD"))
    private void nacre$emptySections(RenderSection section, BuiltSectionInfo info, CallbackInfoReturnable<Integer> callback) {
        MetalWorld.built(section, info);
    }
}

@Mixin(WaterFogEnvironment.class)
abstract class WaterFog {
    @Inject(method = "setupFog", at = @At("RETURN"))
    private void nacre$water(FogData fog, Camera camera, ClientLevel level, float range, DeltaTracker delta,
                             CallbackInfo callback) {
        if (MetalWorld.post) {
            fog.environmentalStart = range;
            fog.environmentalEnd = range + 1f;
        }
    }
}

@Mixin(LevelRenderer.class)
abstract class WorldPass {
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow @Final private EntityRenderDispatcher entityRenderDispatcher;
    @Shadow @Final private RenderBuffers renderBuffers;

    @Inject(method = "submitEntities", at = @At("HEAD"))
    private void nacre$directionalShadows(CallbackInfo callback) {
        MetalWorld.secondary.prepare(levelRenderState, entityRenderDispatcher, renderBuffers.stagedVertexBuffer());
        if (!MetalWorld.entityShadows(levelRenderState)) return;
        for (var entity : levelRenderState.entityRenderStates) entity.shadowPieces.clear();
    }

    @WrapOperation(method = "lambda$addMainPass$0", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass(Ljava/util/"
                    + "function/Supplier;Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout;Lcom/mojang/"
                    + "renderpearl/api/textures/GpuTextureView;Ljava/util/Optional;Lcom/mojang/renderpearl/"
                    + "api/textures/GpuTextureView;Ljava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/"
                    + "commands/RenderPass;"))
    private RenderPass nacre$world(CommandEncoder encoder, Supplier<String> label, RenderPassLayout layout,
            GpuTextureView color, Optional<Vector4fc> clear, GpuTextureView depth, OptionalDouble clearDepth,
            Operation<RenderPass> original, @Local(index = 10) RenderTarget target) {
        MetalWorld.render(target, levelRenderState);
        return original.call(encoder, label, layout, color, Optional.empty(), depth, OptionalDouble.empty());
    }

    @Inject(method = "executeClassicTransparency", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;renderGroup("
                    + "Lnet/minecraft/client/renderer/chunk/ChunkSectionLayerGroup;Lcom/mojang/renderpearl/api/commands/RenderPass;"
                    + "Lcom/mojang/renderpearl/api/textures/GpuSampler;Lcom/mojang/renderpearl/api/textures/GpuTextureView;"
                    + "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender$ImprovedFogTextures;ZZ)V"))
    private void nacre$translucent(CallbackInfo callback) {
        NacreFrame.interrupt(MetalWorld::translucent);
    }

    @Inject(method = "executeOit", at = @At("HEAD"))
    private void nacre$oit(CallbackInfo callback) {
        MetalWorld.translucent();
    }

    @ModifyReturnValue(method = {"shouldRenderSky", "shouldRenderClouds"}, at = @At("RETURN"))
    private boolean nacre$sky(boolean original) {
        return false;
    }

    @Inject(method = "resetLevelRenderData", at = @At("HEAD"))
    private void nacre$reset(CallbackInfo callback) {
        MetalWorld.reset();
    }
}
