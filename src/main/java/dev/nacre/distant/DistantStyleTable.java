package dev.nacre.distant;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class DistantStyleTable {
    public static final int MAX_STYLES = TilePos.STYLE_MASK + 1;
    public static final int MAX_BIOMES = TilePos.BIOME_MASK + 1;

    public static final int TINT_NONE = 0;
    public static final int TINT_GRASS = 1;
    public static final int TINT_FOLIAGE = 2;
    public static final int TINT_DRY_FOLIAGE = 3;
    public static final int TINT_WATER = 4;
    public static final int TINT_CONSTANT = 5;

    public static final int FLAG_CUTOUT = 1 << 3;
    public static final int FLAG_TRANSLUCENT = 1 << 4;
    public static final int FLAG_WATER_SURFACE = 1 << 5;
    public static final int FLAG_EMISSIVE = 1 << 6;
    public static final int FLAG_DOUBLE_SIDED = 1 << 7;
    public static final int FLAG_NO_SHADE = 1 << 8;
    public static final int FLAG_HAS_OVERLAY = 1 << 9;
    public static final int EMISSION_SHIFT = 10;
    public static final int INSET_SHIFT = 14;
    public static final int FLAG_LEAVES = 1 << 18;

    public static final byte CLASS_AIR = 0;
    public static final byte CLASS_OPAQUE = 1;
    public static final byte CLASS_CUTOUT = 2;
    public static final byte CLASS_LEAVES = 3;
    public static final byte CLASS_TRANSLUCENT = 4;
    public static final byte CLASS_WATER = 5;
    public static final byte CLASS_LAVA = 6;

    public static final int FACE_BYTES = 8;
    public static final int META_BYTES = 8;
    public static final int BIOME_BYTES = 16;
    public static final int TILE_SIZE = 16;
    public static final int MIP_LEVELS = 5;
    public static final int TILES_PER_ROW = 64;
    public static final int ATLAS_WIDTH = TILES_PER_ROW * TILE_SIZE;
    public static final int MAX_TILES = 4096;

    public record FaceSpec(int tileId, int flags) {}

    public record StyleSpec(
            FaceSpec[] faces,
            int constantTint,
            int overlayTile,
            byte renderClass,
            byte emission,
            boolean fullCube) {
        public StyleSpec {
            if (faces.length != 6) throw new IllegalArgumentException("Expected 6 faces");
        }
    }

    public record BiomeTint(String id, int grass, int foliage, int dryFoliage, int water) {}

    private static final int[] TEXEL_STEPS = {-1, 1, -TILE_SIZE, TILE_SIZE};
    private static final float[] SRGB_TO_LINEAR = new float[256];

    static {
        for (int i = 0; i < 256; ++i) {
            double c = i / 255.0;
            SRGB_TO_LINEAR[i] = (float) (c <= 0.04045 ? (c / 12.92) : Math.pow((c + 0.055) / 1.055, 2.4));
        }
    }

    private final List<StyleSpec> styles = new ArrayList<>();
    private final List<String> styleKeys = new ArrayList<>();
    private final Map<String, Integer> keyToStyle = new HashMap<>();
    private final List<BiomeTint> biomes = new ArrayList<>();
    private final Map<String, Integer> idToBiome = new HashMap<>();
    private final List<int[][]> tileMips = new ArrayList<>();

    // Indexed by the 14-bit style id. A worker learns an id only after its entries were written under the lock.
    private final byte[] renderClasses = new byte[MAX_STYLES];
    private final byte[] emissions = new byte[MAX_STYLES];
    private final boolean[] fullCubes = new boolean[MAX_STYLES];
    private final boolean[] doubleSidedMasks = new boolean[MAX_STYLES];
    private int revision;

    public DistantStyleTable() {
        initDefaultTiles();
        FaceSpec emptyFace = new FaceSpec(0, 0);
        FaceSpec[] airFaces = {emptyFace, emptyFace, emptyFace, emptyFace, emptyFace, emptyFace};
        styles.add(new StyleSpec(airFaces, 0xFFFFFF, 0, CLASS_AIR, (byte) 0, false));
        styleKeys.add("minecraft:air");
        keyToStyle.put("minecraft:air", 0);
        registerBiome("minecraft:plains", 0x91BD59, 0x77AB2F, 0xA37B46, 0x3F76E4);
    }

    private void initDefaultTiles() {
        tileMips.clear();
        tileMips.add(buildTileMips(new int[TILE_SIZE * TILE_SIZE], false));
        int[] white = new int[TILE_SIZE * TILE_SIZE];
        Arrays.fill(white, 0xFFFFFFFF);
        tileMips.add(buildTileMips(white, false));
    }

    public synchronized void resetTiles() {
        initDefaultTiles();
        ++revision;
    }

    public synchronized int registerTile(int[] rgba16, boolean darkened) {
        if (rgba16 == null || rgba16.length != TILE_SIZE * TILE_SIZE) {
            throw new IllegalArgumentException("Expected 256 RGBA pixels for 16x16 distant tile");
        }
        if (tileMips.size() >= MAX_TILES) return 1;
        int id = tileMips.size();
        tileMips.add(buildTileMips(rgba16, darkened));
        ++revision;
        return id;
    }

    public synchronized int registerSolidTile(int rgba) {
        int[] pixels = new int[TILE_SIZE * TILE_SIZE];
        Arrays.fill(pixels, rgba);
        return registerTile(pixels, false);
    }

    public synchronized int tileCount() {
        return tileMips.size();
    }

    public static int packFaceFlags(int tintKind, boolean cutout, boolean translucent, boolean waterSurface,
                                    boolean emissive, boolean doubleSided, boolean noShade, boolean hasOverlay,
                                    int emission, int topInset) {
        return (tintKind & 7)
                | (cutout ? FLAG_CUTOUT : 0)
                | (translucent ? FLAG_TRANSLUCENT : 0)
                | (waterSurface ? FLAG_WATER_SURFACE : 0)
                | (emissive ? FLAG_EMISSIVE : 0)
                | (doubleSided ? FLAG_DOUBLE_SIDED : 0)
                | (noShade ? FLAG_NO_SHADE : 0)
                | (hasOverlay ? FLAG_HAS_OVERLAY : 0)
                | ((emission & 15) << EMISSION_SHIFT)
                | ((topInset & 15) << INSET_SHIFT);
    }

    public synchronized int registerStyle(String canonicalKey, StyleSpec spec) {
        Integer existing = keyToStyle.get(canonicalKey);
        if (existing != null) return existing;
        if (styles.size() >= MAX_STYLES) return 1;
        int id = styles.size();
        styles.add(spec);
        styleKeys.add(canonicalKey);
        keyToStyle.put(canonicalKey, id);
        applyMetadata(id, spec);
        ++revision;
        return id;
    }

    public synchronized void updateStyleVisual(int id, StyleSpec spec) {
        if (id <= 0 || id >= styles.size()) return;
        styles.set(id, spec);
        applyMetadata(id, spec);
        ++revision;
    }

    public synchronized int findStyle(String canonicalKey) {
        return keyToStyle.getOrDefault(canonicalKey, -1);
    }

    public synchronized int registerBiome(String biomeId, int grass, int foliage, int dryFoliage, int water) {
        Integer existing = idToBiome.get(biomeId);
        if (existing != null) return existing;
        if (biomes.size() >= MAX_BIOMES) return 0;
        int id = biomes.size();
        biomes.add(new BiomeTint(biomeId, grass & 0xFFFFFF, foliage & 0xFFFFFF, dryFoliage & 0xFFFFFF, water & 0xFFFFFF));
        idToBiome.put(biomeId, id);
        ++revision;
        return id;
    }

    public synchronized int findBiome(String biomeId) {
        return idToBiome.getOrDefault(biomeId, -1);
    }

    private void applyMetadata(int id, StyleSpec spec) {
        renderClasses[id] = spec.renderClass();
        emissions[id] = spec.emission();
        fullCubes[id] = spec.fullCube();
        doubleSidedMasks[id] = Arrays.stream(spec.faces()).anyMatch(face -> (face.flags() & FLAG_DOUBLE_SIDED) != 0);
    }

    public byte renderClass(int styleId) {
        return renderClasses[styleId];
    }

    public int emission(int styleId) {
        return emissions[styleId] & 0xFF;
    }

    public boolean isFullCube(int styleId) {
        return fullCubes[styleId];
    }

    public boolean isDoubleSided(int styleId) {
        return doubleSidedMasks[styleId];
    }

    public boolean isOpaque(int styleId) {
        byte cls = renderClass(styleId);
        return cls == CLASS_OPAQUE || cls == CLASS_LAVA;
    }

    public boolean isTranslucent(int styleId) {
        byte cls = renderClass(styleId);
        return cls == CLASS_TRANSLUCENT || cls == CLASS_WATER;
    }

    public boolean isFluid(int styleId) {
        byte cls = renderClass(styleId);
        return cls == CLASS_WATER || cls == CLASS_LAVA;
    }

    public boolean isLeaves(int styleId) {
        return renderClass(styleId) == CLASS_LEAVES;
    }

    public synchronized int styleCount() {
        return styles.size();
    }

    public synchronized int biomeCount() {
        return biomes.size();
    }

    public synchronized int revision() {
        return revision;
    }

    public synchronized List<String> snapshotStyleKeys() {
        return List.copyOf(styleKeys);
    }

    public synchronized List<BiomeTint> snapshotBiomes() {
        return List.copyOf(biomes);
    }

    public record GpuBuffers(
            ByteBuffer faces,
            ByteBuffer meta,
            ByteBuffer biomes,
            ByteBuffer atlas,
            int atlasWidth,
            int atlasHeight,
            int tileCount,
            int revision) {}

    public synchronized GpuBuffers packGpuBuffers() {
        int tCount = tileMips.size();
        int rows = Math.max(1, (tCount + TILES_PER_ROW - 1) / TILES_PER_ROW);
        int atlasW = ATLAS_WIDTH;
        int atlasH = rows * TILE_SIZE;
        int atlasBytes = 0;
        for (int m = 0; m < MIP_LEVELS; ++m) {
            atlasBytes += (atlasW >> m) * (atlasH >> m) * Integer.BYTES;
        }

        ByteBuffer facesBuf = ByteBuffer.allocateDirect(styles.size() * 6 * FACE_BYTES).order(ByteOrder.nativeOrder());
        ByteBuffer metaBuf = ByteBuffer.allocateDirect(styles.size() * META_BYTES).order(ByteOrder.nativeOrder());
        ByteBuffer biomeBuf = ByteBuffer.allocateDirect(biomes.size() * BIOME_BYTES).order(ByteOrder.nativeOrder());
        ByteBuffer atlasBuf = ByteBuffer.allocateDirect(atlasBytes).order(ByteOrder.nativeOrder());

        for (StyleSpec spec : styles) {
            for (FaceSpec face : spec.faces()) {
                facesBuf.putInt(face.tileId()).putInt(face.flags());
            }
            metaBuf.putInt(spec.constantTint() & 0xFFFFFF)
                    .putInt(spec.overlayTile());
        }
        for (BiomeTint b : biomes) {
            biomeBuf.putInt(b.grass())
                    .putInt(b.foliage())
                    .putInt(b.dryFoliage())
                    .putInt(b.water());
        }
        var atlas = atlasBuf.asIntBuffer();
        for (int m = 0; m < MIP_LEVELS; ++m) {
            int mw = atlasW >> m;
            int mh = atlasH >> m;
            int dim = TILE_SIZE >> m;
            int[] levelPixels = new int[mw * mh];
            for (int t = 0; t < tCount; ++t) {
                int tx = (t % TILES_PER_ROW) * dim;
                int ty = (t / TILES_PER_ROW) * dim;
                int[] src = tileMips.get(t)[m];
                for (int y = 0; y < dim; ++y) {
                    System.arraycopy(src, y * dim, levelPixels, (ty + y) * mw + tx, dim);
                }
            }
            atlas.put(levelPixels);
        }
        facesBuf.flip();
        metaBuf.flip();
        biomeBuf.flip();
        return new GpuBuffers(facesBuf, metaBuf, biomeBuf, atlasBuf, atlasW, atlasH, tCount, revision);
    }

    public static int[] resampleTo16(int[] srcRgba, int srcW, int srcH) {
        if (srcW == TILE_SIZE && srcH == TILE_SIZE && srcRgba.length >= TILE_SIZE * TILE_SIZE) {
            return Arrays.copyOf(srcRgba, TILE_SIZE * TILE_SIZE);
        }
        int[] out = new int[TILE_SIZE * TILE_SIZE];
        if (srcW <= 0 || srcH <= 0) return out;
        for (int dy = 0; dy < TILE_SIZE; ++dy) {
            int y0 = (dy * srcH) / TILE_SIZE;
            int y1 = Math.max(y0 + 1, ((dy + 1) * srcH) / TILE_SIZE);
            for (int dx = 0; dx < TILE_SIZE; ++dx) {
                int x0 = (dx * srcW) / TILE_SIZE;
                int x1 = Math.max(x0 + 1, ((dx + 1) * srcW) / TILE_SIZE);
                float sumR = 0f, sumG = 0f, sumB = 0f, sumW = 0f;
                int sumA = 0, count = 0;
                for (int sy = y0; sy < y1; ++sy) {
                    int row = Math.min(sy, srcH - 1) * srcW;
                    for (int sx = x0; sx < x1; ++sx) {
                        int c = srcRgba[row + Math.min(sx, srcW - 1)];
                        int a = (c >>> 24) & 0xFF;
                        sumA += a;
                        ++count;
                        if (a > 0) {
                            float w = a;
                            sumR += SRGB_TO_LINEAR[c & 0xFF] * w;
                            sumG += SRGB_TO_LINEAR[(c >>> 8) & 0xFF] * w;
                            sumB += SRGB_TO_LINEAR[(c >>> 16) & 0xFF] * w;
                            sumW += w;
                        }
                    }
                }
                int a8 = count > 0 ? (sumA + (count >>> 1)) / count : 0;
                if (sumW > 0f) {
                    int r8 = linearToSrgbByte(sumR / sumW);
                    int g8 = linearToSrgbByte(sumG / sumW);
                    int b8 = linearToSrgbByte(sumB / sumW);
                    out[dy * TILE_SIZE + dx] = r8 | (g8 << 8) | (b8 << 16) | (a8 << 24);
                }
            }
        }
        return out;
    }

    /**
     * Dilates RGB from the nearest non-transparent texel into alpha==0 texels (preserving alpha==0)
     * so mipmap filtering and texture edges never bleed black halos.
     */
    public static void solidify16(int[] rgba) {
        int[] queue = new int[TILE_SIZE * TILE_SIZE];
        boolean[] filled = new boolean[queue.length];
        int tail = 0;
        for (int i = 0; i < queue.length; ++i) {
            if ((rgba[i] >>> 24) == 0) continue;
            filled[i] = true;
            queue[tail++] = i;
        }
        // Multi-source BFS. The first visit wins, including ties between different source colors.
        for (int head = 0; head < tail && tail < queue.length; ++head) {
            int pos = queue[head];
            for (int step : TEXEL_STEPS) {
                int next = pos + step;
                if (next < 0 || next >= queue.length || filled[next]) continue;
                if (Math.abs(step) == 1 && next / TILE_SIZE != pos / TILE_SIZE) continue;
                filled[next] = true;
                rgba[next] = rgba[pos] & 0x00FFFFFF;
                queue[tail++] = next;
            }
        }
    }

    public static int[][] buildTileMips(int[] mip0In, boolean darkened) {
        int[] m0 = Arrays.copyOf(mip0In, TILE_SIZE * TILE_SIZE);
        if (darkened) {
            for (int i = 0; i < m0.length; ++i) {
                if (m0[i] >>> 24 <= 12) m0[i] = 0;
            }
        } else {
            solidify16(m0);
        }
        int[][] levels = new int[MIP_LEVELS][];
        levels[0] = m0;
        for (int m = 1; m < MIP_LEVELS; ++m) {
            int dim = TILE_SIZE >> m;
            int prevDim = dim << 1;
            int[] prev = levels[m - 1];
            int[] next = new int[dim * dim];
            for (int y = 0; y < dim; ++y) {
                for (int x = 0; x < dim; ++x) {
                    int start = (y * prevDim + x) * 2;
                    next[y * dim + x] = mipFour(darkened, prev[start], prev[start + 1],
                            prev[start + prevDim], prev[start + prevDim + 1]);
                }
            }
            levels[m] = next;
        }
        return levels;
    }

    private static int mipFour(boolean darkened, int c00, int c10, int c01, int c11) {
        int a00 = c00 >>> 24, a10 = c10 >>> 24, a01 = c01 >>> 24, a11 = c11 >>> 24;
        int sum = a00 + a10 + a01 + a11;
        int rgba = ((sum + 2) >>> 2) << 24;
        float scale = 0.25f;
        if (darkened) {
            // Leaf gaps contribute black. Covered texels have equal weight.
            a00 = Math.min(a00, 1);
            a10 = Math.min(a10, 1);
            a01 = Math.min(a01, 1);
            a11 = Math.min(a11, 1);
        } else if (sum == 0) {
            // Fully transparent texels still carry the dilated edge color.
            a00 = a10 = a01 = a11 = 1;
        } else {
            scale = 1f / sum;
        }
        for (int shift = 0; shift < 24; shift += 8) {
            float linear = SRGB_TO_LINEAR[(c00 >>> shift) & 255] * a00
                    + SRGB_TO_LINEAR[(c10 >>> shift) & 255] * a10
                    + SRGB_TO_LINEAR[(c01 >>> shift) & 255] * a01
                    + SRGB_TO_LINEAR[(c11 >>> shift) & 255] * a11;
            rgba |= linearToSrgbByte(linear * scale) << shift;
        }
        return rgba;
    }

    private static int linearToSrgbByte(float linear) {
        if (linear <= 0f) return 0;
        if (linear >= 1f) return 255;
        double s = linear <= 0.0031308 ? (linear * 12.92) : (1.055 * Math.pow(linear, 1.0 / 2.4) - 0.055);
        return Math.max(0, Math.min(255, (int) Math.round(s * 255.0)));
    }
}
