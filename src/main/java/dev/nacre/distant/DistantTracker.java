package dev.nacre.distant;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;

/**
 * Direction-independent top-down 2D column-tile quadtree LOD selector with smooth Bayer 4x4
 * dither crossfading between a parent tile and its 4 children, in both directions.
 */
public final class DistantTracker {
    public static final float MERGE_HYSTERESIS = 1.12f;
    public static final long FADE_NANOS = 320_000_000L;

    /** bits 0..3 = fade step (0=solid, 1..15=dither threshold), bit 4 = fade-in mode (children), else fade-out (parent). */
    public static final int FADE_IN_BIT = 1 << 4;

    public interface Residency {
        boolean exists(long key);
        boolean hasReadyMesh(long key);
        boolean isEmpty(long key);
        default boolean childrenLoaded(long parentKey) {
            return true;
        }
        default boolean childrenComplete(long parentKey, double eyeX, double eyeZ, float maxRangeSq) {
            return true;
        }
    }

    /** Stays as it was while a node is out of view. Whatever turns up again has to look like before. */
    private final LongOpenHashSet splitNodes = new LongOpenHashSet();
    /** The nodes in view in the last selection. Only what was on the screen can fade into something else. */
    private LongOpenHashSet seen = new LongOpenHashSet();
    private LongOpenHashSet nextSeen = new LongOpenHashSet();
    private final Long2LongOpenHashMap fadeStartNanos = new Long2LongOpenHashMap();
    private final LongArrayList selected = new LongArrayList(1024);
    private final IntArrayList selectedMeta = new IntArrayList(1024);
    private final LongArrayList frontier = new LongArrayList(512);
    private float[] sortDist = new float[1024];

    public DistantTracker() {
        fadeStartNanos.defaultReturnValue(Long.MIN_VALUE / 2);
    }

    public void reset() {
        splitNodes.clear();
        seen.clear();
        fadeStartNanos.clear();
        selected.clear();
        selectedMeta.clear();
    }

    public static float splitRadius(int lod, DistantConfig.Detail detail, float focalPx) {
        float clampedFocal = Math.max(256f, Math.min(2048f, focalPx));
        return TilePos.tileBlocks(lod) * clampedFocal / detail.subdivisionPx;
    }

    public IntArrayList selectedMeta() {
        return selectedMeta;
    }

    public LongArrayList select(double eyeX, double eyeY, double eyeZ, float rangeBlocks,
                                DistantConfig.Detail detail, float focalPx,
                                LongSet rootKeys, Residency residency) {
        return select(eyeX, eyeY, eyeZ, rangeBlocks, detail, focalPx, -64, 320, rootKeys, residency, null, null, 0L);
    }

    public LongArrayList select(double eyeX, double eyeY, double eyeZ, float rangeBlocks,
                                DistantConfig.Detail detail, float focalPx,
                                int minWorldY, int maxWorldY,
                                LongSet rootKeys, Residency residency,
                                DistantProjection.View view,
                                DistantProjection.SectionMask sectionMask) {
        return select(eyeX, eyeY, eyeZ, rangeBlocks, detail, focalPx, minWorldY, maxWorldY, rootKeys, residency, view, sectionMask, 0L);
    }

    public LongArrayList select(double eyeX, double eyeY, double eyeZ, float rangeBlocks,
                                DistantConfig.Detail detail, float focalPx,
                                int minWorldY, int maxWorldY,
                                LongSet rootKeys, Residency residency,
                                DistantProjection.View view,
                                DistantProjection.SectionMask sectionMask,
                                long nowNanos) {
        selected.clear();
        selectedMeta.clear();
        if (rangeBlocks <= 0f || rootKeys.isEmpty()) return selected;

        float maxRangeSq = rangeBlocks * rangeBlocks;
        nextSeen.clear();
        for (long root : rootKeys) {
            if (!withinRange(root, eyeX, eyeZ, maxRangeSq)) continue;
            traverse(root, eyeX, eyeY, eyeZ, maxRangeSq, detail, focalPx,
                    minWorldY, maxWorldY, residency, view, sectionMask, nowNanos, 0);
        }
        LongOpenHashSet swap = seen;
        seen = nextSeen;
        nextSeen = swap;
        splitNodes.removeIf(key -> distanceToTile(key, eyeX, eyeZ)
                >= splitRadius(TilePos.lod(key), detail, focalPx) * MERGE_HYSTERESIS);
        fadeStartNanos.values().removeIf(start -> nowNanos - start >= FADE_NANOS);
        sortFrontToBack(eyeX, eyeZ);
        return selected;
    }

