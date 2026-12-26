package dev.nacre.distant;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Meshes a 2D DistantTile into the SGVK-aligned Metal 4 tile buffer:
 *   [0 .. 64)       : DistantHeader (originX, originZ, stride, minY, maxY, opaqueStart[6], opaqueEnd, totalQuads, twoSidedMask, pad)
 *   [64 .. 1224)    : uchar biomeGrid[34 * 34], with one column of each neighbor, for per-pixel bilinear biome tint blending
 *   [1224 .. end)   : uint2 quads[totalQuads] with 1-block exact worldY at ALL LOD levels
 */
public final class DistantTileMesher {
    public static final int HEADER_BYTES = 64;
    public static final int BIOME_SIDE = TilePos.SIDE + 2;
    public static final int BIOME_GRID_BYTES = (BIOME_SIDE * BIOME_SIDE + 7) & ~7;
    public static final int PREFIX_BYTES = HEADER_BYTES + BIOME_GRID_BYTES;
    public static final int QUAD_BYTES = 8;

    public static final int FACE_DOWN = 0;
    public static final int FACE_UP = 1;
    public static final int FACE_NORTH = 2;
    public static final int FACE_SOUTH = 3;
    public static final int FACE_WEST = 4;
    public static final int FACE_EAST = 5;

    /** How far down a wall goes where nothing is known about the terrain next to it. */
    private static final int OPEN_WALL = 64;
    /** A hollow without sky light and lower than this counts as rock. */
    private static final int HOLLOW = 32;
    /** From here on columns are too far away to see single blocks. */
    private static final int WIDE_STRIDE = 8;
    private static final int WIDTH_SHIFT = 25;
    /** Bit 31 of the second word, shared with DISTANT_TRUNK in distant.metal. */
    public static final int TRUNK_BIT = 1 << 31;

    public record MeshResult(long key, byte[] bytes, int opaqueCount, int translucentCount) {
        public boolean isEmpty() {
            return opaqueCount == 0 && translucentCount == 0;
        }
    }

    public static final class Scratch {
        final int[] opaqueStart = new int[6];
        final int[] layerY = new int[TilePos.AREA];
        final int[] layerKey = new int[TilePos.AREA];
        final int[] rockMin = new int[DistantTile.MAX_SPANS];
        final int[] rockMax = new int[DistantTile.MAX_SPANS];
        final int[] rockSky = new int[DistantTile.MAX_SPANS];
        int[] sides = new int[64];
        int[] lastSides = new int[64];
        int sideCount;
        int lastSideCount;
        int[] quads = new int[2048];
        int count;
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        int twoSidedMask;

        void reset() {
            count = 0;
            minY = Integer.MAX_VALUE;
            maxY = Integer.MIN_VALUE;
            twoSidedMask = 0;
        }

        void push(int lx, int lz, int worldY, int face, int w, int h,
                  int styleId, int blockLight, int skyLight, int ao, int fluidDepth, boolean twoSided) {
            int encY = TilePos.encodeWorldY(worldY);
            int lo = (lx & 31)
                    | ((lz & 31) << 5)
                    | ((encY & 0xFFF) << 10)
                    | ((face & 7) << 22)
                    | (((w - 1) & 31) << WIDTH_SHIFT)
                    | ((fluidDepth & 3) << 30);
            int hi = ((h - 1) & 31)
                    | ((styleId & 0x3FFF) << 5)
                    | ((blockLight & 0xF) << 19)
                    | ((skyLight & 0xF) << 23)
                    | ((ao & 0xF) << 27);
            int offset = count * 2;
            if (offset == quads.length) quads = Arrays.copyOf(quads, offset * 2);
            quads[offset] = lo;
            quads[offset + 1] = hi;
            ++count;
            int yBot = worldY;
            int yTop = worldY + (face <= FACE_UP ? 1 : h);
            if (yBot < minY) minY = yBot;
            if (yTop > maxY) maxY = yTop;
            if (twoSided) twoSidedMask |= 1 << face;
        }

        /** Adds a piece of wall, or widens the one next to it if both are alike. */
        void pushSide(int lx, int lz, int worldY, int face, int h, int styleId, int blockLight, int skyLight, boolean twoSided) {
            push(lx, lz, worldY, face, 1, h, styleId, blockLight, skyLight, 0, 0, twoSided);
            int added = (count - 1) * 2;
            int fixed = ~((face <= FACE_SOUTH ? 31 : 31 << 5) | 31 << WIDTH_SHIFT);
            int index = added;
            for (int i = 0; i < lastSideCount; ++i) {
                int before = lastSides[i];
                if (quads[before + 1] != quads[added + 1] || ((quads[before] ^ quads[added]) & fixed) != 0) continue;
                quads[before] += 1 << WIDTH_SHIFT;
                index = before;
                --count;
                break;
            }
            if (sideCount == sides.length) sides = Arrays.copyOf(sides, sideCount * 2);
            sides[sideCount++] = index;
        }

