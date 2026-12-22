package dev.nacre.metal;

import net.minecraft.client.Minecraft;
import static dev.nacre.metal.DisplayOptions.Toggle.*;

// Modified for Nacre to pace rendering during terrain generation. See NOTICE.
public final class Pacing {
    private static final String TEARING = System.getProperty("nacre.allowTearing");
    private static long displayPoll, thermalPoll, terrainPoll, recovery;
    private static volatile long generated;
    private static boolean waiting;
    private static float hz;
    private static int battery;

    static boolean forced() { return "false".equalsIgnoreCase(TEARING) || "true".equalsIgnoreCase(TEARING); }
    static boolean boostCapable() { return hz >= 200; }
    static boolean tearing() { return forced() ? Boolean.parseBoolean(TEARING) : BOOST.get() && boostCapable(); }
    static int battery() { return SAVER.get() ? battery : 0; }
    static int refreshHz() { return Math.round(hz); }
    static long refreshPeriod() { return hz > 1 ? Math.round(1e9 / hz) : 0; }

    static void poll(Minecraft client) {
        long now = System.nanoTime();
        if (now < displayPoll) return;
        var window = client.getWindow();
        var monitor = window.findBestMonitor();
        var mode = window.isExclusiveFullscreen() ? window.getActiveVideoMode()
                : monitor == null ? null : monitor.currentMode();
        hz = mode == null ? 0 : mode.getRefreshRate();
        displayPoll = now + 1_000_000_000L;
    }

    static long cadence(long refresh, int cap) {
        if (refresh <= 0 || cap < 20 || cap >= 260) return refresh;
        double frames = (1e9 / cap) / refresh;
        long n = Math.round(frames);
        return n >= 2 && Math.abs(frames - n) <= Math.min(.025, n * .005) ? refresh * n : refresh;
    }

    public static void generatedTerrain() { if (GENERATION.get()) generated = System.nanoTime(); }

    private static boolean behind(Minecraft mc) {
        if (mc.level == null || mc.player == null || !mc.hasSingleplayerServer()) return false;
        var center = mc.player.chunkPosition();
        int radius = Math.max(2, mc.options.getEffectiveRenderDistance() * 3 / 4);
        int total = 0, missing = 0;
        for (int x = -radius; x <= radius; x++) {
            int reach = (int)Math.sqrt(radius * radius - x * x);
            for (int z = -reach; z <= reach; z++) {
                ++total;
                if (!mc.level.getChunkSource().hasChunk(center.x()+x,center.z()+z)) ++missing;
            }
        }
        return missing * 100 > total * (waiting ? 2 : 5);
    }

    public static int limit(int initial) {
        if (Driver.active == null || (!GENERATION.get() && !SAVER.get())) return initial;
        long now = System.nanoTime();
        int fps = initial;
        if (SAVER.get()) {
            if (now >= thermalPoll) {
                thermalPoll = now + 1_000_000_000L;
                if (Bridge.thermalState() >= 2) recovery = now + 10_000_000_000L;
                int base = now < recovery ? 30 : 60;
                battery = hz > 1 ? Math.min(base, refreshHz()) : base;
            }
            if (battery > 0) fps = Math.min(fps,battery);
        }
        if (GENERATION.get() && generated != 0 && now - generated < 2_000_000_000L && hz > 1) {
            if (now >= terrainPoll) {
                waiting = behind(Minecraft.getInstance());
                terrainPoll = now + 250_000_000L;
            }
            if (waiting) fps = Math.min(fps, Math.min(259, refreshHz() * 2));
        }
        return fps;
    }

    public static boolean audioPriority() { return Driver.active != null && Bridge.prioritizeAudio(); }
    private Pacing() {}
}
