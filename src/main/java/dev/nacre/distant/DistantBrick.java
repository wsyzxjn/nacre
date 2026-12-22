package dev.nacre.distant;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4FastDecompressor;

public final class DistantBrick {
    public static final int RAW_BYTES = BrickPos.VOLUME * Integer.BYTES;
    private static final byte FMT_RAW32 = 0;
    private static final byte FMT_PAL8 = 1;
    private static final byte FMT_PAL16 = 2;
    private static final byte FMT_PAL4 = 3;
    private static final int MAX_PALETTE = 4096;
    private static final int HT_SIZE = 8192;
    private static final int HT_MASK = HT_SIZE - 1;

    private static final LZ4Factory LZ4 = LZ4Factory.fastestInstance();
    private static final ThreadLocal<byte[]> RAW_SCRATCH = ThreadLocal.withInitial(() -> new byte[RAW_BYTES]);
    private static final ThreadLocal<byte[]> COMP_SCRATCH = ThreadLocal.withInitial(
            () -> new byte[LZ4.fastCompressor().maxCompressedLength(RAW_BYTES)]);
    private static final ThreadLocal<int[]> UNPACK_SCRATCH = ThreadLocal.withInitial(() -> new int[BrickPos.VOLUME]);
    private static final ThreadLocal<int[]> CHILD_SCRATCH = ThreadLocal.withInitial(() -> new int[BrickPos.VOLUME]);
    private static final ThreadLocal<PackScratch> PACK_SCRATCH = ThreadLocal.withInitial(PackScratch::new);

    private static final class PackScratch {
        final int[] keys = new int[HT_SIZE];
        final short[] slots = new short[HT_SIZE];
        final int[] palette = new int[MAX_PALETTE];
        final short[] indices = new short[BrickPos.VOLUME];
    }

    private int[] voxels;
    private byte[] compressed;
    private int uniform;
    private int nonAirCount;
    private byte onlineOctants;

    public DistantBrick() {
        this(0);
    }

    public DistantBrick(int uniformVoxel) {
        uniform = uniformVoxel;
        nonAirCount = BrickPos.styleId(uniformVoxel) == 0 ? 0 : BrickPos.VOLUME;
    }

    public static DistantBrick fromRaw(int[] data) {
        if (data.length != BrickPos.VOLUME) throw new IllegalArgumentException("Expected 32768 voxels");
        int first = data[0];
        boolean allSame = true;
        int nonAir = 0;
        for (int v : data) {
            if (v != first) allSame = false;
            if (BrickPos.styleId(v) != 0) ++nonAir;
        }
        if (allSame) return new DistantBrick(first);
        DistantBrick brick = new DistantBrick();
        brick.voxels = data;
        brick.nonAirCount = nonAir;
        return brick;
    }

    public static DistantBrick fromCompressed(byte[] comp, int nonAirCount) {
        if (comp == null || comp.length == 0) return new DistantBrick();
        if (nonAirCount <= 0) {
            int[] unpacked = new int[BrickPos.VOLUME];
            decompressToInts(comp, RAW_SCRATCH.get(), unpacked);
            return fromRaw(unpacked);
        }
        DistantBrick brick = new DistantBrick();
        brick.compressed = comp;
        brick.nonAirCount = nonAirCount;
        return brick;
    }

    public boolean isUniform() {
        return voxels == null && compressed == null;
    }

    public boolean isCompressed() {
        return compressed != null && voxels == null;
    }

    public int uniformVoxel() {
        return uniform;
    }

    public boolean isEmpty() {
        return nonAirCount == 0;
    }

    public int nonAirCount() {
        return nonAirCount;
    }

    public byte[] compressedOrNull() {
        return compressed;
    }

    public void markOnlineOctant(int ox, int oy, int oz) {
        onlineOctants |= (byte) (1 << ((oy << 2) | (oz << 1) | ox));
    }

    public int onlineOctantMask() {
        return onlineOctants & 0xFF;
    }

    public boolean replaceFrom(DistantBrick source) {
        if (source == null) return false;
        this.uniform = source.uniform;
        this.voxels = source.voxels != null ? source.voxels.clone() : null;
        this.compressed = source.compressed;
        this.nonAirCount = source.nonAirCount;
        return true;
    }

    public boolean mergeMissingOctantsFrom(DistantBrick source) {
        if (source == null) return false;
        int online = onlineOctantMask();
        if (online == 0xFF) return false;
        if (online == 0) return replaceFrom(source);
        int[] srcArr = source.unpackInto(RAW_SCRATCH.get(), CHILD_SCRATCH.get());
        int[] target = editBuffer();
        int changes = 0;
        // The online mask orders octants by Y, Z, X, just like the voxel array.
        for (int oct = 0; oct < 8; ++oct) {
            if ((online & (1 << oct)) != 0) continue;
            int x = (oct & 1) << 4, y = (oct >> 2) << 4, z = ((oct >> 1) & 1) << 4;
            changes |= copyOctant(target, x, y, z, srcArr, source.uniform, BrickPos.index(x, y, z), 32, 1024);
        }
        if (changes != 0) commitEdits(target);
        return changes != 0;
    }