        void nextColumn() {
            int[] swap = lastSides;
            lastSides = sides;
            lastSideCount = sideCount;
            sides = swap;
            sideCount = 0;
        }

        void nextRow() {
            lastSideCount = sideCount = 0;
        }
    }

    /** neighbors[0..3] = NORTH(-Z), SOUTH(+Z), WEST(-X), EAST(+X). */
    public static MeshResult mesh(long key, DistantTile tile, DistantTile[] neighbors,
                                  DistantStyleTable styles, Scratch scratch) {
        return mesh(key, tile, neighbors, styles, scratch, true);
    }

    /** neighbors[0..3] = NORTH(-Z), SOUTH(+Z), WEST(-X), EAST(+X). */
    public static MeshResult mesh(long key, DistantTile tile, DistantTile[] neighbors,
                                  DistantStyleTable styles, Scratch scratch, boolean hasSky) {
        if (tile == null || tile.isEmpty()) return new MeshResult(key, null, 0, 0);
        if (neighbors == null) neighbors = new DistantTile[4];
        scratch.reset();

        int lod = TilePos.lod(key);
        int stride = TilePos.stride(lod);
        int originX = TilePos.x(key) * (TilePos.SIDE * stride);
        int originZ = TilePos.z(key) * (TilePos.SIDE * stride);

        // Face 0: DOWN (undersides of ceilings, floating End islands, overhangs).
        scratch.opaqueStart[FACE_DOWN] = scratch.count;
        for (int s = 0; s < DistantTile.MAX_SPANS; ++s) {
            for (int col = 0; col < TilePos.AREA; ++col) {
                scratch.layerKey[col] = 0;
                if (s >= tile.spanCount(col)) continue;
                int y = tile.spanMinY(col, s);
                if (s == 0 && y <= -64) continue; // Skip bedrock bottom of Overworld.
                if (s > 0 && isSealed(tile, styles, col, s - 1, hasSky)) continue;
                int style = tile.spanSideStyle(col, s);
                if (style == 0 || styles.isTranslucent(style)) continue;
                scratch.layerY[col] = y;
                scratch.layerKey[col] = layerKey(style, tile.spanBlockLight(col, s), tile.spanSkyLight(col, Math.max(0, s - 1)), 0, 0);
            }
            mergeLayer(scratch, FACE_DOWN, styles);
        }

        // Face 1: UP (2D greedy merged across matching height, style, lighting, and height-difference AO).
        scratch.opaqueStart[FACE_UP] = scratch.count;
        for (int s = 0; s < DistantTile.MAX_SPANS; ++s) {
            topLayer(scratch, tile, neighbors, styles, s, false, stride, hasSky);
            mergeLayer(scratch, FACE_UP, styles);
        }

        // Faces 2..5: NORTH(-Z), SOUTH(+Z), WEST(-X), EAST(+X) cliff skirts (exact 1-block vertical spans).
        // A neighbor may be on the screen at another level of detail, with its surface somewhat lower than here.
        int margin = Math.min(32, Math.max(4, 2 * stride));
        for (int face = FACE_NORTH; face <= FACE_EAST; ++face) {
            scratch.opaqueStart[face] = scratch.count;
            boolean alongX = face <= FACE_SOUTH;
            int step = (face & 1) == 0 ? -1 : 1;
            for (int row = 0; row < TilePos.SIDE; ++row) {
                boolean border = row == ((face & 1) == 0 ? 0 : TilePos.SIDE - 1);
                DistantTile beside = border ? neighbors[face - FACE_NORTH] : tile;
                int besideRow = (row + step) & 31;
                scratch.nextRow();
                for (int i = 0; i < TilePos.SIDE; ++i) {
                    int x = alongX ? i : row, z = alongX ? row : i;
                    int besideCol = alongX ? TilePos.columnIndex(i, besideRow) : TilePos.columnIndex(besideRow, i);
                    emitSides(scratch, styles, tile, x, z, face, beside, besideCol, border ? margin : 0, stride, hasSky);
                    scratch.nextColumn();
                }
            }
        }

        int opaqueEnd = scratch.count;

        // Translucent / fluid pass (2D greedy merged along X & Z). Ice and glass blend over the water below them.
        for (int col = 0; col < TilePos.AREA; ++col) {
            int style = tile.fluidStyle(col);
            scratch.layerY[col] = tile.fluidY(col);
            scratch.layerKey[col] = tile.fluidY(col) == DistantTile.NO_Y || style == 0 ? 0
                    : layerKey(style, tile.fluidBlockLight(col), tile.fluidSkyLight(col), 0, tile.fluidDepth(col));
        }
        mergeLayer(scratch, FACE_UP, null);
        for (int s = 0; s < DistantTile.MAX_SPANS; ++s) {
            topLayer(scratch, tile, neighbors, styles, s, true, stride, hasSky);
            mergeLayer(scratch, FACE_UP, null);
        }

        if (scratch.count == 0) return new MeshResult(key, null, 0, 0);

        byte[] bytes = new byte[PREFIX_BYTES + scratch.count * QUAD_BYTES];
        ByteBuffer out = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
        out.putInt(originX).putInt(originZ).putFloat(stride).putInt(scratch.minY);
        out.putInt(scratch.maxY);
        for (int f = 0; f < 6; ++f) out.putInt(scratch.opaqueStart[f]);
        out.putInt(opaqueEnd).putInt(scratch.count).putInt(scratch.twoSidedMask).putInt(0).putInt(0);
        for (int z = -1; z <= TilePos.SIDE; ++z) {
            for (int x = -1; x <= TilePos.SIDE; ++x) out.put((byte) biomeAt(tile, neighbors, x, z));
        }
        out.position(PREFIX_BYTES);
        for (int i = 0; i < scratch.count * 2; i += 2) {
            out.putInt(scratch.quads[i]).putInt(scratch.quads[i + 1]);
        }
        return new MeshResult(key, bytes, opaqueEnd, scratch.count - opaqueEnd);
    }