    private void traverse(long key, double eyeX, double eyeY, double eyeZ, float maxRangeSq,
                          DistantConfig.Detail detail, float focalPx,
                          int minWorldY, int maxWorldY,
                          Residency residency, DistantProjection.View view,
                          DistantProjection.SectionMask sectionMask,
                          long nowNanos, int inheritedFadeMeta) {
        int lod = TilePos.lod(key);
        if (view != null && !view.sees(key, eyeX, eyeY, eyeZ, minWorldY, maxWorldY)) return;
        if (sectionMask != null && lod <= 2 && maxWorldY > minWorldY) {
            int chunks = TilePos.tileBlocks(lod) >>> 4;
            int secX = TilePos.x(key) * chunks;
            int secZ = TilePos.z(key) * chunks;
            int minSecY = Math.floorDiv(minWorldY, 16);
            int maxSecY = Math.floorDiv(maxWorldY - 1, 16);
            if (sectionMask.isColumnInterior(secX, minSecY, maxSecY, secZ, chunks)) return;
        }
        nextSeen.add(key);

        boolean meshed = residency.hasReadyMesh(key);
        boolean wasSplit = splitNodes.contains(key);
        boolean fading = nowNanos - fadeStartNanos.get(key) < FADE_NANOS;
        boolean near = lod > 0 && distanceToTile(key, eyeX, eyeZ)
                < splitRadius(lod, detail, focalPx) * (wasSplit ? MERGE_HYSTERESIS : 1f);
        // An empty sample grid is resolved at this level. Finer grids may still contain islands or builds.
        boolean refine = near || !meshed && !residency.isEmpty(key);
        boolean ready = lod > 0 && (refine || wasSplit || fading)
                && childrenReady(key, eyeX, eyeZ, maxRangeSq, residency);
        boolean split = ready && refine;
        if (split != wasSplit) {
            if (split) splitNodes.add(key);
            else splitNodes.remove(key);
            fading = nowNanos > 0L && meshed && ready && seen.contains(key);
            if (fading) {
                long elapsed = Math.min(FADE_NANOS, nowNanos - fadeStartNanos.get(key));
                fadeStartNanos.put(key, nowNanos - (FADE_NANOS - elapsed));
            } else {
                fadeStartNanos.remove(key);
            }
        }

        int step = 0;
        if (fading && meshed && ready && inheritedFadeMeta == 0) {
            long elapsed = Math.min(FADE_NANOS - 1L, nowNanos - fadeStartNanos.get(key));
            step = (int) (elapsed * 15L / FADE_NANOS) + 1;
            if (!split) step = 16 - step;
        }
        if (meshed && (step != 0 || !split)) {
            selected.add(key);
            selectedMeta.add(step != 0 ? step : inheritedFadeMeta);
        }
        if (step == 0 && !split) return;

        int childFadeMeta = step != 0 ? step | FADE_IN_BIT : inheritedFadeMeta;
        for (int q = 0; q < 4; ++q) {
            long child = TilePos.child(key, q);
            if (!residency.exists(child)) continue;
            if (!withinRange(child, eyeX, eyeZ, maxRangeSq)) continue;
            traverse(child, eyeX, eyeY, eyeZ, maxRangeSq, detail, focalPx,
                    minWorldY, maxWorldY, residency, view, sectionMask, nowNanos, childFadeMeta);
        }
    }