    /** Copies 16x16x16 voxels to the given origin. A null source is uniform. Returns the change bits. */
    private int copyOctant(int[] target, int baseX, int baseY, int baseZ,
                           int[] source, int uniform, int start, int rowStride, int sliceStride) {
        int changes = 0;
        for (int y = 0; y < 16; ++y) {
            for (int z = 0; z < 16; ++z) {
                int dst = BrickPos.index(baseX, baseY + y, baseZ + z);
                int src = start + y * sliceStride + z * rowStride;
                for (int x = 0; x < 16; ++x) {
                    int prev = target[dst + x];
                    int next = source == null ? uniform : source[src + x];
                    if (prev == next) continue;
                    nonAirCount += (BrickPos.styleId(next) == 0 ? 0 : 1) - (BrickPos.styleId(prev) == 0 ? 0 : 1);
                    target[dst + x] = next;
                    changes |= CHANGED;
                    if (baseY + y == 0) changes |= 1 << DistantMesher.FACE_DOWN;
                    if (baseY + y == 31) changes |= 1 << DistantMesher.FACE_UP;
                    if (baseZ + z == 0) changes |= 1 << DistantMesher.FACE_NORTH;
                    if (baseZ + z == 31) changes |= 1 << DistantMesher.FACE_SOUTH;
                    if (baseX + x == 0) changes |= 1 << DistantMesher.FACE_WEST;
                    if (baseX + x == 31) changes |= 1 << DistantMesher.FACE_EAST;
                }
            }
        }
        return changes;
    }

    private int[] editBuffer() {
        if (voxels != null) return voxels;
        if (compressed != null) return unpackInto(RAW_SCRATCH.get(), UNPACK_SCRATCH.get());
        int[] out = new int[BrickPos.VOLUME];
        if (uniform != 0) Arrays.fill(out, uniform);
        return out;
    }

    private void commitEdits(int[] target) {
        // A compressed brick borrows thread-local storage until a real change is found.
        voxels = isCompressed() ? target.clone() : target;
        compressed = null;
        tryCompact();
    }

