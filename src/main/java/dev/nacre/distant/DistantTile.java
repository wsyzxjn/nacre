package dev.nacre.distant;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4FastDecompressor;

/**
 * Compact 2D column-span tile (32x32 columns) storing full-height terrain spans,
 * fluid surfaces, canopy/roof spans, and a 32x32 smooth biome ID grid for REAL explored/imported chunks.
 * Each column supports up to MAX_SPANS opaque vertical spans plus 1 fluid surface span,
 * faithfully capturing Overworld terrain, trees, player builds, Nether ceilings, and End islands
 * without allocating 32^3 empty air/stone voxels.
 */
public final class DistantTile {
    public static final int MAX_SPANS = 4;
    public static final int NO_Y = Short.MIN_VALUE;

    // Per-column fixed storage when unpacked:
    //   biomes[1024]                : byte biomeId (0..255)
    //   spanCount[1024]             : byte (0..MAX_SPANS)
    //   spanMinY[1024 * MAX_SPANS]  : short inclusive worldY bottom
    //   spanMaxY[1024 * MAX_SPANS]  : short inclusive worldY top
    //   spanTopStyle[1024*MAX_SPANS]: short styleId of top face
    //   spanSideStyle[1024*MAX_SPANS]: short styleId of side/bottom faces
    //   spanLight[1024 * MAX_SPANS] : byte (blockLight | (skyLight << 4))
    //   fluidY[1024]                : short worldY of fluid surface (NO_Y if none)
    //   fluidStyle[1024]            : short styleId
    //   fluidMeta[1024]             : byte (blockLight | (skyLight << 4)) + depth in fluidDepth[1024]
    //   fluidDepth[1024]            : byte (0..3)
    private static final LZ4Factory LZ4 = LZ4Factory.fastestInstance();

    private final byte[] biomes = new byte[TilePos.AREA];
    private final byte[] spanCount = new byte[TilePos.AREA];
    private final short[] spanMinY = new short[TilePos.AREA * MAX_SPANS];
    private final short[] spanMaxY = new short[TilePos.AREA * MAX_SPANS];
    private final short[] spanTopStyle = new short[TilePos.AREA * MAX_SPANS];
    private final short[] spanSideStyle = new short[TilePos.AREA * MAX_SPANS];
    private final byte[] spanLight = new byte[TilePos.AREA * MAX_SPANS];
    private final short[] fluidY = new short[TilePos.AREA];
    private final short[] fluidStyle = new short[TilePos.AREA];
    private final byte[] fluidLight = new byte[TilePos.AREA];
    private final byte[] fluidDepth = new byte[TilePos.AREA];
    // Only CPU-generated preview tiles have these. Explored tiles store actual blocks and never serialize this array.
    private short[] generatedTrunks;
    private byte onlineQuadrants;
    private byte populatedQuadrants;
    private boolean nonEmpty;

    public DistantTile() {
        Arrays.fill(fluidY, (short) NO_Y);
    }

    public boolean isEmpty() {
        return !nonEmpty;
    }

    public byte onlineQuadrantMask() {
        return onlineQuadrants;
    }

    public void markOnlineQuadrant(int qx, int qz) {
        onlineQuadrants |= (byte) (1 << ((qz << 1) | qx));
    }

    public boolean hasOnlineQuadrant(int qx, int qz) {
        return (onlineQuadrants & (1 << ((qz << 1) | qx))) != 0;
    }

    public byte populatedQuadrantMask() {
        return populatedQuadrants;
    }

    public boolean hasPopulatedQuadrant(int qx, int qz) {
        return (populatedQuadrants & (1 << ((qz << 1) | qx))) != 0;
    }

    /** Returns whether that quadrant was unknown so far. */
    public boolean markPopulatedQuadrant(int qx, int qz) {
        boolean news = !hasPopulatedQuadrant(qx, qz);
        populatedQuadrants |= (byte) (1 << ((qz << 1) | qx));
        return news;
    }

    public boolean isComplete() {
        return (populatedQuadrants & 0xF) == 0xF;
    }

    public int biome(int col) {
        return biomes[col] & 0xFF;
    }

    public byte[] biomeGrid() {
        return biomes;
    }