    private static boolean childrenReady(long parentKey, double eyeX, double eyeZ, float maxRangeSq, Residency residency) {
        if (!residency.childrenLoaded(parentKey)
                || !residency.childrenComplete(parentKey, eyeX, eyeZ, maxRangeSq)) return false;
        boolean anyExisting = false;
        for (int q = 0; q < 4; ++q) {
            long child = TilePos.child(parentKey, q);
            if (!withinRange(child, eyeX, eyeZ, maxRangeSq)) continue;
            if (!residency.exists(child)) continue;
            anyExisting = true;
            if (!residency.isEmpty(child) && !residency.hasReadyMesh(child)) return false;
        }
        return anyExisting;
    }

    public void collectDemand(double eyeX, double eyeY, double eyeZ, float rangeBlocks,
                              DistantConfig.Detail detail, float focalPx,
                              int minWorldY, int maxWorldY,
                              Residency residency, DistantProjection.View view,
                              LongArrayList outByPriority) {
        outByPriority.clear();
        if (rangeBlocks <= 0f || maxWorldY <= minWorldY) return;
        int rootLod = TilePos.MAX_LOD;
        int rootSize = TilePos.tileBlocks(rootLod);
        int minRx = Math.floorDiv((int) Math.floor(eyeX - rangeBlocks), rootSize);
        int maxRx = Math.floorDiv((int) Math.floor(eyeX + rangeBlocks), rootSize);
        int minRz = Math.floorDiv((int) Math.floor(eyeZ - rangeBlocks), rootSize);
        int maxRz = Math.floorDiv((int) Math.floor(eyeZ + rangeBlocks), rootSize);
        float maxRangeSq = rangeBlocks * rangeBlocks;

        frontier.clear();
        for (int rz = minRz; rz <= maxRz; ++rz) {
            for (int rx = minRx; rx <= maxRx; ++rx) {
                long root = TilePos.pack(rootLod, rx, rz);
                if (!withinRange(root, eyeX, eyeZ, maxRangeSq)) continue;
                frontier.add(root);
            }
        }

        // Breadth-first coarse-to-fine traversal across all quadrants so coarse horizon fills
        // uniformly in every direction and visible parents never deadlock on offscreen siblings.
        int next = 0;
        for (int lod = rootLod; lod > 0 && next < frontier.size(); --lod) {
            int end = frontier.size();
            float splitThresh = splitRadius(lod, detail, focalPx);
            int beforeOut = outByPriority.size();
            while (next < end) {
                long key = frontier.getLong(next++);
                if (view != null && !view.sees(key, eyeX, eyeY, eyeZ, minWorldY, maxWorldY)) continue;
                // Children have already been checked before joining the queue.
                if (lod == rootLod && !residency.hasReadyMesh(key) && !residency.isEmpty(key)) {
                    outByPriority.add(key);
                    continue;
                }
                if (distanceToTile(key, eyeX, eyeZ) >= splitThresh) continue;
                for (int q = 0; q < 4; ++q) {
                    long child = TilePos.child(key, q);
                    if (!withinRange(child, eyeX, eyeZ, maxRangeSq)) continue;
                    if (!residency.hasReadyMesh(child) && !residency.isEmpty(child)) {
                        outByPriority.add(child);
                    } else if (lod > 1) {
                        frontier.add(child);
                    }
                }
            }
            if (outByPriority.size() - beforeOut >= 32 || outByPriority.size() >= 256) break;
        }
    }

    public static float distanceToTile(long key, double eyeX, double eyeZ) {
        int size = TilePos.tileBlocks(TilePos.lod(key));
        double minX = TilePos.x(key) * (double) size;
        double minZ = TilePos.z(key) * (double) size;
        double dx = Math.max(0.0, Math.max(minX - eyeX, eyeX - (minX + size)));
        double dz = Math.max(0.0, Math.max(minZ - eyeZ, eyeZ - (minZ + size)));
        return (float) Math.hypot(dx, dz);
    }