    public void compactStorage() {
        tryCompact();
        if (voxels == null) return;

        PackScratch ps = PACK_SCRATCH.get();
        int[] keys = ps.keys;
        short[] slots = ps.slots;
        int[] palette = ps.palette;
        short[] indices = ps.indices;
        Arrays.fill(slots, (short) -1);
        int palSize = 0;
        boolean overflow = false;
        for (int i = 0; i < BrickPos.VOLUME; ++i) {
            int v = voxels[i];
            int slot = ((v * 0x9E3779B9) ^ (v >>> 16)) & HT_MASK;
            while (slots[slot] >= 0 && keys[slot] != v) slot = (slot + 1) & HT_MASK;
            if (slots[slot] < 0) {
                if (palSize == MAX_PALETTE) {
                    overflow = true;
                    break;
                }
                keys[slot] = v;
                slots[slot] = (short) palSize;
                palette[palSize++] = v;
            }
            indices[i] = slots[slot];
        }

        byte[] raw = RAW_SCRATCH.get();
        byte[] comp = COMP_SCRATCH.get();
        byte format;
        int bytes;
        if (overflow) {
            format = FMT_RAW32;
            bytes = RAW_BYTES;
            ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(voxels);
        } else if (palSize <= 16) {
            format = FMT_PAL4;
            bytes = BrickPos.VOLUME >>> 1;
            for (int i = 0; i < bytes; ++i) {
                raw[i] = (byte) (indices[2 * i] | (indices[2 * i + 1] << 4));
            }
        } else if (palSize <= 256) {
            format = FMT_PAL8;
            bytes = BrickPos.VOLUME;
            for (int i = 0; i < bytes; ++i) raw[i] = (byte) indices[i];
        } else {
            format = FMT_PAL16;
            bytes = BrickPos.VOLUME * Short.BYTES;
            ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(indices);
        }
        int length = LZ4.fastCompressor().compress(raw, 0, bytes, comp, 0, comp.length);
        int header = overflow ? 1 : 3 + palSize * Integer.BYTES;
        byte[] packed = new byte[header + length];
        packed[0] = format;
        if (!overflow) {
            ByteBuffer out = ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN);
            out.putShort(1, (short) palSize);
            out.position(3).asIntBuffer().put(palette, 0, palSize);
        }
        System.arraycopy(comp, 0, packed, header, length);
        compressed = packed;
        voxels = null;
    }

    public int[] unpackInto(byte[] rawScratch, int[] outVoxels) {
        if (voxels != null) return voxels;
        if (compressed != null) {
            decompressToInts(compressed, rawScratch, outVoxels);
            return outVoxels;
        }
        return null;
    }

    private static void decompressToInts(byte[] comp, byte[] rawScratch, int[] outVoxels) {
        LZ4FastDecompressor decompressor = LZ4.fastDecompressor();
        byte fmt = comp[0];
        if (fmt == FMT_RAW32) {
            decompressor.decompress(comp, 1, rawScratch, 0, RAW_BYTES);
            ByteBuffer.wrap(rawScratch).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(outVoxels);
            return;
        }
        int palSize = (comp[1] & 0xFF) | ((comp[2] & 0xFF) << 8);
        int[] palette = PACK_SCRATCH.get().palette;
        ByteBuffer.wrap(comp, 3, palSize * 4).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(palette, 0, palSize);
        int dataOff = 3 + palSize * 4;
        if (fmt == FMT_PAL4) {
            int half = BrickPos.VOLUME >>> 1;
            decompressor.decompress(comp, dataOff, rawScratch, 0, half);
            for (int j = 0, i = 0; j < half; ++j, i += 2) {
                int b = rawScratch[j] & 0xFF;
                outVoxels[i] = palette[b & 0xF];
                outVoxels[i + 1] = palette[b >>> 4];
            }
        } else if (fmt == FMT_PAL8) {
            decompressor.decompress(comp, dataOff, rawScratch, 0, BrickPos.VOLUME);
            for (int i = 0; i < BrickPos.VOLUME; ++i) {
                outVoxels[i] = palette[rawScratch[i] & 0xFF];
            }
        } else if (fmt == FMT_PAL16) {
            decompressor.decompress(comp, dataOff, rawScratch, 0, BrickPos.VOLUME << 1);
            for (int i = 0, j = 0; i < BrickPos.VOLUME; ++i, j += 2) {
                int idx = (rawScratch[j] & 0xFF) | ((rawScratch[j + 1] & 0xFF) << 8);
                outVoxels[i] = palette[idx];
            }
        } else {
            throw new IllegalStateException("Unknown Nacre distant brick format: " + fmt);
        }
    }

    public int get(int x, int y, int z) {
        return getByIndex(BrickPos.index(x, y, z));
    }

    public int getByIndex(int index) {
        int[] raw = rawOrNull();
        return raw == null ? uniform : raw[index];
    }

    public int[] rawOrNull() {
        if (isCompressed()) {
            voxels = unpackInto(RAW_SCRATCH.get(), new int[BrickPos.VOLUME]);
            compressed = null;
        }
        return voxels;
    }

    // Low six bits identify adjacent mesh faces affected by the write, even for light-only changes.
    public static final int CHANGED = 1 << 6;
    public static final int ALL_FACES = CHANGED - 1;

    public int writeOctant(int ox, int oy, int oz, int[] section16) {
        if (section16.length != 4096) throw new IllegalArgumentException("Expected 4096 section voxels");
        if (isUniform() && allEqual(section16, uniform)) return 0;
        int[] target = editBuffer();
        int changes = copyOctant(target, ox << 4, oy << 4, oz << 4, section16, 0, 0, 16, 256);
        if (changes != 0) commitEdits(target);
        return changes;
    }

    private static boolean allEqual(int[] data, int value) {
        for (int v : data) if (v != value) return false;
        return true;
    }

    public void tryCompact() {
        if (voxels == null || !allEqual(voxels, voxels[0])) return;
        int first = voxels[0];
        uniform = first;
        voxels = null;
        compressed = null;
        nonAirCount = BrickPos.styleId(first) == 0 ? 0 : BrickPos.VOLUME;
    }

    public synchronized DistantBrick copy() {
        DistantBrick clone = new DistantBrick(isUniform() ? uniform : 0);
        if (voxels != null) clone.voxels = voxels.clone();
        clone.compressed = compressed; // Compressed data is immutable.
        clone.nonAirCount = nonAirCount;
        clone.onlineOctants = onlineOctants;
        return clone;
    }

    /** Offsets of the eight children of a cell, lower half first. */
    private static final int[] CELL = {0, 1, 32, 33, 1024, 1025, 1056, 1057};

    public int downsampleFromChild(int ox, int oy, int oz, DistantBrick child, DistantStyleTable styles) {
        int[] dst = new int[4096];
        if (child == null || child.isUniform()) {
            if (child != null) Arrays.fill(dst, child.uniformVoxel());
            return writeOctant(ox, oy, oz, dst);
        }
        int[] src = child.unpackInto(RAW_SCRATCH.get(), CHILD_SCRATCH.get());
        int[] cell = new int[8];
        int[] voteVoxel = new int[8];
        int[] voteWeight = new int[8];
        for (int y = 0; y < 16; ++y) {
            for (int z = 0; z < 16; ++z) {
                for (int x = 0; x < 16; ++x) {
                    int base = BrickPos.index(x << 1, y << 1, z << 1);
                    for (int i = 0; i < 8; ++i) cell[i] = src[base + CELL[i]];
                    dst[(y << 8) | (z << 4) | x] = mergeCell(cell, styles, voteVoxel, voteWeight);
                }
            }
        }
        return writeOctant(ox, oy, oz, dst);
    }

    private static int mergeCell(int[] cell, DistantStyleTable styles, int[] voteVoxel, int[] voteWeight) {
        int solidCount = 0;
        int topOpaqueCount = 0;
        int fluidCount = 0;
        int transCount = 0;
        int sky = 0, block = 0;
        int bestEmissive = 0, bestEmission = 0;
        boolean emissiveOnTop = false;
        int waterMeta = 0;

        for (int i = 0; i < 8; ++i) {
            int voxel = cell[i];
            sky = Math.max(sky, BrickPos.skyLight(voxel));
            block = Math.max(block, BrickPos.blockLight(voxel));
            int sid = BrickPos.styleId(voxel);
            if (sid == 0) continue;

            boolean top = i >= 4;
            byte cls = styles.renderClass(sid);
            if (cls == DistantStyleTable.CLASS_WATER) {
                ++fluidCount;
                // Upper water takes precedence; keep the higher fill level within each half.
                int fill = (top ? 2 : 0) + (BrickPos.meta(voxel) >>> 1);
                waterMeta = Math.max(waterMeta, fill);
            } else if (cls == DistantStyleTable.CLASS_TRANSLUCENT) {
                ++transCount;
            } else {
                ++solidCount;
                int emission = styles.emission(sid);
                if (top && cls == DistantStyleTable.CLASS_OPAQUE && emission == 0) ++topOpaqueCount;
                if (emission > 0 && ((top && !emissiveOnTop) || (top == emissiveOnTop && emission > bestEmission))) {
                    bestEmissive = voxel;
                    bestEmission = emission;
                    emissiveOnTop = top;
                }
            }
        }

        if (solidCount + fluidCount + transCount == 0) return BrickPos.packAir(block, sky);

        if (bestEmissive != 0 && (emissiveOnTop || topOpaqueCount < 2)) {
            return BrickPos.packVoxel(BrickPos.styleId(bestEmissive), BrickPos.biomeId(bestEmissive),
                    Math.max(block, bestEmission), sky, BrickPos.meta(bestEmissive));
        }
        boolean solid = solidCount > 0 && solidCount >= fluidCount;
        int chosen = pickWeightedMode(cell, styles, solid, !solid && fluidCount > 0, voteVoxel, voteWeight);
        int sid = BrickPos.styleId(chosen);
        int meta = styles.renderClass(sid) == DistantStyleTable.CLASS_WATER ? waterMeta : BrickPos.meta(chosen);
        return BrickPos.packVoxel(sid, BrickPos.biomeId(chosen), Math.max(block, styles.emission(sid)), sky, meta);
    }

    private static int pickWeightedMode(int[] cell, DistantStyleTable styles, boolean wantSolid, boolean wantWater,
                                        int[] voteVoxel, int[] voteWeight) {
        int unique = 0;
        for (int i = 0; i < 8; ++i) {
            int v = cell[i];
            int sid = BrickPos.styleId(v);
            if (sid == 0) continue;
            byte cls = styles.renderClass(sid);
            boolean match;
            if (wantSolid) match = cls != DistantStyleTable.CLASS_WATER && cls != DistantStyleTable.CLASS_TRANSLUCENT;
            else if (wantWater) match = cls == DistantStyleTable.CLASS_WATER;
            else match = cls == DistantStyleTable.CLASS_TRANSLUCENT;
            if (!match) continue;

            int weight = (wantSolid && !styles.isFullCube(sid) && !styles.isLeaves(sid))
                    ? 1
                    : ((i >= 4) ? 3 : 1);
            int key = v & 0x3FFFFF;
            int slot = 0;
            while (slot < unique && (voteVoxel[slot] & 0x3FFFFF) != key) ++slot;
            if (slot == unique) voteWeight[unique++] = 0;
            else if (i < 4) v = voteVoxel[slot];
            voteVoxel[slot] = v;
            voteWeight[slot] += weight;
        }
        int best = 0;
        for (int k = 1; k < unique; ++k) if (voteWeight[k] > voteWeight[best]) best = k;
        return voteVoxel[best];
    }
}