    public int spanCount(int col) {
        return spanCount[col] & 0xFF;
    }

    public int spanMinY(int col, int s) {
        return spanMinY[col * MAX_SPANS + s];
    }

    public int spanMaxY(int col, int s) {
        return spanMaxY[col * MAX_SPANS + s];
    }

    public int spanTopStyle(int col, int s) {
        return spanTopStyle[col * MAX_SPANS + s] & 0xFFFF;
    }

    public int spanSideStyle(int col, int s) {
        return spanSideStyle[col * MAX_SPANS + s] & 0xFFFF;
    }

    public int spanBlockLight(int col, int s) {
        return spanLight[col * MAX_SPANS + s] & 0xF;
    }

    public int spanSkyLight(int col, int s) {
        return (spanLight[col * MAX_SPANS + s] >>> 4) & 0xF;
    }

    public int fluidY(int col) {
        return fluidY[col];
    }

    public int fluidStyle(int col) {
        return fluidStyle[col] & 0xFFFF;
    }

    public int fluidBlockLight(int col) {
        return fluidLight[col] & 0xF;
    }

    public int fluidSkyLight(int col) {
        return (fluidLight[col] >>> 4) & 0xF;
    }

    public int fluidDepth(int col) {
        return fluidDepth[col] & 3;
    }

    public void setGeneratedTrunk(int col, int style) {
        if (generatedTrunks == null) generatedTrunks = new short[TilePos.AREA];
        generatedTrunks[col] = (short) style;
    }

    int generatedTrunk(int col) {
        return generatedTrunks == null ? 0 : generatedTrunks[col] & 0xFFFF;
    }

    public void clearColumn(int col) {
        spanCount[col] = 0;
        if (generatedTrunks != null) generatedTrunks[col] = 0;
        fluidY[col] = (short) NO_Y;
        fluidStyle[col] = 0;
        fluidLight[col] = 0;
        fluidDepth[col] = 0;
    }

    public void setBiome(int col, int biomeId) {
        biomes[col] = (byte) (biomeId & 0xFF);
    }

    /** Whether a column has been explored, even if there is nothing in it. */
    boolean isKnown(int col) {
        return spanCount[col] > 0 || fluidY[col] != NO_Y || hasPopulatedQuadrant((col & 31) >> 4, col >> 9);
    }

    /** Leaves may lie under a layer of snow. */
    boolean isLeaves(int col, int s, DistantStyleTable styles) {
        return styles.isLeaves(spanTopStyle(col, s)) || styles.isLeaves(spanSideStyle(col, s));
    }

    /**
     * Whether a span lies on the one below it without any space, like soil on rock. Such spans share a wall,
     * which shows as much of each as the terrain beside it leaves open.
     */
    boolean isLayer(int col, int s, DistantStyleTable styles) {
        return s > 0 && s < spanCount(col) && spanMinY(col, s) == spanMaxY(col, s - 1) + 1 && spanSkyLight(col, s - 1) == 0
                && !styles.isTranslucent(spanTopStyle(col, s)) && !isLeaves(col, s, styles);
    }

    public void addSpan(int col, int minY, int maxY, int topStyle, int sideStyle, int blockLight, int skyLight) {
        if (topStyle == 0 || minY > maxY) return;
        int count = spanCount[col] & 0xFF;
        int base = col * MAX_SPANS;
        if (count < MAX_SPANS) {
            int idx = base + count;
            spanMinY[idx] = (short) Math.max(TilePos.MIN_WORLD_Y, Math.min(TilePos.MAX_WORLD_Y, minY));
            spanMaxY[idx] = (short) Math.max(TilePos.MIN_WORLD_Y, Math.min(TilePos.MAX_WORLD_Y, maxY));
            spanTopStyle[idx] = (short) topStyle;
            spanSideStyle[idx] = (short) (sideStyle != 0 ? sideStyle : topStyle);
            spanLight[idx] = (byte) ((blockLight & 0xF) | ((skyLight & 0xF) << 4));
            spanCount[col] = (byte) (count + 1);
        } else {
            // Merge into topmost span if a column has >4 vertical layers.
            int idx = base + MAX_SPANS - 1;
            if (maxY > spanMaxY[idx]) {
                spanMaxY[idx] = (short) Math.min(TilePos.MAX_WORLD_Y, maxY);
                spanTopStyle[idx] = (short) topStyle;
                spanLight[idx] = (byte) ((blockLight & 0xF) | ((skyLight & 0xF) << 4));
            }
            if (minY < spanMinY[idx]) spanMinY[idx] = (short) Math.max(TilePos.MIN_WORLD_Y, minY);
        }
        nonEmpty = true;
    }

