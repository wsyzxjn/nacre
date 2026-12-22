package dev.nacre.metal;

import java.util.HashMap;
import java.util.Map;

/** Render-thread counters and a live resource summary for the debug launch option. */
final class Diagnostics {
    private static final Map<String,Integer> images = new HashMap<>();
    private static long live, hits, misses;
    static int passes, draws, skipped;
    static final boolean PROFILE = Boolean.getBoolean("nacre.profile");

    static synchronized void texture(Image image, int delta) {
        String key = image.getLabel() + " " + image.getWidth(0) + "×" + image.getHeight(0);
        if (images.merge(key,delta,Integer::sum) == 0) images.remove(key);
    }

    static synchronized void buffer(long size, boolean pooled) {
        live += size;
        if (size > 0) {
            if (pooled) ++hits;
            else ++misses;
        }
    }

    static synchronized void submit(long serial, long pooled) {
        if (serial % 120 == 0) {
            Driver.LOG.info("NACRE_SUBMIT frame={} passes={} draws={} skipped={} deviceMiB={} buffersMiB={} poolMiB={} hits={} misses={}",
                    serial,passes,draws,skipped,Bridge.allocated() >> 20,live >> 20,pooled >> 20,hits,misses);
            Driver.LOG.info("NACRE_IMAGES {}",images.entrySet().stream()
                    .sorted(Map.Entry.<String,Integer>comparingByValue().reversed()).limit(4).toList());
        }
        passes = draws = skipped = 0;
    }

    private Diagnostics() {}
}
