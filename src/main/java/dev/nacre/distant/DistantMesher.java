package dev.nacre.distant;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

public final class DistantMesher {
    public static final int HEADER_BYTES = 64;
    public static final int QUAD_BYTES = 8;

    public static final int FACE_DOWN = 0;
    public static final int FACE_UP = 1;
    public static final int FACE_NORTH = 2;
    public static final int FACE_SOUTH = 3;
    public static final int FACE_WEST = 4;
    public static final int FACE_EAST = 5;

    public record MeshResult(long key, byte[] bytes, int opaqueCount, int translucentCount) {
        public boolean isEmpty() {
            return opaqueCount == 0 && translucentCount == 0;
        }
    }

    public static final class Scratch {
        final int[] mask = new int[BrickPos.SIDE * BrickPos.SIDE];
        final byte[] rawBytes = new byte[DistantBrick.RAW_BYTES];
        final int[] selfVoxels = new int[BrickPos.VOLUME];
        final int[] neighborVoxels = new int[BrickPos.VOLUME];
        final int[] opaqueStart = new int[6];
        int[] quads = new int[2048];
        int count;

        void push(int lo, int hi) {
            int offset = count * 2;
            if (offset == quads.length) quads = Arrays.copyOf(quads, offset * 2);
            quads[offset] = lo;
            quads[offset + 1] = hi;
            ++count;
        }
    }

    /** Voxels of one brick, either all alike or stored individually. */
    private record Voxels(int[] raw, int uniform) {
        static Voxels of(DistantBrick brick, byte[] bytes, int[] target) {
            return new Voxels(brick.unpackInto(bytes, target), brick.uniformVoxel());
        }

        int at(int face, int plane, int u, int v) {
            if (raw == null) return uniform;
            if (face <= FACE_UP) return raw[BrickPos.index(u, plane, v)];
            if (face <= FACE_SOUTH) return raw[BrickPos.index(u, v, plane)];
            return raw[BrickPos.index(plane, v, u)];
        }
    }

    /**
     * neighbors[0..5] corresponds to FACE_DOWN, FACE_UP, FACE_NORTH, FACE_SOUTH, FACE_WEST, FACE_EAST.
     */
    public static MeshResult mesh(long key, DistantBrick brick, DistantBrick[] neighbors,
                                  DistantStyleTable styles, int minWorldY, int maxWorldY,
                                  boolean hasSky, boolean solidUnloadedBorder, Scratch scratch) {
        if (brick == null || brick.isEmpty()) return new MeshResult(key, null, 0, 0);
        scratch.count = 0;

        int lod = BrickPos.lod(key);
        int scale = BrickPos.voxelSize(lod);
        int originX = BrickPos.x(key) * (BrickPos.SIDE * scale);
        int originY = BrickPos.y(key) * (BrickPos.SIDE * scale);
        int originZ = BrickPos.z(key) * (BrickPos.SIDE * scale);

        int twoSidedMask = 0;
        Voxels self = Voxels.of(brick, scratch.rawBytes, scratch.selfVoxels);

        // The GPU culls opaque faces by direction. Translucent quads must follow all six groups.
        int opaque = 0;
        int passes = hasTranslucent(self, styles) ? 2 : 1;
        for (int pass = 0; pass < passes; ++pass) {
            boolean translucent = pass == 1;
            for (int face = 0; face < 6; ++face) {
                if (!translucent) scratch.opaqueStart[face] = scratch.count;
                Voxels adj = neighbors == null || neighbors[face] == null ? null
                        : Voxels.of(neighbors[face], scratch.rawBytes, scratch.neighborVoxels);
                for (int slice = 0; slice < BrickPos.SIDE; ++slice) {
                    if (!buildSliceMask(self, adj, face, slice, translucent, styles, originY, scale,
                            minWorldY, maxWorldY, hasSky, solidUnloadedBorder, scratch.mask)) continue;
                    twoSidedMask |= greedyMergeSlice(face, slice, translucent, self, adj, styles, scratch);
                }
            }
            if (!translucent) opaque = scratch.count;
        }

        if (scratch.count == 0) return new MeshResult(key, null, 0, 0);
        byte[] bytes = new byte[HEADER_BYTES + scratch.count * QUAD_BYTES];
        ByteBuffer out = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
        out.position(HEADER_BYTES);

        // Calculate the exact voxel bounds as we write both groups of quads.
        int minX = BrickPos.SIDE, minY = BrickPos.SIDE, minZ = BrickPos.SIDE;
        int maxX = 0, maxY = 0, maxZ = 0;
        for (int i = 0; i < scratch.count * 2; i += 2) {
            int lo = scratch.quads[i];
            out.putInt(lo).putInt(scratch.quads[i + 1]);
            int x = lo & 31;
            int y = (lo >>> 5) & 31;
            int z = (lo >>> 10) & 31;
            int w = ((lo >>> 15) & 31) + 1;
            int h = ((lo >>> 20) & 31) + 1;
            int face = (lo >>> 25) & 7;
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            minZ = Math.min(minZ, z);
            maxX = Math.max(maxX, x + (face <= FACE_SOUTH ? w : 1));
            maxY = Math.max(maxY, y + (face <= FACE_UP ? 1 : h));
            maxZ = Math.max(maxZ, z + (face <= FACE_UP ? h : face <= FACE_SOUTH ? 1 : w));
        }

        out.rewind();
        out.putFloat(originX).putFloat(originY).putFloat(originZ).putFloat(scale);
        for (int start : scratch.opaqueStart) out.putInt(start);
        out.putInt(opaque).putInt(scratch.count);
        out.putInt(minX | (minY << 8) | (minZ << 16));
        out.putInt(maxX | (maxY << 8) | (maxZ << 16));
        out.putInt(twoSidedMask).putInt(0);
        return new MeshResult(key, bytes, opaque, scratch.count - opaque);
    }