    public void setFluid(int col, int worldY, int styleId, int blockLight, int skyLight, int depth) {
        if (styleId == 0) return;
        fluidY[col] = (short) Math.max(TilePos.MIN_WORLD_Y, Math.min(TilePos.MAX_WORLD_Y, worldY));
        fluidStyle[col] = (short) styleId;
        fluidLight[col] = (byte) ((blockLight & 0xF) | ((skyLight & 0xF) << 4));
        fluidDepth[col] = (byte) (depth & 3);
        nonEmpty = true;
    }

    public void recomputeNonEmpty() {
        for (int c = 0; c < TilePos.AREA; ++c) {
            if (spanCount[c] > 0 || fluidY[c] != NO_Y) {
                nonEmpty = true;
                return;
            }
        }
        nonEmpty = false;
    }

    /** Copies a single column from another tile into this tile. */
    public void copyColumnFrom(int dstCol, DistantTile src, int srcCol) {
        biomes[dstCol] = src.biomes[srcCol];
        int cnt = src.spanCount[srcCol] & 0xFF;
        spanCount[dstCol] = (byte) cnt;
        int dstBase = dstCol * MAX_SPANS;
        int srcBase = srcCol * MAX_SPANS;
        for (int s = 0; s < cnt; ++s) {
            spanMinY[dstBase + s] = src.spanMinY[srcBase + s];
            spanMaxY[dstBase + s] = src.spanMaxY[srcBase + s];
            spanTopStyle[dstBase + s] = src.spanTopStyle[srcBase + s];
            spanSideStyle[dstBase + s] = src.spanSideStyle[srcBase + s];
            spanLight[dstBase + s] = src.spanLight[srcBase + s];
        }
        fluidY[dstCol] = src.fluidY[srcCol];
        fluidStyle[dstCol] = src.fluidStyle[srcCol];
        fluidLight[dstCol] = src.fluidLight[srcCol];
        fluidDepth[dstCol] = src.fluidDepth[srcCol];
        if (cnt > 0 || fluidY[dstCol] != NO_Y) nonEmpty = true;
    }

    /**
     * Overwrites one column with that of another tile.
     *
     * @return whether anything about it changed
     */
    public boolean replaceColumn(int col, DistantTile src, int srcCol) {
        int count = src.spanCount[srcCol] & 0xFF;
        int from = col * MAX_SPANS;
        int to = from + count;
        int srcFrom = srcCol * MAX_SPANS;
        int srcTo = srcFrom + count;
        if (biomes[col] == src.biomes[srcCol] && (spanCount[col] & 0xFF) == count
                && fluidY[col] == src.fluidY[srcCol] && fluidStyle[col] == src.fluidStyle[srcCol]
                && fluidLight[col] == src.fluidLight[srcCol] && fluidDepth[col] == src.fluidDepth[srcCol]
                && Arrays.equals(spanMinY, from, to, src.spanMinY, srcFrom, srcTo)
                && Arrays.equals(spanMaxY, from, to, src.spanMaxY, srcFrom, srcTo)
                && Arrays.equals(spanTopStyle, from, to, src.spanTopStyle, srcFrom, srcTo)
                && Arrays.equals(spanSideStyle, from, to, src.spanSideStyle, srcFrom, srcTo)
                && Arrays.equals(spanLight, from, to, src.spanLight, srcFrom, srcTo)) return false;
        copyColumnFrom(col, src, srcCol);
        return true;
    }