    private static int layerKey(int style, int blockLight, int skyLight, int ao, int fluidDepth) {
        return (style & 0x3FFF) | (blockLight << 14) | (skyLight << 18) | (ao << 22) | (fluidDepth << 26) | (1 << 28);
    }

    private static void topLayer(Scratch scratch, DistantTile tile, DistantTile[] neighbors, DistantStyleTable styles,
                                 int s, boolean translucent, int stride, boolean hasSky) {
        for (int col = 0; col < TilePos.AREA; ++col) {
            scratch.layerKey[col] = 0;
            if (s >= tile.spanCount(col) || isSealed(tile, styles, col, s, hasSky)) continue;
            int style = tile.spanTopStyle(col, s);
            if (style == 0 || styles.isTranslucent(style) != translucent) continue;
            int y = tile.spanMaxY(col, s);
            scratch.layerY[col] = y;
            scratch.layerKey[col] = layerKey(style, tile.spanBlockLight(col, s), tile.spanSkyLight(col, s),
                    computeHeightAo(tile, neighbors, col & 31, col >> 5, y, stride), 0);
        }
    }

    /** Covers a layer with as few rectangles of equal height and look as possible, and leaves it empty. */
    private static void mergeLayer(Scratch scratch, int face, DistantStyleTable opaqueStyles) {
        int[] keys = scratch.layerKey, heights = scratch.layerY;
        for (int z = 0; z < TilePos.SIDE; ++z) {
            for (int x = 0; x < TilePos.SIDE; ++x) {
                int col = TilePos.columnIndex(x, z);
                int key = keys[col];
                if (key == 0) continue;
                int y = heights[col];
                int w = 1;
                while (x + w < TilePos.SIDE && keys[col + w] == key && heights[col + w] == y) ++w;
                int h = 1;
                outer:
                for (; z + h < TilePos.SIDE; ++h) {
                    int row = TilePos.columnIndex(x, z + h);
                    for (int k = 0; k < w; ++k) if (keys[row + k] != key || heights[row + k] != y) break outer;
                }
                for (int dz = 0; dz < h; ++dz) {
                    int row = TilePos.columnIndex(x, z + dz);
                    Arrays.fill(keys, row, row + w, 0);
                }
                int style = key & 0x3FFF;
                scratch.push(x, z, y, face, w, h, style, (key >>> 14) & 0xF, (key >>> 18) & 0xF, (key >>> 22) & 0xF,
                        (key >>> 26) & 3, opaqueStyles != null && opaqueStyles.isDoubleSided(style));
            }
        }
    }

