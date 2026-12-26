package dev.nacre.distant;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.logging.LogUtils;
import dev.nacre.VisualPresets;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.Function;

public final class DistantConfig {
    public static final int MIN_DISTANCE = 32;
    public static final int MAX_DISTANCE = 2048;
    public static final int STEP_DISTANCE = 16;

    public enum Detail {
        PERFORMANCE(240f),
        BALANCED(184f),
        QUALITY(128f),
        HIGH(96f);

        public final float subdivisionPx;

        Detail(float subdivisionPx) {
            this.subdivisionPx = subdivisionPx;
        }
    }

    public enum Curvature {
        OFF(0f),
        SUBTLE(1.0f / 65536f),
        EARTH(1.0f / 24576f),
        PLANET(1.0f / 8192f);

        public final float strength;

        Curvature(float strength) {
            this.strength = strength;
        }
    }

    public record Values(boolean enabled, int renderDistance, Detail detail, boolean halfResolution, boolean autoImport,
                         boolean seedGen, Curvature curvature) {
        public static final Values DEFAULT = new Values(false, 256, Detail.BALANCED, true, true, true, Curvature.OFF);

        public Values {
            renderDistance = clampDistance(renderDistance);
            detail = detail == null ? Detail.BALANCED : detail;
            curvature = curvature == null ? Curvature.OFF : curvature;
        }

        public static int clampDistance(int chunks) {
            int clamped = Math.max(MIN_DISTANCE, Math.min(MAX_DISTANCE, chunks));
            return MIN_DISTANCE + ((clamped - MIN_DISTANCE + STEP_DISTANCE / 2) / STEP_DISTANCE) * STEP_DISTANCE;
        }

        public float rangeBlocks() {
            return enabled ? renderDistance * 16f : 0f;
        }
    }

    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private static volatile Values active;
    private static volatile Path storagePath;

    public static Values decode(String text) {
        try {
            var element = com.google.gson.JsonParser.parseString(text);
            if (element == null || !element.isJsonObject()) return Values.DEFAULT;
            var obj = element.getAsJsonObject();
            boolean enabled = obj.has("enabled") ? obj.get("enabled").getAsBoolean() : Values.DEFAULT.enabled();
            int renderDistance = obj.has("renderDistance") ? obj.get("renderDistance").getAsInt() : Values.DEFAULT.renderDistance();
            Detail detail = obj.has("detail") ? Detail.valueOf(obj.get("detail").getAsString().toUpperCase(Locale.ROOT)) : Values.DEFAULT.detail();
            boolean halfResolution = obj.has("halfResolution") ? obj.get("halfResolution").getAsBoolean() : Values.DEFAULT.halfResolution();
            boolean autoImport = obj.has("autoImport") ? obj.get("autoImport").getAsBoolean() : Values.DEFAULT.autoImport();
            boolean seedGen = obj.has("seedGen") ? obj.get("seedGen").getAsBoolean() : Values.DEFAULT.seedGen();
            Curvature curvature = obj.has("curvature")
                    ? Curvature.valueOf(obj.get("curvature").getAsString().toUpperCase(Locale.ROOT))
                    : Values.DEFAULT.curvature();
            return new Values(enabled, renderDistance, detail, halfResolution, autoImport, seedGen, curvature);
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("Invalid Nacre distant config", failure);
        }
    }

    public static String encode(Values values) {
        return JSON.toJson(values);
    }

    public static Values read(Path file) {
        if (!Files.exists(file)) return Values.DEFAULT;
        try {
            return decode(Files.readString(file));
        } catch (IOException | IllegalArgumentException failure) {
            LogUtils.getLogger().warn("Cannot read Nacre distant config {}, using defaults", file, failure);
            return Values.DEFAULT;
        }
    }

    public static void write(Path file, Values values) throws IOException {
        VisualPresets.replace(file, encode(values));
    }

    public static synchronized void init(Path configDir) {
        Path file = configDir.resolve("nacre").resolve("distant.json");
        if (file.equals(storagePath) && active != null) return;
        storagePath = file;
        Values loaded = read(file);
        active = applyOverrides(loaded);
    }

    private static Values applyOverrides(Values base) {
        return new Values(property("enabled", base.enabled(), Boolean::parseBoolean),
                property("range", base.renderDistance(), Integer::parseInt),
                property("detail", base.detail(), name -> Detail.valueOf(name.toUpperCase(Locale.ROOT))),
                property("half", base.halfResolution(), Boolean::parseBoolean),
                property("autoImport", base.autoImport(), Boolean::parseBoolean),
                property("seedGen", base.seedGen(), Boolean::parseBoolean),
                property("curvature", base.curvature(), name -> Curvature.valueOf(name.toUpperCase(Locale.ROOT))));
    }

    private static <T> T property(String key, T fallback, Function<String, T> parse) {
        String value = System.getProperty("nacre.distant." + key);
        try {
            return value == null ? fallback : parse.apply(value.trim());
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    public static Values current() {
        Values values = active;
        if (values != null) return values;
        values = applyOverrides(Values.DEFAULT);
        active = values;
        return values;
    }

    public static synchronized void update(Values values) {
        active = values;
        Path file = storagePath;
        if (file == null) return;
        try {
            write(file, values);
        } catch (IOException failure) {
            LogUtils.getLogger().warn("Cannot save Nacre distant config {}", file, failure);
        }
    }

    public static boolean enabled() { return current().enabled(); }
    public static void setEnabled(boolean enabled) {
        Values v = current();
        if (v.enabled() != enabled) update(new Values(enabled, v.renderDistance(), v.detail(), v.halfResolution(), v.autoImport(), v.seedGen(), v.curvature()));
    }

    public static int renderDistance() { return current().renderDistance(); }
    public static void setRenderDistance(int chunks) {
        Values v = current();
        int clamped = Values.clampDistance(chunks);
        if (v.renderDistance() != clamped) update(new Values(v.enabled(), clamped, v.detail(), v.halfResolution(), v.autoImport(), v.seedGen(), v.curvature()));
    }

    public static Detail detail() { return current().detail(); }
    public static void setDetail(Detail detail) {
        Values v = current();
        if (detail != null && v.detail() != detail) update(new Values(v.enabled(), v.renderDistance(), detail, v.halfResolution(), v.autoImport(), v.seedGen(), v.curvature()));
    }

    public static boolean halfResolution() { return current().halfResolution(); }
    public static void setHalfResolution(boolean half) {
        Values v = current();
        if (v.halfResolution() != half) update(new Values(v.enabled(), v.renderDistance(), v.detail(), half, v.autoImport(), v.seedGen(), v.curvature()));
    }

    public static boolean autoImport() { return current().autoImport(); }
    public static void setAutoImport(boolean autoImport) {
        Values v = current();
        if (v.autoImport() != autoImport) update(new Values(v.enabled(), v.renderDistance(), v.detail(), v.halfResolution(), autoImport, v.seedGen(), v.curvature()));
    }

    public static boolean seedGen() { return current().seedGen(); }
    public static void setSeedGen(boolean seedGen) {
        Values v = current();
        if (v.seedGen() != seedGen) update(new Values(v.enabled(), v.renderDistance(), v.detail(), v.halfResolution(), v.autoImport(), seedGen, v.curvature()));
    }

    public static Curvature curvature() { return current().curvature(); }
    public static void setCurvature(Curvature curvature) {
        Values v = current();
        if (curvature != null && v.curvature() != curvature) update(new Values(v.enabled(), v.renderDistance(), v.detail(), v.halfResolution(), v.autoImport(), v.seedGen(), curvature));
    }

    private DistantConfig() {}
}
