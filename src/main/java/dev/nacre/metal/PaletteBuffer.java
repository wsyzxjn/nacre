package dev.nacre.metal;

public final class PaletteBuffer {
    private static final ThreadLocal<PaletteBuffer> WORK = ThreadLocal.withInitial(PaletteBuffer::new);
    private int[] blocks, biomes;
    private int depth;

    private PaletteBuffer() {}
    public static void enter() { ++WORK.get().depth; }
    public static void leave() { --WORK.get().depth; }

    public static int[] acquire(int length) {
        PaletteBuffer local = WORK.get();
        if (local.depth != 1) return new int[length];
        return switch (length) {
            case 4096 -> local.blocks == null ? local.blocks = new int[length] : local.blocks;
            case 64 -> local.biomes == null ? local.biomes = new int[length] : local.biomes;
            default -> new int[length];
        };
    }
}