    /** The biome of a column up to one step outside the tile. */
    private static int biomeAt(DistantTile tile, DistantTile[] neighbors, int x, int z) {
        int inX = Math.max(0, Math.min(TilePos.SIDE - 1, x)), inZ = Math.max(0, Math.min(TilePos.SIDE - 1, z));
        DistantTile beside = x != inX ? neighbors[x < 0 ? 2 : 3] : z != inZ ? neighbors[z < 0 ? 0 : 1] : null;
        int col = x != inX ? TilePos.columnIndex(x & 31, inZ) : TilePos.columnIndex(inX, z & 31);
        return beside != null && beside.isKnown(col) ? beside.biome(col) : tile.biome(TilePos.columnIndex(inX, inZ));
    }

    /** Whether there is nothing or just a dark hollow above a span. It is drawn as solid rock, so that nothing shows through it. */
    private static boolean isSealed(DistantTile tile, DistantStyleTable styles, int col, int s, boolean hasSky) {
        return tile.isLayer(col, s + 1, styles) || hasSky && s + 1 < tile.spanCount(col) && tile.spanSkyLight(col, s) == 0
                && tile.spanMinY(col, s + 1) - tile.spanMaxY(col, s) < HOLLOW
                && !tile.isLeaves(col, s + 1, styles);
    }

    /** Draws the side of a column wherever the one beside it does not cover it. */
    private static void emitSides(Scratch scratch, DistantStyleTable styles, DistantTile tile, int x, int z, int face,
                                  DistantTile beside, int besideCol, int margin, int stride, boolean hasSky) {
        int col = TilePos.columnIndex(x, z);
        boolean known = beside != null && beside.isKnown(besideCol);
        for (int s = 0; s < tile.spanCount(col); ++s) {
            int topStyle = tile.spanTopStyle(col, s);
            if (topStyle == 0 || styles.isTranslucent(topStyle) || tile.isLayer(col, s + 1, styles)) continue;
            int low = s;
            while (tile.isLayer(col, low, styles)) --low;
            int bottom = tile.spanMinY(col, low);
            int top = isSealed(tile, styles, col, s, hasSky) ? tile.spanMinY(col, s + 1) - 1 : tile.spanMaxY(col, s);
            int shown = bottom;
            int sky = tile.spanSkyLight(col, s);
            int rocks = known ? collectRock(scratch, styles, beside, besideCol, tile.isLeaves(col, s, styles), hasSky) : 0;
            for (int i = 0; i < rocks && top >= bottom; ++i) {
                int rockMax = scratch.rockMax[i];
                int rockMin = scratch.rockMin[i];
                if (rockMin <= rockMax) {
                    rockMax -= margin;
                    if (rockMin > bottom) rockMin += margin;
                    if (rockMin > rockMax) continue;
                }
                if (rockMax < bottom) {
                    shown = Math.max(bottom, scratch.rockMax[i] + 1);
                    sky = scratch.rockSky[i];
                    break;
                }
                if (rockMin > top) continue;
                if (top > rockMax) {
                    emitWall(scratch, styles, tile, x, z, face, s, low, rockMax + 1, scratch.rockMax[i] + 1, top, stride, scratch.rockSky[i]);
                }
                top = rockMin - 1;
            }
            if (!known) shown = bottom = Math.max(bottom, top - OPEN_WALL + 1);
            if (top >= bottom) emitWall(scratch, styles, tile, x, z, face, s, low, bottom, shown, top, stride, sky);
        }
        int trunk = tile.generatedTrunk(col);
        if (trunk != 0) {
            int crown = tile.spanCount(col) - 1;
            int base = tile.spanMaxY(col, crown - 1) + 1;
            int height = tile.spanMinY(col, crown) - base;
            scratch.push(x, z, base, face, 1, height, trunk, 0, tile.spanSkyLight(col, crown - 1), 0, 0, false);
            scratch.quads[scratch.count * 2 - 1] |= TRUNK_BIT;
        }
    }

