package dev.nacre;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.nacre.distant.DistantProjection;
import dev.nacre.metal.NacreFrame;
import dev.nacre.metal.WorldFrame;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Base64;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import net.caffeinemc.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import net.caffeinemc.mods.sodium.client.render.chunk.LocalSectionIndex;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionFlags;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.util.GameRendererStorage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.SectionPos;
import net.minecraft.data.AtlasIds;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

public final class MetalWorld {
    private static final TerrainRenderPass[] PASSES = {DefaultTerrainRenderPasses.SOLID,
            DefaultTerrainRenderPasses.CUTOUT, DefaultTerrainRenderPasses.TRANSLUCENT};
    private static final ByteBuffer[] layers = new ByteBuffer[PASSES.length];
    private static final int SEGMENT_BYTES = ModelQuadFacing.COUNT * 2 * Integer.BYTES;
    private static final int PROFILE_OFFSET = 256;
    private static final int FEATURE_OFFSET = PROFILE_OFFSET + VisualProfile.BYTES + 2 * Integer.BYTES;
    private static final int OTHER_WORLD = 1 << VisualProfile.Feature.values().length;
    private static final int LIGHT_OFFSET = PROFILE_OFFSET + VisualProfile.BYTES + 16;
    private static final int UNIFORM_BYTES = LIGHT_OFFSET + SceneLights.BYTES;
    private static final ByteBuffer uniforms = ByteBuffer.allocateDirect(UNIFORM_BYTES + 64 * 64 * Integer.BYTES).order(ByteOrder.nativeOrder());
    private static final IntBuffer visibilityBits = uniforms.slice(UNIFORM_BYTES, uniforms.capacity() - UNIFORM_BYTES)
            .order(ByteOrder.nativeOrder()).asIntBuffer();
    public static final SceneLights lights = new SceneLights(uniforms.slice(LIGHT_OFFSET, SceneLights.BYTES).order(ByteOrder.nativeOrder()));
    public static final SecondaryModels secondary = new SecondaryModels();
    public static final SceneMotion motion = new SceneMotion();
    public static final DistantWorld distant = new DistantWorld();
    private static final LightVolume lightVolume = new LightVolume();
    static final WorldAnchor anchor = new WorldAnchor();
    static final int REFLECT = 1, CAST = 2, LOCAL = 4;
    private static final int MODEL_BYTES = 40;
    private static ByteBuffer models = ByteBuffer.allocateDirect(MODEL_BYTES * 64).order(ByteOrder.nativeOrder());
    private static int modelChannels;
    private static ByteBuffer updates = ByteBuffer.allocateDirect(1 << 20).order(ByteOrder.nativeOrder());
    private static int records;
    private static final Long2ObjectMap<RenderSection> unbuilt = new Long2ObjectOpenHashMap<>();
    private static final LongArrayList hidden = new LongArrayList();
    private static SortedRenderLists visibilitySource;
    private static final long SEARCH_NANOS = 1_000_000_000L;
    private static float reach;
    private static long handle;
    private static TextureTarget resolved;
    private static TextureTarget past; // what lay behind the water in the last frame
    private static boolean pending;
    private static GpuTexture sceneColor, sceneDepth;
    private static GpuTexture materialSource;
    private static VisualProfile applied;
    private static boolean appliedOtherWorld;
    private static Map<VisualProfile.Layer, String> images = Map.of();
    private static int visualRevision;
    public static final boolean post = Boolean.parseBoolean(System.getProperty("nacre.metal.post", "true"));

