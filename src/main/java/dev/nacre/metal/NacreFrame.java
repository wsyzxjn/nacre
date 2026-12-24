package dev.nacre.metal;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.GpuTexture;

/** The world renderer and RenderPearl record into the same frame. */
public final class NacreFrame {
    private NacreFrame() {}

    public static final int INDEXED_BYTES = Bridge.indirectStride(true);
    public static final int DRAW_BYTES = Bridge.indirectStride(false);

    public static long device() { return Driver.active.context; }
    public static long read(GpuBuffer buffer) { return ((Storage) buffer).handle(); }
    public static long read(GpuTexture texture) { return ((Image) texture).handle(); }
    public static long overwrite(GpuTexture texture) { return ((Image) texture).write(true); }

    public static void exchange(GpuTexture a, GpuTexture b) {
        ((Image) a).exchange((Image) b);
    }

    /** The first texture may take the memory of the second as soon as its depth is cleared. */
    public static void lend(GpuTexture depth, GpuTexture spare) {
        ((Image) depth).lend((Image) spare);
    }

    public static void interrupt(Runnable work) {
        Driver.active.commands.interrupt(work);
    }
}
