package dev.nacre;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;

public final class SceneMotion {
    private static final int LIMIT = 32;
    private static final int VIEW = 16 + LIMIT * 32;
    private static final int WEATHER = VIEW + 128;
    private static final int CLIMATE = WEATHER + 16;
    private static final int WATER_TINT = CLIMATE + 16;
    private final ByteBuffer data = ByteBuffer.allocateDirect(WATER_TINT + 16).order(ByteOrder.nativeOrder());
    private Int2ObjectOpenHashMap<Vec3> previous = new Int2ObjectOpenHashMap<>();
    private Int2ObjectOpenHashMap<Vec3> current = new Int2ObjectOpenHashMap<>();
    private boolean active, denoise;
    private int count;
    private double lastTick = -1, lastClimateTick = -1;
    private float wetness;
    // Temperature, humidity, aridity and the RGB water tint, each easing towards the local biome.
    private final float[] climate = {0.8f, 0.65f, 0f, 0.247f, 0.463f, 0.894f};
    private final float[] target = climate.clone();
    private Vec3 lastClimateEye = Vec3.ZERO;
    private long lastBiomePos = Long.MIN_VALUE;
    private long lastWaterPos = Long.MIN_VALUE;

    public void begin() {
        var profile = VisualOptions.current();
        var features = profile.advanced();
        denoise = features.contains(VisualProfile.Feature.RAY_DENOISE) && !profile.suspended(VisualProfile.Feature.RAY_DENOISE);
        boolean enabled = denoise || features.contains(VisualProfile.Feature.WATER_WAKES);
        if (!enabled && !active) return;
        active = enabled;
        var swap = previous;
        previous = current;
        current = swap;
        current.clear();
        count = 0;
        data.putInt(0, 0);
    }

    public void consider(Entity entity, double eyeX, double eyeY, double eyeZ, float partial) {
        if (!active || count == LIMIT || entity.isSpectator() || entity.isInvisible()
                || entity.distanceToSqr(eyeX, eyeY, eyeZ) > 32 * 32) return;
        boolean wet = entity.isInWater() || entity instanceof AbstractBoat && !entity.onGround();
        if (!denoise && !wet) return;
        int id = entity.getId();
        var point = entity.getPosition(partial);
        if (current.put(id, point) != null) return;
        var last = previous.get(id);
        if (last == null) return;
        double travel = last.distanceToSqr(point);
        if (travel > 16 || (!wet && travel < 1.e-10)) return;
        int offset = 16 + count++ * 32;
        float width = Math.max(entity.getBbWidth(), 0.15f);
        Sampling.vector(data, offset, MetalWorld.anchor.localX(point.x), (float) point.y,
                MetalWorld.anchor.localZ(point.z), wet ? -width : width);
        Sampling.vector(data, offset + 16, (float) (last.x - point.x), (float) (last.y - point.y),
                (float) (last.z - point.z), entity.getBbHeight());
        data.putInt(0, count);
    }

    void reset() {
        current.clear();
        previous.clear();
        data.putInt(0, 0);
        lastTick = -1;
        lastClimateTick = -1;
        lastBiomePos = Long.MIN_VALUE;
        lastWaterPos = Long.MIN_VALUE;
        wetness = 0;
    }

    void clearWeather() {
        Sampling.vector(data, WEATHER, 0f, 0f, 0f, 0f);
    }

    void climate(ClientLevel level, SkyRenderState sky, float fogStart, float fogEnd,
                 long time, float partial, Vec3 eye, boolean overworld,
                 boolean needAtmosphere, boolean needWater) {
        if (!overworld || level == null) {
            if (sky.skybox == DimensionType.Skybox.END) {
                Sampling.vector(data, CLIMATE, 1f, Math.clamp(sky.endFlashIntensity, 0f, 1f),
                        (float) Math.toRadians(sky.endFlashXAngle), (float) Math.toRadians(sky.endFlashYAngle));
            } else {
                float endDist = fogEnd > 0f ? Math.clamp(fogEnd, 32f, 256f) : 96f;
                float startDist = Math.clamp(fogStart, 0f, endDist * 0.5f);
                float ceiling = level != null && level.dimensionType().hasCeiling() ? 1f : 0f;
                Sampling.vector(data, CLIMATE, 0f, endDist, startDist, ceiling);
            }
            Sampling.vector(data, WATER_TINT, 0.247f, 0.463f, 0.894f, 0f);
            return;
        }
        double now = time + (double) partial;
        if (needAtmosphere || needWater) {
            var pos = BlockPos.containing(eye);
            long packed = pos.asLong();
            if (needAtmosphere && packed != lastBiomePos) {
                var biome = level.getBiome(pos).value();
                float temperature = Math.clamp(biome.getBaseTemperature(), -0.5f, 2.0f);
                var precip = biome.getPrecipitationAt(pos, level.getSeaLevel());
                boolean hasPrecip = biome.hasPrecipitation();
                target[0] = temperature;
                target[1] = !hasPrecip ? 0.15f
                        : precip == Biome.Precipitation.SNOW ? 0.35f
                        : Math.clamp(0.55f + 0.35f * Math.max(0f, temperature - 0.5f), 0.55f, 0.95f);
                target[2] = !hasPrecip && temperature > 1.0f ? Math.clamp(temperature - 1.0f, 0f, 1f) : 0f;
                lastBiomePos = packed;
            }
            if (needWater && packed != lastWaterPos) {
                int waterColor = BiomeColors.getAverageWaterColor(level, pos);
                for (int channel = 0; channel < 3; ++channel)
                    target[3 + channel] = ((waterColor >> (16 - 8 * channel)) & 255) / 255f;
                lastWaterPos = packed;
            }
            boolean snap = lastClimateTick < 0 || eye.distanceToSqr(lastClimateEye) > 32 * 32;
            float alpha = snap ? 1f : 1f - (float) Math.exp(-Math.max(0.0, now - lastClimateTick) / 40.0);
            for (int i = 0; i < climate.length; ++i) climate[i] += (target[i] - climate[i]) * alpha;
            lastClimateTick = now;
            lastClimateEye = eye;
        }
        float moon = sky.moonPhase != null ? Math.abs(4 - (sky.moonPhase.index() & 7)) / 4f : 1f;
        Sampling.vector(data, CLIMATE, climate[0], climate[1], climate[2], moon);
        Sampling.vector(data, WATER_TINT, climate[3], climate[4], climate[5], needWater ? 1f : 0f);
    }

