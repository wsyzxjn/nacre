package dev.nacre.distant;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import org.joml.FrustumIntersection;

/**
 * Direction-independent top-down octree LOD selector.
 * Guarantees:
 * - No ancestor and descendant are ever drawn simultaneously (zero overlap / Z-fighting).
 * - A parent node splits into children only when all existing non-empty children are ready on GPU
 *   (zero holes during streaming).
 * - Hysteresis (1.0x split vs 1.12x merge) prevents boundary flicker.
 */
public final class DistantTracker {
    public static final float MERGE_HYSTERESIS = 1.12f;

    public interface Residency {
        boolean exists(long key);
        boolean hasReadyMesh(long key);
        boolean isEmpty(long key);
        default boolean childrenLoaded(long parentKey) {
            return true;
        }
    }

    private LongOpenHashSet splitNodes = new LongOpenHashSet();
    private LongOpenHashSet nextSplits = new LongOpenHashSet();
    private final LongArrayList selected = new LongArrayList(1024);
    private float[] sortDist = new float[1024];

    public void reset() {
        splitNodes.clear();
        nextSplits.clear();
        selected.clear();
    }

    public static float splitRadius(int lod, DistantConfig.Detail detail, float focalPx) {
        float clampedFocal = Math.max(256f, Math.min(1280f, focalPx));
        return BrickPos.brickBlocks(lod) * clampedFocal / detail.subdivisionPx;
    }

    public LongArrayList select(double eyeX, double eyeY, double eyeZ, float rangeBlocks,
                                DistantConfig.Detail detail, float focalPx,
                                LongSet rootLod4Keys, Residency residency) {
        return select(eyeX, eyeY, eyeZ, rangeBlocks, detail, focalPx, rootLod4Keys, residency, null, null);
    }

    public LongArrayList select(double eyeX, double eyeY, double eyeZ, float rangeBlocks,
                                DistantConfig.Detail detail, float focalPx,
                                LongSet rootLod4Keys, Residency residency,
                                FrustumIntersection frustum,
                                DistantProjection.SectionMask sectionMask) {
        selected.clear();
        if (rangeBlocks <= 0f || rootLod4Keys.isEmpty()) return selected;

        float maxRange = rangeBlocks + BrickPos.brickBlocks(BrickPos.MAX_LOD) * 0.87f;
        float maxRangeSq = maxRange * maxRange;
        nextSplits.clear();

        for (long root : rootLod4Keys) {
            if (!withinRange(root, eyeX, eyeZ, maxRangeSq)) continue;
            traverse(root, eyeX, eyeY, eyeZ, rangeBlocks, detail, focalPx, residency, frustum, sectionMask);
        }
        LongOpenHashSet swap = splitNodes;
        splitNodes = nextSplits;
        nextSplits = swap;
        sortFrontToBack(eyeX, eyeY, eyeZ);
        return selected;
    }

    private void traverse(long key, double eyeX, double eyeY, double eyeZ, float rangeBlocks,
                          DistantConfig.Detail detail, float focalPx,
                          Residency residency, FrustumIntersection frustum,
                          DistantProjection.SectionMask sectionMask) {
        int lod = BrickPos.lod(key);
        if (sectionMask != null) {
            int sizeChunks = 2 << lod;
            if (sectionMask.isFullyInterior(BrickPos.x(key) * sizeChunks, BrickPos.y(key) * sizeChunks,
                    BrickPos.z(key) * sizeChunks, sizeChunks)) {
                return;
            }
        }
        if (frustum != null) {
            int size = BrickPos.brickBlocks(lod);
            float minX = (float) (BrickPos.x(key) * (double) size - eyeX);
            float minY = (float) (BrickPos.y(key) * (double) size - eyeY);
            float minZ = (float) (BrickPos.z(key) * (double) size - eyeZ);
            if (!frustum.testAab(minX, minY, minZ, minX + size, minY + size, minZ + size)) return;
        }
        boolean split = false;
        if (lod > 0) {
            float threshold = splitRadius(lod, detail, focalPx);
            if (splitNodes.contains(key)) threshold *= MERGE_HYSTERESIS;
            split = distanceToBrick(key, eyeX, eyeY, eyeZ) < threshold && childrenReady(key, residency);
        }
        if (!split) {
            if (residency.hasReadyMesh(key)) {
                selected.add(key);
                return;
            }
            if (lod == 0 || !childrenReady(key, residency)) return;
        }

        // A missing parent needs all ready children. Only a normal split clips by range.
        nextSplits.add(key);
        float childMax = rangeBlocks + BrickPos.brickBlocks(lod - 1) * 0.87f;
        float childMaxSq = childMax * childMax;
        for (int oct = 0; oct < 8; ++oct) {
            long child = BrickPos.child(key, oct);
            if (!residency.exists(child) || residency.isEmpty(child)) continue;
            if (split && !withinRange(child, eyeX, eyeZ, childMaxSq)) continue;
            traverse(child, eyeX, eyeY, eyeZ, rangeBlocks, detail, focalPx, residency, frustum, sectionMask);
        }
    }