    /**
     * Lists what is solid in a column from the top down, and how much sky light there is above each piece.
     * Leaves and the like cover nothing. If it is darker below them, they are listed as a piece without height.
     */
    private static int collectRock(Scratch scratch, DistantStyleTable styles, DistantTile tile, int col,
                                   boolean leaves, boolean hasSky) {
        int count = 0;
        int spans = tile.spanCount(col);
        for (int s = spans - 1; s >= 0; --s) {
            int topStyle = tile.spanTopStyle(col, s);
            int bottom = tile.spanMinY(col, s);
            int top = tile.spanMaxY(col, s);
            if (isSealed(tile, styles, col, s, hasSky)) {
                top = tile.spanMinY(col, s + 1) - 1;
            } else if (!isSolid(styles, topStyle) && !(leaves && tile.isLeaves(col, s, styles))) {
                if (!isSolid(styles, tile.spanSideStyle(col, s)) || top == bottom) {
                    if (s == 0 || tile.spanSkyLight(col, s - 1) == tile.spanSkyLight(col, s)) continue;
                    bottom = top + 1;
                } else {
                    --top;
                }
            }
            if (count > 0 && scratch.rockMin[count - 1] == top + 1) {
                scratch.rockMin[count - 1] = bottom;
                continue;
            }
            boolean flooded = s == spans - 1 && tile.fluidY(col) != DistantTile.NO_Y && tile.fluidY(col) > top;
            scratch.rockMin[count] = bottom;
            scratch.rockMax[count] = top;
            scratch.rockSky[count++] = flooded ? tile.fluidSkyLight(col) : tile.spanSkyLight(col, s);
        }
        return count;
    }

    private static boolean isSolid(DistantStyleTable styles, int style) {
        return styles.isOpaque(style) && styles.isFullCube(style);
    }

    /**
     * Draws a wall of a span and the layers below it, down to the one called low. What it is made of depends on how far
     * down it can be seen, which may be less than all of it at the border of a tile.
     */
    private static void emitWall(Scratch scratch, DistantStyleTable styles, DistantTile tile, int x, int z, int face, int s, int low,
                                 int bottom, int shown, int top, int stride, int sky) {
        int col = TilePos.columnIndex(x, z);
        int light = tile.spanBlockLight(col, s);
        int style = tile.spanTopStyle(col, s);
        int cap = tile.spanMaxY(col, s);
        int height = cap - shown + 1;
        // Most of a slope between wide columns is made of low steps, of which only the topmost blocks show.
        if (top == cap && height < 2 * stride && styles.isFullCube(style)) {
            pushWall(scratch, styles, x, z, face, bottom, top, style, light, sky);
            return;
        }
        if (top == cap && stride < WIDE_STRIDE) {
            pushWall(scratch, styles, x, z, face, top, top, style, light, sky);
            --top;
        }
        if (stride == 1 || height > 4 + 2 * stride) {
            for (; s > low && stride < WIDE_STRIDE; --s) {
                int from = Math.max(bottom, tile.spanMinY(col, s));
                pushWall(scratch, styles, x, z, face, from, top, tile.spanSideStyle(col, s), light, sky);
                top = Math.min(top, from - 1);
            }
            s = low;
        }
        pushWall(scratch, styles, x, z, face, bottom, top, tile.spanSideStyle(col, s), light, sky);
    }

    private static void pushWall(Scratch scratch, DistantStyleTable styles, int x, int z, int face, int bottom, int top,
                                 int style, int light, int sky) {
        for (; top >= bottom; top -= 32) {
            int from = Math.max(bottom, top - 31);
            scratch.pushSide(x, z, from, face, top - from + 1, style, light, sky, styles.isDoubleSided(style));
        }
    }

    private static int computeHeightAo(DistantTile tile, DistantTile[] neighbors, int x, int z, int y, int stride) {
        int higher = 0;
        int thresh = Math.max(1, Math.min(4, stride));
        for (int dz = -1; dz <= 1; ++dz) {
            for (int dx = -1; dx <= 1; ++dx) {
                if (dx == 0 && dz == 0) continue;
                int nx = x + dx, nz = z + dz;
                boolean outX = nx < 0 || nx >= TilePos.SIDE, outZ = nz < 0 || nz >= TilePos.SIDE;
                if (outX && outZ) continue;
                DistantTile beside = outX ? neighbors[nx < 0 ? 2 : 3] : outZ ? neighbors[nz < 0 ? 0 : 1] : tile;
                if (beside != null && risesAbove(beside, TilePos.columnIndex(nx & 31, nz & 31), y, thresh)) {
                    higher += (dx == 0 || dz == 0) ? 2 : 1;
                }
            }
        }
        return Math.min(15, higher);
    }

    /** Whether a column blocks light from the side. A roof far above does not. */
    private static boolean risesAbove(DistantTile tile, int col, int y, int thresh) {
        for (int s = tile.spanCount(col) - 1; s >= 0 && tile.spanMaxY(col, s) >= y + thresh; --s) {
            if (tile.spanMinY(col, s) <= y + 8) return true;
        }
        return false;
    }

    private DistantTileMesher() {}
}
