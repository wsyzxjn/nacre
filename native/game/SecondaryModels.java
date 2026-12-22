package dev.nacre;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.GpuTexture;
import java.util.ArrayList;
import net.minecraft.client.Camera;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.AABB;

public final class SecondaryModels {
    private record Candidate(LivingEntity entity, float partial) {}
    private record Model(EntityRenderState state, int channels) {}
    private record Draw(StagedVertexBuffer.Draw draw, GpuTexture texture, int channels) {}

    private final ArrayList<Candidate> candidates = new ArrayList<>();
    private final ArrayList<Model> models = new ArrayList<>();
    private final ArrayList<Draw> draws = new ArrayList<>();
    private final SubmitNodeStorage nodes = new SubmitNodeStorage();
    private final PoseStack poses = new PoseStack();
    private boolean enabled;

    public void begin() {
        candidates.clear();
        models.clear();
        draws.clear();
        var features = VisualOptions.current().advanced();
        enabled = features.contains(VisualProfile.Feature.ENTITY_REFLECTIONS) || features.contains(VisualProfile.Feature.ENTITY_SHADOWS)
                || features.contains(VisualProfile.Feature.LOCAL_SHADOWS) && features.contains(VisualProfile.Feature.DYNAMIC_LIGHTS);
    }

    public void consider(Entity entity, double eyeX, double eyeY, double eyeZ, float partial) {
        if (!enabled || !(entity instanceof LivingEntity living) || entity instanceof LocalPlayer
                || entity.isInvisible() || entity.isSpectator() || entity.distanceToSqr(eyeX, eyeY, eyeZ) > 48 * 48
                || !entity.shouldRender(eyeX, eyeY, eyeZ)) return;
        candidates.add(new Candidate(living, partial));
    }

    public void extract(LevelRenderState level, Camera camera, EntityRenderDispatcher dispatcher) {
        if (candidates.isEmpty()) return;
        var frustum = camera.getCullFrustum();
        boolean underwater = camera.getFogType() == FogType.WATER;
        boolean reflect = MetalWorld.reflections(underwater);
        boolean local = MetalWorld.lights.castsShadows();
        var shadow = MetalWorld.entityShadows(level) ? Sampling.directionalLight(level.skyRenderState.sunAngle).mul(-40f) : null;
        for (var candidate : candidates) {
            var entity = candidate.entity();
            if (entity == camera.entity()) continue;
            var box = entity.getBoundingBox().inflate(0.5);
            int channels = 0;
            if (reflect && (underwater || reachesView(frustum, box, 0, -2 * 96, 0))) channels |= MetalWorld.REFLECT;
            if (shadow != null && reachesView(frustum, box, shadow.x, shadow.y, shadow.z)) channels |= MetalWorld.CAST;
            if (local && MetalWorld.lights.reaches(entity)) channels |= MetalWorld.LOCAL;
            if (channels != 0) models.add(new Model(dispatcher.extractEntity(entity, candidate.partial()), channels));
        }
        candidates.clear();
    }

    static boolean reachesView(Frustum frustum, AABB box, double offsetX, double offsetY, double offsetZ) {
        if (!frustum.isVisible(box.expandTowards(offsetX, offsetY, offsetZ))) return false;
        if (offsetX * offsetX + offsetY * offsetY + offsetZ * offsetZ <= 16) return true;
        double halfX = offsetX * 0.5, halfY = offsetY * 0.5, halfZ = offsetZ * 0.5;
        return reachesView(frustum, box, halfX, halfY, halfZ)
                || reachesView(frustum, box.move(halfX, halfY, halfZ), halfX, halfY, halfZ);
    }

    public void prepare(LevelRenderState level, EntityRenderDispatcher dispatcher, StagedVertexBuffer buffer) {
        var camera = level.cameraRenderState;
        var player = level.playerRenderState.avatarRenderState;
        if (camera.isFirstPerson && player != null && !player.isSpectator && !player.isInvisible
                && !player.hasPose(Pose.SLEEPING) && MetalWorld.daylight(level)
                && VisualOptions.current().advanced().contains(VisualProfile.Feature.PLAYER_SHADOWS))
            models.add(new Model(player, MetalWorld.CAST));
        var eye = camera.pos;
        for (var model : models) {
            var state = model.state();
            dispatcher.submit(state, camera, state.x - eye.x, state.y - eye.y, state.z - eye.z, poses, nodes);
            nodes.drainPhases(phase -> phase.sortInto((node, ordered) -> {
                if (node instanceof ModelFeatureRenderer.Submit<?> submit) stage(submit, buffer, model.channels());
            }));
        }
        models.clear();
    }

    private <State> void stage(ModelFeatureRenderer.Submit<State> submit, StagedVertexBuffer buffer, int channels) {
        var type = submit.renderType();
        if (type.format() != DefaultVertexFormat.ENTITY || type.primitiveTopology() != PrimitiveTopology.QUADS
                || type.isOutline() || submit.sheetedDecalPose() != null) return;
        var prepared = type.prepare();
        var pipeline = prepared.pipelineProvider().apply(null);
        if (pipeline == null || pipeline.getDepthStencilState() == null || !pipeline.getDepthStencilState().writeDepth()) return;
        for (var texture : prepared.textures()) {
            if (!texture.name().equals("Sampler0")) continue;
            var draw = buffer.appendDraw(type.format(), type.primitiveTopology());
            var vertices = buffer.getVertexBuilder(draw);
            if (submit.uvMapping() != null) vertices = submit.uvMapping().wrap(vertices);
            poses.pushPose();
            poses.last().set(submit.pose());
            submit.model().setupAnim(submit.state());
            submit.model().renderToBuffer(poses, vertices, submit.lightCoords(), submit.overlayCoords(), submit.tintedColor());
            poses.popPose();
            draws.add(new Draw(draw, texture.textureView().texture(), channels));
            return;
        }
    }

    void capture(StagedVertexBuffer buffer) {
        for (var entry : draws) {
            var draw = buffer.getExecuteInfo(entry.draw());
            if (draw != null) MetalWorld.model(draw, entry.texture(), entry.channels());
        }
        draws.clear();
    }
}