    public static boolean withinRange(long key, double eyeX, double eyeZ, float maxRangeSq) {
        int size = TilePos.tileBlocks(TilePos.lod(key));
        double minX = TilePos.x(key) * (double) size;
        double minZ = TilePos.z(key) * (double) size;
        double dx = Math.max(0.0, Math.max(minX - eyeX, eyeX - (minX + size)));
        double dz = Math.max(0.0, Math.max(minZ - eyeZ, eyeZ - (minZ + size)));
        return (float) (dx * dx + dz * dz) <= maxRangeSq;
    }

    private void sortFrontToBack(double eyeX, double eyeZ) {
        int n = selected.size();
        if (n <= 1) return;
        long[] keys = selected.elements();
        int[] meta = selectedMeta.elements();
        if (sortDist.length < n) sortDist = new float[keys.length];
        for (int i = 0; i < n; ++i) {
            long k = keys[i];
            int size = TilePos.tileBlocks(TilePos.lod(k));
            double dx = (TilePos.x(k) + 0.5) * size - eyeX;
            double dz = (TilePos.z(k) + 0.5) * size - eyeZ;
            sortDist[i] = (float) (dx * dx + dz * dz);
        }
        quickSort(keys, meta, sortDist, 0, n - 1);
    }

    private static void quickSort(long[] keys, int[] meta, float[] dist, int lo, int hi) {
        while (lo < hi) {
            if (hi - lo < 16) {
                for (int i = lo + 1; i <= hi; ++i) {
                    long k = keys[i];
                    int m = meta[i];
                    float d = dist[i];
                    int j = i - 1;
                    while (j >= lo && dist[j] > d) {
                        keys[j + 1] = keys[j];
                        meta[j + 1] = meta[j];
                        dist[j + 1] = dist[j];
                        --j;
                    }
                    keys[j + 1] = k;
                    meta[j + 1] = m;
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
                    int tm = meta[i]; meta[i] = meta[j]; meta[j] = tm;
                    float td = dist[i]; dist[i] = dist[j]; dist[j] = td;
                    ++i; --j;
                }
            }
            if (j - lo < hi - i) {
                if (lo < j) quickSort(keys, meta, dist, lo, j);
                lo = i;
            } else {
                if (i < hi) quickSort(keys, meta, dist, i, hi);
                hi = j;
            }
        }
    }

    public static LongArrayList selectMountainCasters(double eyeX, double eyeZ, float radiusBlocks,
                                                      LongSet rootKeys, Residency residency) {
        LongArrayList out = new LongArrayList(256);
        float limit = radiusBlocks + 256f;
        float limitSq = limit * limit;
        for (long root : rootKeys)
            if (withinRange(root, eyeX, eyeZ, limitSq)) collectShadowNode(root, eyeX, eyeZ, limitSq, residency, out);
        return out;
    }

    private static void collectShadowNode(long key, double eyeX, double eyeZ, float limitSq,
                                          Residency residency, LongArrayList out) {
        int lod = TilePos.lod(key);
        float splitAt = lod >= 5 ? Float.POSITIVE_INFINITY : lod == 4 ? 1150f : lod == 3 ? 640f : 320f;
        boolean split = lod > 1 && childrenReady(key, eyeX, eyeZ, limitSq, residency)
                && distanceToTile(key, eyeX, eyeZ) < splitAt;
        if (!split) {
            if (residency.hasReadyMesh(key)) {
                out.add(key);
                return;
            }
            if (lod == 0 || residency.isEmpty(key) || !childrenReady(key, eyeX, eyeZ, limitSq, residency)) return;
        }
        for (int q = 0; q < 4; ++q) {
            long child = TilePos.child(key, q);
            if (!residency.exists(child) || !withinRange(child, eyeX, eyeZ, limitSq)) continue;
            collectShadowNode(child, eyeX, eyeZ, limitSq, residency, out);
        }
    }
}
