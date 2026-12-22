package dev.nacre.metal;

import com.mojang.renderpearl.api.GpuFormat;
import java.util.Arrays;

/** Resolve RenderPearl names once. The order of the game's enum is not part of our native ABI. */
final class Formats {
    private static final int[] table = Bridge.formats(Arrays.stream(GpuFormat.values()).map(Enum::name).toArray(String[]::new));

    private Formats() {}

    static int pixel(GpuFormat format) {
        if (format == null) return 0;
        int pixel = table[format.ordinal()] & 0xffff;
        if (pixel == 0) throw new IllegalArgumentException("Unsupported Metal texture format " + format);
        return pixel;
    }

    static int attribute(GpuFormat format) {
        int attribute = table[format.ordinal()] >>> 16;
        if (attribute == 0) throw new IllegalArgumentException("Unsupported Metal attribute " + format);
        return attribute;
    }
}