    private static native long open(byte[] source, byte[] waves, byte[] clouds, byte[] volume, byte[] blueNoise,
                                    long target, int quality, boolean post);
    private static native void draw(long handle, long device, long target, long depth, long atlas, long lightmap,
                                    ByteBuffer uniforms, ByteBuffer updates, int bytes, int records, ByteBuffer movement,
                                    int anchorX, int anchorZ);
    private static native boolean drawTranslucent(long handle, long device, long nextColor, long nextDepth,
                                                  long pastColor, long pastDepth, ByteBuffer models, int count);
    private static native void release(long handle);
    private static native void textures(long handle, byte[] sky, byte[] noise, byte[] lut);
    private static native void finish(long handle, long device, long source, long target, long depth, boolean temporal);
    static native void distantStyles(long handle, ByteBuffer faces, ByteBuffer meta, ByteBuffer biomes,
                                     ByteBuffer atlas, int atlasWidth, int atlasHeight);
    static native void distantSync(long handle, ByteBuffer uploads, int uploadBytes, int uploadCount,
                                   ByteBuffer removals, int removeCount);
    static native void distantClear(long handle);
    static native long distantHeapBytes(long handle);
    private static native boolean reproject(long handle, long device, float offsetX, float offsetY, ByteBuffer frame,
                                            long maskRevision, long openedRevision);
    static native boolean needsSunMap(long handle, long terrainRevision);
    private static native void drawSunMap(long handle, long device, ByteBuffer sections, int count, long terrainRevision);
    private static native void distant(long handle, long device, boolean halfResolution, float offsetX, float offsetY,
                                       long maskRevision, int maskWidth, int maskHeight, ByteBuffer mask,
                                       ByteBuffer frame, ByteBuffer sections, int count);

    static void drawSunMap(long handle, ByteBuffer sections, int count, long terrainRevision) {
        drawSunMap(handle, NacreFrame.device(), sections, count, terrainRevision);
    }

    static boolean reproject(long handle, ByteBuffer frame, long maskRevision, long openedRevision) {
        return reproject(handle, NacreFrame.device(), WorldFrame.jitterX(),
                -WorldFrame.jitterY(), frame, maskRevision, openedRevision);
    }

    static void distant(long handle, boolean halfResolution, long maskRevision, int maskWidth, int maskHeight,
                        ByteBuffer mask, ByteBuffer frame, ByteBuffer sections, int count) {
        distant(handle, NacreFrame.device(), halfResolution,
                WorldFrame.jitterX(), -WorldFrame.jitterY(),
                maskRevision, maskWidth, maskHeight, mask, frame, sections, count);
    }