    private static boolean hasTranslucent(Voxels self, DistantStyleTable styles) {
        if (self.raw == null) return styles.isTranslucent(BrickPos.styleId(self.uniform));
        for (int voxel : self.raw) {
            int id = BrickPos.styleId(voxel);
            if (id != 0 && styles.isTranslucent(id)) return true;
        }
        return false;
    }

    private static boolean buildSliceMask(Voxels self, Voxels adj, int face, int slice,
                                          boolean translucentPass, DistantStyleTable styles,
                                          int originY, int scale, int minWorldY, int maxWorldY,
                                          boolean hasSky, boolean solidUnloadedBorder,
                                          int[] mask) {
        Arrays.fill(mask, 0);
        boolean any = false;

        int outside = slice + ((face & 1) == 0 ? -1 : 1);
        boolean border = outside < 0 || outside >= BrickPos.SIDE;
        boolean coarseBorder = scale > 1 && border;

        for (int v = 0; v < BrickPos.SIDE; ++v) {
            int rowBase = v << 5;
            for (int u = 0; u < BrickPos.SIDE; ++u) {
                int voxel = self.at(face, slice, u, v);
                int sid = BrickPos.styleId(voxel);
                if (sid == 0) continue;

                boolean isTrans = styles.isTranslucent(sid);
                if (isTrans != translucentPass) continue;

                int neighborVoxel;
                if (!border) {
                    neighborVoxel = self.at(face, outside, u, v);
                } else {
                    int neighborWorldY = originY + (face <= FACE_UP ? outside : v) * scale;
                    if (neighborWorldY < minWorldY) continue; // Never emit faces pointing into void below bedrock.
                    if (neighborWorldY >= maxWorldY) {
                        neighborVoxel = BrickPos.packAir(0, hasSky ? 15 : 0);
                    } else if (adj != null) {
                        neighborVoxel = adj.at(face, outside & 31, u, v);
                    } else {
                        if (solidUnloadedBorder) continue;
                        int selfSky = BrickPos.skyLight(voxel);
                        if (hasSky && face > FACE_UP && selfSky == 0 && styles.emission(sid) == 0) {
                            continue; // Cull underground skirts at edge of explored region.
                        }
                        int fallbackSky = hasSky ? (selfSky > 0 ? selfSky : 15) : 0;
                        neighborVoxel = BrickPos.packAir(BrickPos.blockLight(voxel), fallbackSky);
                    }
                }

                if (isFaceOccluded(sid, neighborVoxel, styles)) {
                    if (!coarseBorder || !styles.isFullCube(sid) || styles.renderClass(sid) != DistantStyleTable.CLASS_OPAQUE) continue;
                }

                int sky = BrickPos.skyLight(neighborVoxel);
                int blk = Math.max(BrickPos.blockLight(neighborVoxel), styles.emission(sid));
                if (!styles.isFullCube(sid) && !isTrans) {
                    sky = Math.max(sky, BrickPos.skyLight(voxel));
                    blk = Math.max(blk, BrickPos.blockLight(voxel));
                }
                // Keep fluid depth in the voxel's metadata bits until the rectangle is emitted.
                int depth = styles.isFluid(sid) ? BrickPos.meta(voxel) : 0;
                mask[rowBase + u] = BrickPos.packVoxel(sid, BrickPos.biomeId(voxel), blk, sky, depth);
                any = true;
            }
        }
        return any;
    }