    private static boolean childrenReady(long parentKey, Residency residency) {
        if (!residency.childrenLoaded(parentKey)) return false;
        boolean anyExisting = false;
        for (int oct = 0; oct < 8; ++oct) {
            long child = BrickPos.child(parentKey, oct);
            if (!residency.exists(child)) continue;
            anyExisting = true;
            if (!residency.isEmpty(child) && !residency.hasReadyMesh(child)) return false;
        }
        return anyExisting;
    }

    public static float distanceToBrick(long key, double eyeX, double eyeY, double eyeZ) {
        int size = BrickPos.brickBlocks(BrickPos.lod(key));
        double minX = BrickPos.x(key) * (double) size;
        double minY = BrickPos.y(key) * (double) size;
        double minZ = BrickPos.z(key) * (double) size;
        double dx = Math.max(0.0, Math.max(minX - eyeX, eyeX - (minX + size)));
        double dy = Math.max(0.0, Math.max(minY - eyeY, eyeY - (minY + size)));
        double dz = Math.max(0.0, Math.max(minZ - eyeZ, eyeZ - (minZ + size)));
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static boolean withinRange(long key, double eyeX, double eyeZ, float maxRangeSq) {
        int size = BrickPos.brickBlocks(BrickPos.lod(key));
        double cx = (BrickPos.x(key) + 0.5) * size - eyeX;
        double cz = (BrickPos.z(key) + 0.5) * size - eyeZ;
        return (float) (cx * cx + cz * cz) <= maxRangeSq;
    }

    private void sortFrontToBack(double eyeX, double eyeY, double eyeZ) {
        int n = selected.size();
        if (n <= 1) return;
        // Keep the same tie ordering: translucent draws consume the keys in reverse.
        long[] keys = selected.elements();
        if (sortDist.length < n) sortDist = new float[keys.length];
        for (int i = 0; i < n; ++i) {
            long k = keys[i];
            int size = BrickPos.brickBlocks(BrickPos.lod(k));
            double dx = (BrickPos.x(k) + 0.5) * size - eyeX;
            double dy = (BrickPos.y(k) + 0.5) * size - eyeY;
            double dz = (BrickPos.z(k) + 0.5) * size - eyeZ;
            sortDist[i] = (float) (dx * dx + dy * dy + dz * dz);
        }
        quickSort(keys, sortDist, 0, n - 1);
    }

    private static void quickSort(long[] keys, float[] dist, int lo, int hi) {
        while (lo < hi) {
            if (hi - lo < 16) {
                for (int i = lo + 1; i <= hi; ++i) {
                    long k = keys[i];
                    float d = dist[i];
                    int j = i - 1;
                    while (j >= lo && dist[j] > d) {
                        keys[j + 1] = keys[j];
                        dist[j + 1] = dist[j];
                        --j;
                    }
                    keys[j + 1] = k;
                    dist[j + 1] = d;
                }
                return;
            }
            int mid = (lo + hi) >>> 1;
            float pivot = dist[mid];
            int i = lo, j = hi;
            while (i <= j) {
                while (dist[i] < pivot) ++i;
                while (dist[j] > pivot) --j;
                if (i <= j) {
                    long tk = keys[i]; keys[i] = keys[j]; keys[j] = tk;
                    float td = dist[i]; dist[i] = dist[j]; dist[j] = td;
                    ++i; --j;
                }
            }
            if (j - lo < hi - i) {
                if (lo < j) quickSort(keys, dist, lo, j);
                lo = i;
            } else {
                if (i < hi) quickSort(keys, dist, i, hi);
                hi = j;
            }
        }
    }

    /**
     * Selects opaque bricks for the 2048x2048 far mountain shadow map (covers +-1024 blocks around camera,
     * including offscreen mountains behind/beside camera). Uses LOD 1..3 for fast, crisp silhouettes.
     */
    public static LongArrayList selectMountainCasters(double eyeX, double eyeZ, float radiusBlocks,
                                                      LongSet rootLod4Keys, Residency residency) {
        LongArrayList out = new LongArrayList(256);
        float limit = radiusBlocks + 256f;
        float limitSq = limit * limit;
        for (long root : rootLod4Keys)
            if (withinRange(root, eyeX, eyeZ, limitSq)) collectShadowNode(root, eyeX, eyeZ, limitSq, residency, out);
        return out;
    }

    private static void collectShadowNode(long key, double eyeX, double eyeZ, float limitSq,
                                          Residency residency, LongArrayList out) {
        int lod = BrickPos.lod(key);
        float splitAt = lod == 4 ? 1150f : lod == 3 ? 640f : 320f;
        boolean split = lod > 1 && childrenReady(key, residency)
                && distanceToBrick(key, eyeX, 64.0, eyeZ) < splitAt;
        if (!split) {
            if (residency.hasReadyMesh(key)) {
                out.add(key);
                return;
            }
            if (lod == 0 || !childrenReady(key, residency)) return;
        }
        for (int oct = 0; oct < 8; ++oct) {
            long child = BrickPos.child(key, oct);
            if (!residency.exists(child) || residency.isEmpty(child)) continue;
            if (split && !withinRange(child, eyeX, eyeZ, limitSq)) continue;
            collectShadowNode(child, eyeX, eyeZ, limitSq, residency, out);
        }
    }
}