    /**
     * Downsamples one 32x32 child tile into one 16x16 quadrant (qx, qz in {0,1}) of this parent tile. A column stands
     * for 2x2 of the child and is the first of them, where generated terrain is evaluated as well. Only trees are
     * decided by majority, so that woods close up with distance and single trees go, but never at the expense of water.
     * A lone trunk below the crown should not grow as wide as the entire group of columns.
     * Columns that the child knows nothing about stay as they are.
     */
    public boolean downsampleFromChild(int qx, int qz, DistantTile child, DistantStyleTable styles) {
        boolean changed = false;
        for (int pz = 0; pz < 16; ++pz) {
            for (int px = 0; px < 16; ++px) {
                int first = TilePos.columnIndex(px * 2, pz * 2);
                int crowns = 0, raised = 0;
                for (int i = 0; i < 4; ++i) {
                    int col = first + (i & 1) + (i >> 1) * TilePos.SIDE;
                    int top = child.spanCount(col) - 1;
                    if (top < 0 || !child.isLeaves(col, top, styles)) continue;
                    crowns |= 1 << i;
                    if (top > 0 && child.spanMinY(col, top) > child.spanMaxY(col, top - 1) + 1) raised |= 1 << i;
                }
                int wooded = Integer.bitCount(crowns);
                int preferred = wooded < 2 ? ~crowns : 2 * Integer.bitCount(raised) >= wooded ? raised : crowns & ~raised;
                int picked = -1;
                for (int i = 0; i < 4; ++i) {
                    int col = first + (i & 1) + (i >> 1) * TilePos.SIDE;
                    if (!child.isKnown(col)) continue;
                    if (picked < 0) picked = col;
                    if ((preferred & (1 << i)) != 0 && (child.fluidY[col] == NO_Y) == (child.fluidY[picked] == NO_Y)) {
                        picked = col;
                        break;
                    }
                }
                if (picked >= 0) changed |= replaceColumn(TilePos.columnIndex((qx << 4) + px, (qz << 4) + pz), child, picked);
            }
        }
        if ((child.onlineQuadrants & 0xF) == 0xF) markOnlineQuadrant(qx, qz);
        if (child.isComplete()) changed |= markPopulatedQuadrant(qx, qz);
        recomputeNonEmpty();
        return changed;
    }

    /**
     * Takes over columns from another version of this tile, except where the running game has shown them already.
     * A newer version replaces whole quadrants, an older one only fills in what is still unknown.
     */
    public boolean merge(DistantTile other, boolean newer) {
        boolean changed = false;
        for (int qz = 0; qz < 2; ++qz) {
            for (int qx = 0; qx < 2; ++qx) {
                boolean known = other.hasPopulatedQuadrant(qx, qz);
                boolean replace = newer && known;
                if (hasOnlineQuadrant(qx, qz) || (hasPopulatedQuadrant(qx, qz) && !replace)) continue;
                for (int dz = 0; dz < 16; ++dz) {
                    for (int dx = 0; dx < 16; ++dx) {
                        int col = TilePos.columnIndex((qx << 4) + dx, (qz << 4) + dz);
                        if (replace || (spanCount[col] == 0 && fluidY[col] == NO_Y)) changed |= replaceColumn(col, other, col);
                    }
                }
                if (known) changed |= markPopulatedQuadrant(qx, qz);
            }
        }
        if (changed) recomputeNonEmpty();
        return changed;
    }

    public synchronized DistantTile copy() {
        DistantTile out = new DistantTile();
        System.arraycopy(biomes, 0, out.biomes, 0, biomes.length);
        System.arraycopy(spanCount, 0, out.spanCount, 0, spanCount.length);
        System.arraycopy(spanMinY, 0, out.spanMinY, 0, spanMinY.length);
        System.arraycopy(spanMaxY, 0, out.spanMaxY, 0, spanMaxY.length);
        System.arraycopy(spanTopStyle, 0, out.spanTopStyle, 0, spanTopStyle.length);
        System.arraycopy(spanSideStyle, 0, out.spanSideStyle, 0, spanSideStyle.length);
        System.arraycopy(spanLight, 0, out.spanLight, 0, spanLight.length);
        System.arraycopy(fluidY, 0, out.fluidY, 0, fluidY.length);
        System.arraycopy(fluidStyle, 0, out.fluidStyle, 0, fluidStyle.length);
        System.arraycopy(fluidLight, 0, out.fluidLight, 0, fluidLight.length);
        System.arraycopy(fluidDepth, 0, out.fluidDepth, 0, fluidDepth.length);
        if (generatedTrunks != null) out.generatedTrunks = generatedTrunks.clone();
        out.onlineQuadrants = onlineQuadrants;
        out.populatedQuadrants = populatedQuadrants;
        out.nonEmpty = nonEmpty;
        return out;
    }