    private static boolean isFaceOccluded(int selfStyle, int neighborVoxel, DistantStyleTable styles) {
        int nSid = BrickPos.styleId(neighborVoxel);
        if (nSid == 0) return false;

        byte selfClass = styles.renderClass(selfStyle);
        byte neighborClass = styles.renderClass(nSid);
        return neighborClass == DistantStyleTable.CLASS_OPAQUE && styles.isFullCube(nSid) || switch (selfClass) {
            case DistantStyleTable.CLASS_WATER, DistantStyleTable.CLASS_LEAVES,
                 DistantStyleTable.CLASS_LAVA -> selfClass == neighborClass;
            case DistantStyleTable.CLASS_TRANSLUCENT -> nSid == selfStyle;
            default -> false;
        };
    }

    private static int greedyMergeSlice(int face, int slice, boolean translucentPass,
                                        Voxels self, Voxels adj, DistantStyleTable styles, Scratch scratch) {
        int[] mask = scratch.mask;
        int twoSided = 0;
        int outside = slice + ((face & 1) == 0 ? -1 : 1);

        for (int v = 0; v < BrickPos.SIDE; ++v) {
            int row = v << 5;
            for (int u = 0; u < BrickPos.SIDE; ) {
                int hi = mask[row + u];
                if (hi == 0) {
                    ++u;
                    continue;
                }
                int w = 1;
                while (u + w < BrickPos.SIDE && mask[row + u + w] == hi) ++w;
                int h = 1;
                outer:
                while (v + h < BrickPos.SIDE) {
                    int nextRow = (v + h) << 5;
                    for (int k = 0; k < w; ++k) if (mask[nextRow + u + k] != hi) break outer;
                    ++h;
                }
                for (int dv = 0; dv < h; ++dv) {
                    int clearRow = (v + dv) << 5;
                    Arrays.fill(mask, clearRow + u, clearRow + u + w, 0);
                }

                int x = face <= FACE_SOUTH ? u : slice;
                int y = face <= FACE_UP ? slice : v;
                int z = face <= FACE_UP ? v : face <= FACE_SOUTH ? slice : u;
                int ao = 0;
                int sid = BrickPos.styleId(hi);
                if (!translucentPass && styles.isOpaque(sid) && styles.isFullCube(sid) && styles.emission(sid) == 0)
                    ao = surfaceOcclusion(face, outside, u, v, w, h, outside == (outside & 31) ? self : adj, styles);
                int lo = x | (y << 5) | (z << 10) | ((w - 1) << 15) | ((h - 1) << 20)
                        | (face << 25) | (BrickPos.meta(hi) << 28) | ((ao & 3) << 30);
                int packedHi = (hi & ~(BrickPos.META_MASK << BrickPos.META_SHIFT)) | ((ao >>> 2) << 30);

                scratch.push(lo, packedHi);
                if (translucentPass || styles.isDoubleSided(sid)) twoSided |= 1 << face;
                u += w;
            }
        }
        return twoSided;
    }

    private static int surfaceOcclusion(int face, int outside, int u, int v, int w, int h,
                                        Voxels voxels, DistantStyleTable styles) {
        if (voxels == null) return 0;
        int plane = outside & 31;
        int blocked = 0;
        for (int tv = v; tv < v + h; ++tv)
            blocked += isOccluder(face, plane, u - 1, tv, voxels, styles) + isOccluder(face, plane, u + w, tv, voxels, styles);
        for (int tu = u; tu < u + w; ++tu)
            blocked += isOccluder(face, plane, tu, v - 1, voxels, styles) + isOccluder(face, plane, tu, v + h, voxels, styles);
        if (blocked == 0) return 0;
        int area = w * h;
        return Math.min(15, (15 * blocked + 2 * area) / (4 * area));
    }

    private static int isOccluder(int face, int plane, int tu, int tv, Voxels voxels, DistantStyleTable styles) {
        if (tu < 0 || tu >= BrickPos.SIDE || tv < 0 || tv >= BrickPos.SIDE) return 0;
        int sid = BrickPos.styleId(voxels.at(face, plane, tu, tv));
        return (sid != 0 && styles.isOpaque(sid) && styles.isFullCube(sid)) ? 1 : 0;
    }

    private DistantMesher() {}
}
