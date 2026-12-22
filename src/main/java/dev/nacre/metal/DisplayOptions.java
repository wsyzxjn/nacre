package dev.nacre.metal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Properties;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

/** One display profile, shared by the Sodium page, window presenter and world renderer. */
public final class DisplayOptions {
    public enum Filter { BILINEAR, METALFX, TEMPORAL }
    public enum Output { HALF, FULL }
    public enum Sharpen {
        OFF(0), LOW(.35f), HIGH(1);
        final float weight;
        Sharpen(float amount) { weight = amount; }
    }

    private static final Properties file = new Properties();
    private static final Path path = FabricLoader.getInstance().getConfigDir().resolve("nacre/display.properties");
    private static boolean writable = true;
    static {
        if (Files.isRegularFile(path)) {
            try (var in = Files.newInputStream(path)) {
                file.load(in);
            } catch (IOException | IllegalArgumentException ex) {
                writable = false;
                file.clear();
                Driver.LOG.warn("Unable to open display settings, keeping changes in memory", ex);
            }
        }
    }

    public enum Toggle {
        AUTOMATIC("renderScaleAuto"), INTERPOLATION("frameInterpolation"), GENERATION("generationFpsCap"),
        SAVER("batterySaver"), HDR("hdrHighlights"), PACING("smoothFramePacing"), BOOST("highRefreshBoost");

        final String key;
        private volatile boolean value;
        private final boolean forced;

        Toggle(String key) {
            this.key = key;
            String override = System.getProperty("nacre." + key);
            forced = override != null && (key.equals("frameInterpolation") || key.equals("hdrHighlights"));
            value = Boolean.parseBoolean((override != null ? override : file.getProperty(key,"false")).trim());
        }

        public boolean get() { return value; }
        public boolean configurable() { return !forced; }
        public void set(boolean next) {
            if (value == next || forced) return;
            value = next;
            if (this == AUTOMATIC) automatic.reset();
            save(key, next);
        }
    }

    private static final DynamicResolution automatic = new DynamicResolution();
    private static int percentage = Math.clamp((int)number("renderScale",100),50,100);
    private static Filter filter = option("upscaler", Filter.BILINEAR);
    private static Output output = option("temporalOutputSize", Output.HALF);
    static final Sharpen sharpen = option("sharpening", Sharpen.LOW);
    static final float manualOutput = number("temporalOutputScale",0);
    static final float reactive = Boolean.parseBoolean(System.getProperty("nacre.temporalReactive","true"))
            ? Math.clamp(numberProperty("nacre.temporalReactiveStrength",.85f),0f,1f) : 0;
    static int capabilities;

    private static float parse(String raw, float fallback) {
        if (raw == null) return fallback;
        try {
            float n = Float.parseFloat(raw.trim());
            return Float.isFinite(n) ? n : fallback;
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
    private static float number(String key, float fallback) { return parse(file.getProperty(key), fallback); }
    private static float numberProperty(String key, float fallback) { return parse(System.getProperty(key), fallback); }
    private static <E extends Enum<E>> E option(String key, E fallback) {
        try {
            return Enum.valueOf(fallback.getDeclaringClass(), file.getProperty(key, fallback.name()).strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }

    private static synchronized void save(String key, Object value) {
        file.setProperty(key, value.toString());
        if (!writable) return;
        try {
            Files.createDirectories(path.getParent());
            Path next = Files.createTempFile(path.getParent(),"nacre-display-", ".part");
            try {
                try (var out = Files.newOutputStream(next)) { file.store(out,"Nacre display"); }
                Files.move(next, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(next);
            }
        } catch (IOException ex) {
            Driver.LOG.warn("Cannot save display settings", ex);
        }
    }

    public static Filter filter() { return filter; }
    public static void setFilter(Filter next) {
        if (next == filter) return;
        filter = next;
        automatic.reset();
        save("upscaler", next);
    }

    public static int scale() { return percentage; }
    public static void setScale(int value) {
        int next = Math.clamp(value, 50, 100);
        if (percentage == next) return;
        percentage = next;
        save("renderScale", next);
    }

    public static Output output() { return output; }
    public static void setOutput(Output value) {
        if (output == value) return;
        output = value;
        save("temporalOutputSize", value);
    }

    static int effectiveScale() { return Toggle.AUTOMATIC.get() ? automatic.percent() : percentage; }
    static Filter available() {
        return switch (filter) {
            case BILINEAR -> filter;
            case METALFX -> (capabilities & 1) != 0 ? filter : Filter.BILINEAR;
            case TEMPORAL -> (capabilities & 2) != 0 ? filter : Filter.BILINEAR;
        };
    }

    static boolean interpolation() { return Toggle.INTERPOLATION.get() && (capabilities & 8) != 0; }

    static float density() {
        var window = Minecraft.getInstance().getWindow();
        return window.getScreenWidth() < 1 ? 1f : (float)window.getWidth() / window.getScreenWidth();
    }

    static boolean chooseOutput() {
        if (density() >= 1.5f || manualOutput != 0) return false;
        var window = Minecraft.getInstance().getWindow();
        var monitor = window.findBestMonitor();
        var mode = monitor == null ? null : monitor.currentMode();
        return (long)window.getWidth() * window.getHeight() > 5_000_000 ||
                (mode != null && (long)mode.getWidth() * mode.getHeight() > 5_000_000);
    }

    static float factor(int w, int h) {
        if (manualOutput != 0) return Math.clamp(manualOutput, .5f, 1f);
        float density = density();
        if (density >= 1.5f) return Math.max(.5f, 1f / density);
        return output == Output.HALF && (long)w * h > 5_000_000 ? .5f : 1f;
    }

    static void frameTime(long ns) {
        automatic.submit(ns);
    }

    static void update(boolean playing) {
        if (!Toggle.AUTOMATIC.get()) return;
        var client = Minecraft.getInstance();
        if (!playing || client.gui.screen() != null || !client.getWindow().isFocused()) {
            automatic.pause();
            return;
        }
        int limit = client.getFramerateLimitTracker().getFramerateLimit();
        int target = limit >= 260 ? Pacing.refreshHz() : limit;
        automatic.advance(System.nanoTime(), target > 0 ? target : 60);
    }
    private DisplayOptions() {}
}