    private static byte[] resource(String path) {
        try (var input = Objects.requireNonNull(MetalWorld.class.getResourceAsStream("/assets/nacre/" + path), path)) {
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static byte[] image(VisualProfile profile, VisualProfile.Layer layer) {
        var encoded = profile.images().get(layer);
        return encoded == null ? null : Base64.getDecoder().decode(encoded);
    }

    private static void reserve(RenderSection section, int bytes) {
        int needed = Math.addExact(updates.position(), 24 + bytes);
        if (needed > updates.capacity()) {
            updates = ByteBuffer.allocateDirect(Math.max(needed, updates.capacity() * 2))
                    .order(ByteOrder.nativeOrder()).put(updates.flip());
        }
        updates.putInt(section.getOriginX()).putInt(section.getOriginY()).putInt(section.getOriginZ());
        ++records;
    }

    public static void remove(RenderSection section) {
        lightVolume.invalidate(section.getChunkX(), section.getChunkY(), section.getChunkZ());
        long key = key(section);
        distant.coverage.setResident(key, false);
        distant.coverage.setEmpty(key, false);
        unbuilt.remove(key);
        reserve(section, 0);
        updates.putInt(0).putInt(0).putInt(0);
    }

    private static long key(RenderSection section) {
        return SectionPos.asLong(section.getChunkX(), section.getChunkY(), section.getChunkZ());
    }

    public static void added(RenderSection section) {
        if (!section.isBuilt()) unbuilt.put(key(section), section);
    }

    public static void built(RenderSection section, BuiltSectionInfo info) {
        long key = key(section);
        unbuilt.remove(key);
        distant.coverage.setEmpty(key, info != null && (info.flags & RenderSectionFlags.MASK_HAS_BLOCK_GEOMETRY) == 0);
    }

    public static void visibility(SortedRenderLists lists, float searchDistance) {
        reach = searchDistance;
        hidden.clear();
        long now = System.nanoTime();
        for (var section : unbuilt.values()) {
            // Sodium writes the token on the first visit, before it checks distance or asks for a mesh.
            if (section.getSearchToken() == -1 && now - section.getPendingUpdateSince() > SEARCH_NANOS)
                hidden.add(key(section));
        }
        // Sodium publishes a new SortedRenderLists on rebuild. The timeout for
        // unbuilt sections above must still advance while the lists are reused.
        if (lists == visibilitySource) return;
        visibilitySource = lists;
        MemoryUtil.memSet(MemoryUtil.memAddress(uniforms) + UNIFORM_BYTES, 0, uniforms.capacity() - UNIFORM_BYTES);
        var regions = lists.iterator(false);
        while (regions.hasNext()) {
            var list = regions.next();
            var indices = list.sectionsWithGeometryIterator(false);
            if (indices == null) continue;
            var region = list.getRegion();
            while (indices.hasNext()) {
                int index = indices.nextByteAsInt();
                int column = region.getChunkX() + LocalSectionIndex.unpackX(index);
                int row = region.getChunkZ() + LocalSectionIndex.unpackZ(index);
                int height = region.getChunkY() + LocalSectionIndex.unpackY(index);
                int offset = DistantProjection.visibilityIndex(column, row);
                visibilityBits.put(offset, visibilityBits.get(offset) | (1 << (height & 31)));
            }
        }
    }

    public static void upload(Collection<BuilderTaskOutput> outputs) {
        for (var output : outputs) {
            if (!(output instanceof ChunkBuildOutput built) || output.section.isDisposed()) continue;
            lightVolume.invalidate(output.section.getChunkX(), output.section.getChunkY(), output.section.getChunkZ());
            int bytes = 0;
            for (int layer = 0; layer < PASSES.length; ++layer) {
                var mesh = built.getMesh(PASSES[layer]);
                layers[layer] = mesh == null ? null : mesh.getVertexData().getDirectBuffer();
                if (mesh != null) bytes += layers[layer].remaining();
            }
            distant.coverage.setResident(key(output.section), bytes > 0);
            reserve(output.section, bytes + 2 * SEGMENT_BYTES);
            for (var layer : layers) updates.putInt(layer == null ? 0 : layer.remaining());
            for (int layer = 0; layer < 2; ++layer) {
                if (layers[layer] == null) continue;
                int[] segments = built.getMesh(PASSES[layer]).getVertexSegments();
                if (segments.length * Integer.BYTES != SEGMENT_BYTES)
                    throw new IllegalStateException("Unexpected Sodium face layout");
                for (int value : segments) updates.putInt(value);
            }
            for (int index = 0; index < layers.length; ++index) {
                var layer = layers[index];
                if (layer != null) updates.put(layer.duplicate());
                layers[index] = null;
            }
        }
    }

    static boolean daylight(LevelRenderState level) {
        var sky = level.skyRenderState;
        return sky.skybox == DimensionType.Skybox.OVERWORLD && sky.rainBrightness > 0.01f
                && Sampling.castsDirectionalShadow(sky.sunAngle);
    }

    public static boolean entityShadows(LevelRenderState level) {
        return VisualOptions.current().advanced().contains(VisualProfile.Feature.ENTITY_SHADOWS) && daylight(level);
    }

    static boolean reflections(boolean underwater) {
        var profile = VisualOptions.current();
        return profile.uses(VisualProfile.Feature.ENTITY_REFLECTIONS)
                && (underwater ? profile.uses(VisualProfile.Feature.WATER_OPTICS)
                        : profile.value(VisualProfile.Control.REFLECTIONS) > 0 || profile.uses(VisualProfile.Feature.GLOSSY_REFLECTIONS));
    }

    public static boolean capturingModels() {
        return modelChannels != 0;
    }

    public static void model(StagedVertexBuffer.ExecuteInfo draw, GpuTexture texture) {
        model(draw, texture, modelChannels);
    }

    static void model(StagedVertexBuffer.ExecuteInfo draw, GpuTexture texture, int channels) {
        if (models.remaining() < MODEL_BYTES) {
            models = ByteBuffer.allocateDirect(models.capacity() * 2).order(ByteOrder.nativeOrder()).put(models.flip());
        }
        models.putLong(NacreFrame.read(draw.vertexBuffer())).putLong(NacreFrame.read(draw.indexBuffer()))
                .putLong(NacreFrame.read(texture)).putInt(draw.baseVertex() * DefaultVertexFormat.ENTITY.getVertexSize())
                .putInt(draw.firstIndex() * draw.indexType().bytes).putInt(draw.indexCount())
                .putShort((short) draw.indexType().bytes).putShort((short) channels);
    }

    public static void translucent() {
        modelChannels = 0;
        var nextColor = resolved.getColorTexture();
        var nextDepth = resolved.getDepthTexture();
        var pastColor = past.getColorTexture();
        var pastDepth = past.getDepthTexture();
        if (drawTranslucent(handle, NacreFrame.device(), NacreFrame.overwrite(nextColor), NacreFrame.read(nextDepth),
                NacreFrame.read(pastColor), NacreFrame.read(pastDepth), models, models.position() / MODEL_BYTES)) {
            NacreFrame.exchange(sceneColor, nextColor);
            NacreFrame.exchange(sceneDepth, nextDepth);
            NacreFrame.exchange(nextColor, pastColor);
            NacreFrame.exchange(nextDepth, pastDepth);
        }
        sceneColor = sceneDepth = null;
    }

    public static void finishWorld(RenderTarget main) {
        if (!pending) return;
        pending = false;
        var source = main.getColorTexture();
        long output = NacreFrame.overwrite(resolved.getColorTexture());
        finish(handle, NacreFrame.device(), NacreFrame.read(source), output,
                NacreFrame.read(main.getDepthTexture()), !WorldFrame.temporal());
        NacreFrame.lend(main.getDepthTexture(), resolved.getDepthTexture());
        WorldFrame.swapColor(main, resolved);
    }

    private static TextureTarget matching(TextureTarget last, String label, RenderTarget target) {
        var format = target.getColorTexture().getFormat();
        if (last != null) {
            if (last.width == target.width && last.height == target.height && last.getColorTexture().getFormat() == format) return last;
            last.destroyBuffers();
        }
        return new TextureTarget(label, target.width, target.height, format, target.getDepthTexture().getFormat());
    }

    public static void render(RenderTarget target, LevelRenderState level) {
        var profile = VisualOptions.current();
        var world = Minecraft.getInstance().level;
        boolean otherWorld = world != null && world.dimensionType().skybox() != DimensionType.Skybox.OVERWORLD;
        if (applied != profile || appliedOtherWorld != otherWorld) {
            profile.write(uniforms, PROFILE_OFFSET);
            if (otherWorld) uniforms.putInt(FEATURE_OFFSET, uniforms.getInt(FEATURE_OFFSET) | OTHER_WORLD);
            uniforms.putInt(PROFILE_OFFSET + VisualProfile.BYTES + Integer.BYTES, ++visualRevision);
            applied = profile;
            appliedOtherWorld = otherWorld;
        }
        sceneColor = target.getColorTexture();
        long output = NacreFrame.overwrite(sceneColor);
        sceneDepth = target.getDepthTexture();
        long depth = NacreFrame.overwrite(sceneDepth);
        resolved = matching(resolved, "Nacre resolved world", target);
        past = matching(past, "Nacre last scene", target);
        if (handle == 0) {
            handle = open(resource("terrain.metal"), resource("textures/water.png"), resource("textures/clouds.png"),
                    resource("textures/worley_perlin.bin"), resource("textures/blue_noise.bin"),
                    output, profile.quality().samplingTier(), post);
        }
        if (!images.equals(profile.images())) {
            textures(handle, image(profile, VisualProfile.Layer.SKY), image(profile, VisualProfile.Layer.NOISE),
                    image(profile, VisualProfile.Layer.LUT));
            images = profile.images();
        }
        var client = Minecraft.getInstance();
        var atlas = client.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
        var blocks = atlas.getTexture().texture();
        if (!profile.advanced().contains(VisualProfile.Feature.SURFACE_DETAIL)) materialSource = null;
        else if (materialSource != blocks) {
            new SurfaceAtlas(blocks.getWidth(0), blocks.getHeight(0)).load(handle, atlas, client.getResourceManager());
            materialSource = blocks;
        }
        var camera = level.cameraRenderState;
        var eye = camera.pos;
        boolean underwater = camera.fogType == FogType.WATER;
        lightVolume.update(handle, client.level, eye, LightVolume.required(profile, underwater, lights.hasSources()));
        var projection = ((GameRendererStorage) client.gameRenderer).sodium$getProjectionMatrix();
        var clip = new Matrix4f(projection).mul(camera.viewRotationMatrix);
        clip.get(0, uniforms);
        clip.invert().get(64, uniforms);
        Sampling.vector(uniforms, 128, anchor.localX(eye.x), (float) eye.y, anchor.localZ(eye.z),
                (level.gameTime % 120000 + level.worldPartialTicks) * 0.05f);
        var sky = level.skyRenderState;
        var sun = Sampling.sunDirection(sky.sunAngle);
        boolean overworld = sky.skybox == DimensionType.Skybox.OVERWORLD;
        boolean shadow = overworld && Math.abs(sun.y) > 0.015f;
        sun.get(144, uniforms);
        uniforms.putFloat(156, sky.rainBrightness);
        camera.fogData.color.get(160, uniforms);
        uniforms.putFloat(172, overworld ? 1f : 0f);
        Sampling.solarProjection(sun.y < 0 ? sun.negate() : sun).get(176, uniforms);
        Sampling.vector(uniforms, 240, underwater ? 1f : 0f, shadow ? Sampling.SHADOW_RADIUS : 0f, level.cloudHeight,
                client.options.getEffectiveRenderDistance() * 16f);
        boolean clouds = overworld && (level.cloudColor >>> 24) > 0 && client.options.getCloudStatus() != CloudStatus.OFF;
        motion.climate(client.level, sky, camera.fogData.environmentalStart, camera.fogData.environmentalEnd,
                level.gameTime, level.worldPartialTicks, eye, overworld,
                profile.advanced().contains(VisualProfile.Feature.ATMOSPHERE),
                underwater || profile.advanced().contains(VisualProfile.Feature.WATER_OPTICS));
        if (profile.usesWeather()) motion.weather(client.level, level.gameTime, level.worldPartialTicks, eye, overworld);
        else motion.clearWeather();
        uniforms.putFloat(LIGHT_OFFSET - Float.BYTES, clouds ? client.options.cloudRange().get() * 16f : 0f);
        draw(handle, NacreFrame.device(), output, depth, NacreFrame.read(blocks),
                NacreFrame.read(client.gameRenderer.levelLightmap().texture()), uniforms, updates, updates.position(), records,
                motion.frame(camera.viewRotationMatrix, WorldFrame.projection(projection),
                        WorldFrame.jitterX(), WorldFrame.jitterY()), anchor.x(), anchor.z());
        pending = post;
        updates.clear();
        records = 0;
        distant.render(handle, client.level, level, target.width, target.height, projection, camera.viewRotationMatrix,
                eye, hidden, visibilityBits, reach);
        if (anchor.follow(eye.x, eye.z)) lightVolume.relocate();
        models.clear();
        boolean reflect = reflections(underwater);
        modelChannels = (reflect ? REFLECT : 0) | (entityShadows(level) ? CAST : 0) | (lights.castsShadows() ? LOCAL : 0);
        secondary.capture(client.gameRenderer.renderBuffers().stagedVertexBuffer());
    }

    public static void reset() {
        pending = false;
        modelChannels = 0;
        secondary.begin();
        distant.closeSession();
        sceneColor = sceneDepth = null;
        for (var scene : new TextureTarget[] {resolved, past}) if (scene != null) scene.destroyBuffers();
        resolved = past = null;
        distant.coverage.clear();
        unbuilt.clear();
        hidden.clear();
        visibilitySource = null;
        motion.reset();
        lightVolume.clear();
        materialSource = null;
        updates.clear();
        records = 0;
        if (handle == 0) return;
        release(handle);
        images = Map.of();
        handle = 0;
    }

    private MetalWorld() {}
}
