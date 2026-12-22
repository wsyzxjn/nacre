package dev.nacre.distant;

public final class BrickPos {
    public static final int SIDE = 32;
    public static final int VOLUME = SIDE * SIDE * SIDE;
    public static final int MAX_LOD = 4;
    public static final int LOD_COUNT = MAX_LOD + 1;

    private static final long XZ_MASK = (1L << 22) - 1L;
    private static final long Y_MASK = (1L << 17) - 1L;
    private static final int Z_SHIFT = 22;
    private static final int Y_SHIFT = 44;
    private static final int LOD_SHIFT = 61;

    public static final int STYLE_MASK = 0x3FFF;
    public static final int BIOME_SHIFT = 14;
    public static final int BIOME_MASK = 0xFF;
    public static final int BLOCK_LIGHT_SHIFT = 22;
    public static final int SKY_LIGHT_SHIFT = 26;
    public static final int META_SHIFT = 30;
    public static final int LIGHT_MASK = 0xF;
    public static final int META_MASK = 0x3;

    public static long pack(int lod, int x, int y, int z) {
        return (((long) lod & 7L) << LOD_SHIFT)
                | (((long) y & Y_MASK) << Y_SHIFT)
                | (((long) z & XZ_MASK) << Z_SHIFT)
                | ((long) x & XZ_MASK);
    }

    public static int lod(long key) {
        return (int) ((key >>> LOD_SHIFT) & 7L);
    }

    public static int x(long key) {
        return (int) ((key << (64 - 22)) >> (64 - 22));
    }

    public static int z(long key) {
        return (int) ((key << (64 - Z_SHIFT - 22)) >> (64 - 22));
    }

    public static int y(long key) {
        return (int) ((key << (64 - Y_SHIFT - 17)) >> (64 - 17));
    }

    public static long parent(long key) {
        return pack(lod(key) + 1, x(key) >> 1, y(key) >> 1, z(key) >> 1);
    }

    public static long child(long key, int octant) {
        int ox = octant & 1;
        int oy = (octant >>> 1) & 1;
        int oz = (octant >>> 2) & 1;
        return pack(lod(key) - 1, (x(key) << 1) | ox, (y(key) << 1) | oy, (z(key) << 1) | oz);
    }

    public static long neighbor(long key, int dx, int dy, int dz) {
        return pack(lod(key), x(key) + dx, y(key) + dy, z(key) + dz);
    }

    public static long regionKey(int lod, int rx, int rz) {
        return pack(lod, rx, 0, rz);
    }

    public static long regionOf(long key) {
        return regionKey(lod(key), x(key) >> 3, z(key) >> 3);
    }

    public static int voxelSize(int lod) {
        return 1 << lod;
    }

    public static int brickBlocks(int lod) {
        return SIDE << lod;
    }

    public static int index(int x, int y, int z) {
        return (y << 10) | (z << 5) | x;
    }

    public static int packVoxel(int styleId, int biomeId, int blockLight, int skyLight, int meta) {
        return (styleId & STYLE_MASK)
                | ((biomeId & BIOME_MASK) << BIOME_SHIFT)
                | ((blockLight & LIGHT_MASK) << BLOCK_LIGHT_SHIFT)
                | ((skyLight & LIGHT_MASK) << SKY_LIGHT_SHIFT)
                | ((meta & META_MASK) << META_SHIFT);
    }

    public static int packAir(int blockLight, int skyLight) {
        return packVoxel(0, 0, blockLight, skyLight, 0);
    }

    public static int styleId(int voxel) {
        return voxel & STYLE_MASK;
    }

    public static int biomeId(int voxel) {
        return (voxel >>> BIOME_SHIFT) & BIOME_MASK;
    }

    public static int blockLight(int voxel) {
        return (voxel >>> BLOCK_LIGHT_SHIFT) & LIGHT_MASK;
    }

    public static int skyLight(int voxel) {
        return (voxel >>> SKY_LIGHT_SHIFT) & LIGHT_MASK;
    }

    public static int meta(int voxel) {
        return (voxel >>> META_SHIFT) & META_MASK;
    }

    private BrickPos() {}
}
