package dev.nacre.distant;

/**
 * 2D column-tile quadtree key: (lod: 4 bits [0..8], tx: 30 bits signed, tz: 30 bits signed).
 * Each tile covers 32x32 horizontal columns across the full dimension height [minWorldY, maxWorldY),
 * eliminating empty sky/underground 3D bricks and vertical chunk-slicing artifacts.
 */
public final class TilePos {
    public static final int SIDE = 32;
    public static final int AREA = SIDE * SIDE;
    public static final int MAX_LOD = 8;
    public static final int LOD_COUNT = MAX_LOD + 1;
    public static final long INVALID = -1L;

    public static final int MIN_WORLD_Y = -1024;
    public static final int MAX_WORLD_Y = 3071;
    public static final int STYLE_MASK = 0x3FFF;
    public static final int BIOME_MASK = 0xFF;

    private static final long COORD_MASK = (1L << 30) - 1L;
    private static final int Z_SHIFT = 30;
    private static final int LOD_SHIFT = 60;

    public static long pack(int lod, int tx, int tz) {
        return (((long) lod & 0xFL) << LOD_SHIFT)
                | (((long) tz & COORD_MASK) << Z_SHIFT)
                | ((long) tx & COORD_MASK);
    }

    public static int lod(long key) {
        return (int) ((key >>> LOD_SHIFT) & 0xFL);
    }

    public static int x(long key) {
        return (int) ((key << 34) >> 34);
    }

    public static int z(long key) {
        return (int) ((key << 4) >> 34);
    }

    public static long parent(long key) {
        return pack(lod(key) + 1, x(key) >> 1, z(key) >> 1);
    }

    /** quadrant: bit 0 = +X, bit 1 = +Z (0..3). */
    public static long child(long key, int quadrant) {
        int qx = quadrant & 1;
        int qz = (quadrant >>> 1) & 1;
        return pack(lod(key) - 1, (x(key) << 1) | qx, (z(key) << 1) | qz);
    }

    public static long neighbor(long key, int dx, int dz) {
        return pack(lod(key), x(key) + dx, z(key) + dz);
    }

    public static long regionKey(int lod, int rx, int rz) {
        return pack(lod, rx, rz);
    }

    public static long regionOf(long key) {
        return regionKey(lod(key), x(key) >> 3, z(key) >> 3);
    }

    public static int stride(int lod) {
        return 1 << lod;
    }

    public static int tileBlocks(int lod) {
        return SIDE << lod;
    }

    public static int columnIndex(int lx, int lz) {
        return (lz << 5) | lx;
    }

    public static int encodeWorldY(int worldY) {
        return Math.max(0, Math.min(4095, worldY - MIN_WORLD_Y));
    }

    public static int decodeWorldY(int encoded) {
        return (encoded & 0xFFF) + MIN_WORLD_Y;
    }

    private TilePos() {}
}