    public synchronized byte[] encodeCompressed() {
        int totalSpans = 0;
        int totalFluids = 0;
        for (int c = 0; c < TilePos.AREA; ++c) {
            totalSpans += spanCount[c] & 0xFF;
            if (fluidY[c] != NO_Y) ++totalFluids;
        }
        int rawLen = 4 + TilePos.AREA + TilePos.AREA + totalSpans * 9 + 2 + totalFluids * 8;
        byte[] raw = new byte[rawLen];
        ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) totalSpans).putShort((short) ((totalFluids & 0x0FFF) | ((populatedQuadrants & 0xF) << 12)));
        b.put(biomes);
        b.put(spanCount);
        for (int c = 0; c < TilePos.AREA; ++c) {
            int cnt = spanCount[c] & 0xFF;
            int base = c * MAX_SPANS;
            for (int s = 0; s < cnt; ++s) {
                b.putShort(spanMinY[base + s])
                        .putShort(spanMaxY[base + s])
                        .putShort(spanTopStyle[base + s])
                        .putShort(spanSideStyle[base + s])
                        .put(spanLight[base + s]);
            }
        }
        b.putShort((short) totalFluids);
        for (int c = 0; c < TilePos.AREA; ++c) {
            if (fluidY[c] == NO_Y) continue;
            b.putShort((short) c)
                    .putShort(fluidY[c])
                    .putShort(fluidStyle[c])
                    .put(fluidLight[c])
                    .put(fluidDepth[c]);
        }
        var comp = LZ4.fastCompressor();
        byte[] dst = new byte[4 + comp.maxCompressedLength(rawLen)];
        ByteBuffer.wrap(dst, 0, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(rawLen);
        int clen = comp.compress(raw, 0, rawLen, dst, 4, dst.length - 4);
        return Arrays.copyOf(dst, 4 + clen);
    }

    public static DistantTile decodeCompressed(byte[] encoded) {
        if (encoded == null || encoded.length < 4) return new DistantTile();
        int rawLen = ByteBuffer.wrap(encoded, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (rawLen <= 0 || rawLen > (1 << 20)) return new DistantTile();
        byte[] raw = new byte[rawLen];
        LZ4FastDecompressor decomp = LZ4.fastDecompressor();
        decomp.decompress(encoded, 4, raw, 0, rawLen);
        ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        b.getShort(); // totalSpans
        int fluidMeta = b.getShort() & 0xFFFF;
        DistantTile tile = new DistantTile();
        tile.populatedQuadrants = (byte) ((fluidMeta >>> 12) & 0xF);
        b.get(tile.biomes);
        b.get(tile.spanCount);
        for (int c = 0; c < TilePos.AREA; ++c) {
            int cnt = Math.min(MAX_SPANS, tile.spanCount[c] & 0xFF);
            tile.spanCount[c] = (byte) cnt;
            int base = c * MAX_SPANS;
            for (int s = 0; s < cnt; ++s) {
                tile.spanMinY[base + s] = b.getShort();
                tile.spanMaxY[base + s] = b.getShort();
                tile.spanTopStyle[base + s] = b.getShort();
                tile.spanSideStyle[base + s] = b.getShort();
                tile.spanLight[base + s] = b.get();
            }
        }
        int fCount = b.getShort() & 0xFFFF;
        for (int i = 0; i < fCount && b.remaining() >= 8; ++i) {
            int c = b.getShort() & 0xFFFF;
            short fy = b.getShort();
            short fs = b.getShort();
            byte fl = b.get();
            byte fd = b.get();
            if (c < TilePos.AREA) {
                tile.fluidY[c] = fy;
                tile.fluidStyle[c] = fs;
                tile.fluidLight[c] = fl;
                tile.fluidDepth[c] = fd;
            }
        }
        tile.recomputeNonEmpty();
        return tile;
    }
}