    void weather(ClientLevel level, long time, float partial, Vec3 eye, boolean overworld) {
        double now = time + (double) partial;
        float rain = overworld ? level.getRainLevel(partial) : 0;
        if (rain > 0) {
            var pos = BlockPos.containing(eye);
            if (level.getBiome(pos).value().getPrecipitationAt(pos, level.getSeaLevel()) != Biome.Precipitation.RAIN)
                rain = 0;
        }
        float elapsed = lastTick < 0 ? 0 : (float) Math.max(0, now - lastTick);
        data.putFloat(12, elapsed > 0 ? 1f / elapsed : 0);
        wetness = lastTick < 0 ? rain : moisture(wetness, rain, elapsed, climate[0], climate[1]);
        lastTick = now;
        Sampling.vector(data, WEATHER, rain, wetness, overworld ? level.getThunderLevel(partial) : 0,
                overworld ? Math.min(level.getSkyFlashTime() / 2f, 1f) : 0);
    }

    static float moisture(float current, float rain, float ticks, float temperature, float humidity) {
        // Keep water after the last drops. Warm, dry air clears it sooner.
        float drying = Math.clamp(0.9f + 0.5f * temperature - 0.55f * humidity, 0.48f, 1.75f);
        return Math.clamp(rain, current - ticks * drying / 700f, current + ticks / 100f);
    }

    public static void shapeRain(ByteBuffer source, int count, float radius, float intensity) {
        var format = DefaultVertexFormat.PARTICLE;
        int stride = format.getVertexSize();
        int position = format.getElement("Position").offset();
        int color = format.getElement("Color").offset();
        int light = format.getElement("UV2").offset();
        var vertices = source.slice().order(ByteOrder.nativeOrder());
        float wind = 0.055f + 0.065f * intensity;
        for (int i = 0; i < count; ++i) {
            int first = 4 * i * stride;
            int pos = first + position;
            float bottom = Math.min(vertices.getFloat(pos + 4), vertices.getFloat(pos + 2 * stride + 4));
            float x = (vertices.getFloat(pos) + vertices.getFloat(pos + stride)) * 0.5f;
            float z = (vertices.getFloat(pos + 8) + vertices.getFloat(pos + stride + 8)) * 0.5f;
            float squared = x * x + z * z;
            float fade = Math.clamp(1f - squared / (radius * radius), 0f, 1f) * Math.min(1f, 0.35f * squared);
            int packed = vertices.getInt(first + light);
            float illumination = Math.max(LightCoordsUtil.sky(packed), LightCoordsUtil.block(packed)) / 15f;
            float opacity = (0.44f + 0.20f * illumination) * fade;
            for (int j = 0; j < 4; ++j) {
                int offset = first + j * stride;
                int p = offset + position, c = offset + color;
                float drift = (vertices.getFloat(p + 4) - bottom) * wind;
                vertices.putFloat(p, vertices.getFloat(p) - drift);
                vertices.putFloat(p + 8, vertices.getFloat(p + 8) - drift * 0.25f);
                vertices.put(c + 2, (byte) Math.round(Byte.toUnsignedInt(vertices.get(c + 2)) * 0.72f));
                vertices.put(c + 3, (byte) Math.round(Byte.toUnsignedInt(vertices.get(c + 3)) * opacity));
            }
        }
    }

    ByteBuffer frame(Matrix4fc rotation, Matrix4fc projection, float jitterX, float jitterY) {
        data.putFloat(4, jitterX).putFloat(8, jitterY);
        if (denoise || VisualOptions.current().advanced().contains(VisualProfile.Feature.PHOTO_ACCUMULATION)) {
            rotation.get(VIEW, data);
            projection.get(VIEW + 64, data);
        }
        return data;
    }
}
