package dev.nacre;

import com.mojang.logging.LogUtils;
import dev.nacre.distant.BrickPos;
import dev.nacre.distant.DistantBrick;
import dev.nacre.distant.DistantConfig;
import dev.nacre.distant.DistantMesher;
import dev.nacre.distant.DistantStorage;
import dev.nacre.distant.DistantStyleTable;
import dev.nacre.distant.DistantTracker;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.dimension.DimensionType;

/** Bricks, disk cache and mesh scheduling for one dimension. */
final class DistantSession {
    private static final Pattern NLOD_NAME = Pattern.compile("r\\.(\\d+)\\.(-?\\d+)\\.(-?\\d+)\\.nlod");
    private static final int MESH_BATCH = 96;
    private static final long SAVE_INTERVAL_NANOS = 10_000_000_000L;

    record SectionSnapshot(
            int sy,
            PalettedContainer<BlockState> states,
            PalettedContainerRO<Holder<Biome>> biomes,
            DataLayer blockLight,
            DataLayer skyLight) {}

    record ChunkSnapshot(int cx, int cz, List<SectionSnapshot> sections) {}

    record GpuMeshInfo(int opaque, int water) {}

    final ResourceKey<Level> dimension;
    final DistantStorage storage;
    final DistantStyleTable styles = new DistantStyleTable();
    final DistantAppearance appearance = new DistantAppearance(styles);
    final int minWorldY;
    final int maxWorldY;
    final boolean hasSky;
    final boolean solidUnloadedBorder;
    final DistantImporter importer;

    final AtomicBoolean cancelled = new AtomicBoolean();
    final AtomicLong mountainRevision = new AtomicLong();
    final AtomicInteger savedStyleRevision = new AtomicInteger();

    final ConcurrentHashMap<Long, DistantBrick>[] bricks;
    final Set<Long> rootLod4 = ConcurrentHashMap.newKeySet();
    final Set<Long> loadedRegions = ConcurrentHashMap.newKeySet();
    final Set<Long> loadingRegions = ConcurrentHashMap.newKeySet();
    final Set<Long> diskRegions = ConcurrentHashMap.newKeySet();
    final Set<Long> dirtySaveRegions = ConcurrentHashMap.newKeySet();
    final Set<Long>[] dirtyMeshes;
    final Set<Long>[] dirtyDownsample;
    final ConcurrentHashMap<Long, GpuMeshInfo> gpuMeshes = new ConcurrentHashMap<>();
    final Set<Long> emptyMeshes = ConcurrentHashMap.newKeySet();
    final ConcurrentHashMap<Long, DistantMesher.MeshResult>[] pendingUploads;
    final ConcurrentLinkedQueue<Long> pendingRemovals = new ConcurrentLinkedQueue<>();
    final ConcurrentHashMap<Long, Long> dirtyOnlineChunks = new ConcurrentHashMap<>();

    final int workers = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
    final ExecutorService workerPool;
    final ExecutorService ioPool;
    final AtomicBoolean pumpScheduled = new AtomicBoolean();
    volatile Camera camera;
    volatile long lastSaveNanos = System.nanoTime();
    private Camera lastEnsure;
    int ensureCooldown;

    final ThreadLocal<DistantMesher.Scratch> scratch = ThreadLocal.withInitial(DistantMesher.Scratch::new);

    record Camera(double x, double y, double z, int rangeChunks, DistantConfig.Detail detail, float focalPx) {
        boolean near(Camera other) {
            return other != null && Math.abs(x - other.x) < 16.0 && Math.abs(y - other.y) < 16.0 && Math.abs(z - other.z) < 16.0
                    && rangeChunks == other.rangeChunks && detail == other.detail && Math.abs(focalPx - other.focalPx) < 48f;
        }

        float distance(long key) {
            return DistantTracker.distanceToBrick(key, x, y, z);
        }

        float meshRadius(int lod) {
            float rangeBlocks = rangeChunks * 16f;
            if (lod >= BrickPos.MAX_LOD) return rangeBlocks + 768f;
            float split = DistantTracker.splitRadius(lod + 1, detail, focalPx) * DistantTracker.MERGE_HYSTERESIS
                    + BrickPos.brickBlocks(lod) * 2.5f;
            return Math.min(rangeBlocks + BrickPos.brickBlocks(lod) * 2f, split);
        }

        float keepRadius(int lod) {
            if (lod >= 3) return rangeChunks * 16f + 1024f;
            return meshRadius(lod) + BrickPos.brickBlocks(lod) * 3.5f;
        }
    }

    @SuppressWarnings("unchecked")
    DistantSession(ClientLevel level, Path cacheDir, Path regionDir, Minecraft client, Camera camera) {
        this.camera = camera;
        this.dimension = level.dimension();
        this.storage = new DistantStorage(cacheDir);
        this.minWorldY = level.getMinY();
        this.maxWorldY = level.getMinY() + level.getHeight();
        this.hasSky = level.dimensionType().hasSkyLight();
        this.solidUnloadedBorder = level.dimensionType().skybox() == DimensionType.Skybox.NONE
                && level.dimension() == Level.NETHER;

        this.bricks = new ConcurrentHashMap[BrickPos.LOD_COUNT];
        this.dirtyMeshes = new Set[BrickPos.LOD_COUNT];
        this.dirtyDownsample = new Set[BrickPos.LOD_COUNT];
        this.pendingUploads = new ConcurrentHashMap[BrickPos.LOD_COUNT];
        for (int lod = 0; lod < BrickPos.LOD_COUNT; ++lod) {
            this.bricks[lod] = new ConcurrentHashMap<>();
            this.dirtyMeshes[lod] = ConcurrentHashMap.newKeySet();
            this.dirtyDownsample[lod] = ConcurrentHashMap.newKeySet();
            this.pendingUploads[lod] = new ConcurrentHashMap<>();
        }

        this.appearance.bindClientResources(client);
        var savedPalette = storage.loadPalette();
        if (savedPalette != null) {
            this.appearance.restoreSavedPalette(savedPalette.styles(), savedPalette.biomes());
            discoverDiskRegions();
        }
        this.savedStyleRevision.set(styles.revision());
        this.importer = new DistantImporter(this, level, regionDir);

        workerPool = Executors.newFixedThreadPool(workers, Thread.ofPlatform()
                .name("Nacre-Distant-", 1).daemon().priority(Thread.NORM_PRIORITY - 1).factory());
        ioPool = Executors.newSingleThreadExecutor(Thread.ofPlatform()
                .name("Nacre-Distant-IO").daemon().priority(Thread.NORM_PRIORITY - 2).factory());
    }

    boolean withinMeshRadius(long key) {
        Camera view = camera;
        return view.distance(key) <= view.meshRadius(BrickPos.lod(key));
    }

    static double distanceToRegion(long key, int span, double x, double z) {
        double minX = BrickPos.x(key) * (double) span;
        double minZ = BrickPos.z(key) * (double) span;
        double dx = Math.max(0.0, Math.max(minX - x, x - (minX + span)));
        double dz = Math.max(0.0, Math.max(minZ - z, z - (minZ + span)));
        return Math.hypot(dx, dz);
    }

    private void discoverDiskRegions() {
        Path cacheDir = storage.directory();
        if (!Files.isDirectory(cacheDir)) return;
        try (var stream = Files.list(cacheDir)) {
            for (Path p : stream.toList()) {
                Matcher m = NLOD_NAME.matcher(p.getFileName().toString());
                if (!m.matches()) continue;
                int lod = Integer.parseInt(m.group(1));
                int rx = Integer.parseInt(m.group(2));
                int rz = Integer.parseInt(m.group(3));
                if (lod >= 0 && lod <= BrickPos.MAX_LOD) {
                    diskRegions.add(BrickPos.regionKey(lod, rx, rz));
                }
            }
        } catch (IOException ignored) {
        }
    }

    void ensureRegionsAroundCamera(Camera view) {
        camera = view;
        if (view.near(lastEnsure) && ++ensureCooldown < 90) return;
        ensureCooldown = 0;
        lastEnsure = view;

        // Load LOD 4 regions within range immediately; load finer LOD regions within their split radius.
        for (int lod = BrickPos.MAX_LOD; lod >= 0; --lod) {
            float mRadius = view.meshRadius(lod);
            float radius = mRadius + BrickPos.brickBlocks(lod);
            int regionSpanBlocks = BrickPos.brickBlocks(lod) * 8;
            int minRx = Math.floorDiv((int) Math.floor(view.x - radius), regionSpanBlocks);
            int maxRx = Math.floorDiv((int) Math.floor(view.x + radius), regionSpanBlocks);
            int minRz = Math.floorDiv((int) Math.floor(view.z - radius), regionSpanBlocks);
            int maxRz = Math.floorDiv((int) Math.floor(view.z + radius), regionSpanBlocks);
            for (int rz = minRz; rz <= maxRz; ++rz) {
                for (int rx = minRx; rx <= maxRx; ++rx) {
                    long rKey = BrickPos.regionKey(lod, rx, rz);
                    if (loadedRegions.contains(rKey)) continue;
                    if (!diskRegions.contains(rKey)) {
                        if (importer.complete()) loadedRegions.add(rKey);
                        continue;
                    }
                    if (loadingRegions.add(rKey)) ioPool.execute(() -> loadDiskRegion(rKey));
                }
            }

            // Queue any resident bricks that entered meshRadius after camera movement.
            boolean queued = false;
            for (var entry : bricks[lod].entrySet()) {
                long key = entry.getKey();
                if (gpuMeshes.containsKey(key) || emptyMeshes.contains(key)) continue;
                if (view.distance(key) <= mRadius && dirtyMeshes[lod].add(key)) queued = true;
            }
            if (queued) schedulePump();
        }

        // Evict saved low-LOD in-RAM bricks far beyond keepRadius to keep heap bounded during long flights.
        for (int lod = 0; lod <= 2; ++lod) {
            int regionSpan = BrickPos.brickBlocks(lod) * 8;
            float evictDist = Math.max(view.keepRadius(lod) * 1.6f,
                    view.meshRadius(lod) + regionSpan + BrickPos.brickBlocks(lod) * 2f);
            if (bricks[lod].size() <= 1024) continue;
            int evicted = 0;
            for (var entry : bricks[lod].entrySet()) {
                if (evicted >= 256) break;
                long key = entry.getKey();
                long rKey = BrickPos.regionOf(key);
                if (dirtySaveRegions.contains(rKey) || !diskRegions.contains(rKey)) continue;
                if (distanceToRegion(rKey, regionSpan, view.x, view.z) > evictDist) {
                    bricks[lod].remove(key);
                    dirtyMeshes[lod].remove(key);
                    pendingUploads[lod].remove(key);
                    loadedRegions.remove(rKey);
                    if (gpuMeshes.remove(key) != null) pendingRemovals.add(key);
                    ++evicted;
                }
            }
        }
    }

    private void loadDiskRegion(long rKey) {
        if (cancelled.get()) return;
        int lod = BrickPos.lod(rKey);
        var loaded = storage.loadRegion(lod, BrickPos.x(rKey), BrickPos.z(rKey));
        boolean queued = false;
        for (var entry : loaded.long2ObjectEntrySet()) {
            long key = entry.getLongKey();
            DistantBrick brick = entry.getValue();
            DistantBrick existing = bricks[lod].putIfAbsent(key, brick);
            if (existing == null) {
                if (lod == BrickPos.MAX_LOD) rootLod4.add(key);
                if (brick.isEmpty()) emptyMeshes.add(key);
                else if (withinMeshRadius(key)) {
                    dirtyMeshes[lod].add(key);
                    queued = true;
                }
                continue;
            }
            boolean changed, empty;
            synchronized (existing) {
                changed = existing.mergeMissingOctantsFrom(brick);
                if (changed) existing.compactStorage();
                empty = existing.isEmpty();
            }
            if (lod == BrickPos.MAX_LOD) rootLod4.add(key);
            if (!changed) continue;
            queued |= publish(lod, key, empty);
            if (lod < BrickPos.MAX_LOD) {
                dirtyDownsample[lod + 1].add(BrickPos.parent(key));
                queued = true;
            }
        }
        loadedRegions.add(rKey);
        loadingRegions.remove(rKey);
        if (queued) schedulePump();
    }

    void submitOnlineChunk(ChunkSnapshot snapshot) {
        if (snapshot == null || cancelled.get()) return;
        workerPool.execute(() -> ingestSnapshot(snapshot));
    }

    private void ingestSnapshot(ChunkSnapshot snapshot) {
        if (cancelled.get()) return;
        int cx = snapshot.cx();
        int cz = snapshot.cz();
        int[] sectionVoxels = new int[4096];
        int[] columnSky = hasSky ? new int[256] : null;
        if (columnSky != null) Arrays.fill(columnSky, 15);

        // captureChunk walks bottom-up. Propagate fallback skylight in the opposite direction.
        for (SectionSnapshot sec : snapshot.sections().reversed()) {
            if (cancelled.get()) return;
            buildSectionVoxels(sec.states(), sec.biomes(), sec.blockLight(), sec.skyLight(), true, columnSky, sectionVoxels);
            writeLod0Octant(cx, sec.sy(), cz, sectionVoxels);
        }
        schedulePump();
    }

    void buildSectionVoxels(PalettedContainer<BlockState> states,
                                    PalettedContainerRO<Holder<Biome>> biomes,
                                    DataLayer blockLight, DataLayer skyLight,
                                    boolean lightCorrect, int[] columnSky, int[] out) {
        if (!lightCorrect || (skyLight != null && skyLight.isEmpty())) skyLight = null;
        if (states == null && blockLight != null && blockLight.isEmpty()) blockLight = null;
        if (states == null && blockLight == null && skyLight == null && columnSky == null) {
            Arrays.fill(out, 0);
            return;
        }

        int[] biomeCache = null;
        if (states != null) {
            biomeCache = new int[64];
            for (int i = 0; i < biomeCache.length; ++i) {
                biomeCache[i] = appearance.resolveBiome(biomes.get(i & 3, i >> 4, (i >> 2) & 3));
            }
        }
        for (int y = 15; y >= 0; --y) {
            for (int z = 0; z < 16; ++z) {
                int row = (y << 8) | (z << 4);
                int biomeRow = ((y >> 2) << 4) | ((z >> 2) << 2);
                for (int x = 0; x < 16; ++x) {
                    BlockState state = states == null ? null : states.get(x, y, z);
                    int style = appearance.resolveBlock(state);
                    int block = blockLight == null ? 0 : blockLight.get(x, y, z);
                    int column = (z << 4) | x;
                    int sky = 0;
                    if (skyLight != null) sky = skyLight.get(x, y, z);
                    else if (columnSky != null) sky = columnSky[column];
                    if (columnSky != null) {
                        boolean blocked = style != 0 && styles.isOpaque(style) && styles.isFullCube(style);
                        columnSky[column] = blocked ? 0 : sky;
                    }
                    if (style == 0) {
                        out[row | x] = BrickPos.packAir(block, sky);
                    } else {
                        int biome = biomeCache[biomeRow | (x >> 2)];
                        int meta = styles.isFluid(style) ? appearance.waterDepthMeta(state) : 0;
                        out[row | x] = BrickPos.packVoxel(style, biome, Math.max(block, styles.emission(style)), sky, meta);
                    }
                }
            }
        }
    }

    private void writeLod0Octant(int cx, int sy, int cz, int[] sectionVoxels) {
        long key = BrickPos.pack(0, cx >> 1, sy >> 1, cz >> 1);
        int ox = cx & 1, oy = sy & 1, oz = cz & 1;
        DistantBrick brick = bricks[0].computeIfAbsent(key, k -> new DistantBrick());
        boolean wasEmpty;
        int changes;
        synchronized (brick) {
            wasEmpty = brick.isEmpty();
            changes = brick.writeOctant(ox, oy, oz, sectionVoxels);
            brick.markOnlineOctant(ox, oy, oz);
            if (changes != 0) brick.compactStorage();
        }
        finishEdit(key, brick, wasEmpty, changes);
    }

    private void finishEdit(long key, DistantBrick brick, boolean wasEmpty, int changes) {
        int lod = BrickPos.lod(key);
        long region = BrickPos.regionOf(key);
        if (!diskRegions.contains(region) && (lod >= 2 || importer.complete())) loadedRegions.add(region);
        if (lod == BrickPos.MAX_LOD) rootLod4.add(key);
        if (changes == 0) {
            if (gpuMeshes.containsKey(key) || emptyMeshes.contains(key)) return;
            // Unchanged online sections may need meshing, but not saving. A newly
            // downsampled parent still needs its initial empty state persisted.
            if (lod == 0) {
                if (!brick.isEmpty() && withinMeshRadius(key)) dirtyMeshes[0].add(key);
                return;
            }
        }
        dirtySaveRegions.add(region);
        queueMesh(lod, key, brick.isEmpty());
        markAdjacentDirty(key, wasEmpty && !brick.isEmpty() ? DistantBrick.ALL_FACES : changes);
        if (changes != 0 && lod < BrickPos.MAX_LOD) dirtyDownsample[lod + 1].add(BrickPos.parent(key));
    }

    /** Drops the mesh of an empty brick, or requests one near the camera. */
    private boolean queueMesh(int lod, long key, boolean empty) {
        if (empty) {
            markEmpty(lod, key);
            return false;
        }
        emptyMeshes.remove(key);
        if (!withinMeshRadius(key)) return false;
        dirtyMeshes[lod].add(key);
        return true;
    }

    /** Queues a loaded or imported brick together with its neighbors. */
    boolean publish(int lod, long key, boolean empty) {
        boolean queued = queueMesh(lod, key, empty);
        if (queued) markAdjacentDirty(key, DistantBrick.ALL_FACES);
        return queued;
    }

    void markEmpty(int lod, long key) {
        emptyMeshes.add(key);
        pendingUploads[lod].remove(key);
        if (gpuMeshes.remove(key) != null) pendingRemovals.add(key);
    }

    private static long neighbor(long key, int face) {
        Direction dir = Direction.from3DDataValue(face);
        return BrickPos.neighbor(key, dir.getStepX(), dir.getStepY(), dir.getStepZ());
    }

    void markAdjacentDirty(long key, int faces) {
        int lod = BrickPos.lod(key);
        for (int f = 0; f < 6; ++f) {
            if ((faces & (1 << f)) == 0) continue;
            long nb = neighbor(key, f);
            DistantBrick adj = bricks[lod].get(nb);
            if (adj != null && !adj.isEmpty() && withinMeshRadius(nb)) dirtyMeshes[lod].add(nb);
        }
    }

    void schedulePump() {
        if (!cancelled.get() && pumpScheduled.compareAndSet(false, true)) workerPool.execute(this::pumpWork);
    }

    private static List<Long> takeBatch(Set<Long> pending, int limit) {
        List<Long> batch = new ArrayList<>(Math.min(pending.size(), limit));
        var it = pending.iterator();
        while (it.hasNext() && batch.size() < limit) {
            batch.add(it.next());
            it.remove();
        }
        return batch;
    }

    private void pumpWork() {
        List<Long> batch = List.of();
        try {
            // Bottom-up downsample cascade LOD 1 -> 4.
            for (int lod = 1; lod <= BrickPos.MAX_LOD; ++lod) {
                Set<Long> set = dirtyDownsample[lod];
                if (set.isEmpty()) continue;
                for (long parentKey : takeBatch(set, 128)) {
                    if (cancelled.get()) return;
                    downsampleBrick(lod, parentKey);
                }
            }
            batch = nearestDirtyMeshes();
        } finally {
            if (batch.isEmpty()) finishPump();
        }
        if (batch.isEmpty()) return;

        // Keys within a batch are distinct and the next pump waits for all of them,
        // so an older mesh can never replace a newer one of the same brick.
        List<Long> keys = batch;
        AtomicInteger next = new AtomicInteger();
        AtomicInteger remaining = new AtomicInteger(keys.size());
        Runnable work = () -> {
            for (int index; (index = next.getAndIncrement()) < keys.size();) {
                try {
                    if (!cancelled.get()) meshBrick(keys.get(index));
                } catch (RuntimeException failure) {
                    LogUtils.getLogger().warn("Cannot mesh Nacre distant brick", failure);
                } finally {
                    if (remaining.decrementAndGet() == 0) finishPump();
                }
            }
        };
        // Repeated edits coalesce while they wait, so only first builds are spread over the pool.
        long fresh = keys.stream().filter(key -> !gpuMeshes.containsKey(key)).count();
        if (fresh * 2 > keys.size() && !cancelled.get()) {
            for (int helper = 1; helper < workers && helper < keys.size(); ++helper) workerPool.execute(work);
        }
        work.run();
    }

    /** Takes up to one batch, coarse to fine (LOD 4 -> 0) and nearest to the camera first. */
    private List<Long> nearestDirtyMeshes() {
        List<Long> batch = new ArrayList<>(MESH_BATCH);
        Camera view = camera;
        for (int lod = BrickPos.MAX_LOD; lod >= 0 && batch.size() < MESH_BATCH; --lod) {
            Set<Long> levelSet = dirtyMeshes[lod];
            if (levelSet.isEmpty()) continue;
            List<Long> candidates = new ArrayList<>(levelSet);
            candidates.sort(Comparator.comparingDouble(view::distance));
            for (long key : candidates) {
                if (batch.size() >= MESH_BATCH) break;
                if (levelSet.remove(key)) batch.add(key);
            }
        }
        return batch;
    }

    private void finishPump() {
        pumpScheduled.set(false);
        if (!cancelled.get() && hasPendingWork()) schedulePump();
    }

    private boolean hasPendingWork() {
        for (int lod = 0; lod <= BrickPos.MAX_LOD; ++lod)
            if (!dirtyMeshes[lod].isEmpty() || !dirtyDownsample[lod].isEmpty()) return true;
        return false;
    }

    private void downsampleBrick(int lod, long parentKey) {
        DistantBrick parent = bricks[lod].computeIfAbsent(parentKey, k -> new DistantBrick());
        boolean wasEmpty;
        int changes = 0;
        synchronized (parent) {
            wasEmpty = parent.isEmpty();
            for (int oct = 0; oct < 8; ++oct) {
                DistantBrick child = bricks[lod - 1].get(BrickPos.child(parentKey, oct));
                if (child == null) continue;
                DistantBrick snapshot = child.copy();
                int ox = oct & 1;
                int oy = (oct >>> 1) & 1;
                int oz = (oct >>> 2) & 1;
                changes |= parent.downsampleFromChild(ox, oy, oz, snapshot, styles);
                if (snapshot.onlineOctantMask() != 0) parent.markOnlineOctant(ox, oy, oz);
            }
            if (changes != 0) parent.compactStorage();
        }
        finishEdit(parentKey, parent, wasEmpty, changes);
    }

    private void meshBrick(long key) {
        int lod = BrickPos.lod(key);
        DistantBrick rawBrick = bricks[lod].get(key);
        if (rawBrick == null) return;
        DistantBrick brick = rawBrick.copy();
        DistantBrick[] neighbors = new DistantBrick[6];
        for (int f = 0; f < 6; ++f) {
            DistantBrick nb = bricks[lod].get(neighbor(key, f));
            if (nb != null) neighbors[f] = nb.copy();
        }
        DistantMesher.MeshResult result = DistantMesher.mesh(
                key, brick, neighbors, styles, minWorldY, maxWorldY, hasSky, solidUnloadedBorder, scratch.get());
        if (result.isEmpty()) {
            markEmpty(lod, key);
        } else {
            emptyMeshes.remove(key);
            pendingUploads[lod].put(key, result);
        }
    }

    void maybeScheduleSave() {
        long now = System.nanoTime();
        if (now - lastSaveNanos < SAVE_INTERVAL_NANOS) return;
        lastSaveNanos = now;
        if (dirtySaveRegions.isEmpty() && !importer.unsaved() && styles.revision() == savedStyleRevision.get()) return;
        ioPool.execute(() -> flushDirtyToDisk(24));
    }

    void flushDirtyToDisk(int maxRegions) {
        int rev = styles.revision();
        if (rev != savedStyleRevision.get()) {
            storage.savePalette(styles);
            savedStyleRevision.set(rev);
        }
        importer.saveManifest();
        List<Long> deferred = new ArrayList<>();
        for (long rKey : takeBatch(dirtySaveRegions, maxRegions)) {
            int lod = BrickPos.lod(rKey);
            int rx = BrickPos.x(rKey);
            int rz = BrickPos.z(rKey);
            boolean unloadedDisk = diskRegions.contains(rKey) && !loadedRegions.contains(rKey);
            if (unloadedDisk && maxRegions != Integer.MAX_VALUE) {
                deferred.add(rKey);
                continue;
            }
            Long2ObjectOpenHashMap<DistantBrick> batch = new Long2ObjectOpenHashMap<>();
            int bottom = Math.floorDiv(minWorldY, BrickPos.brickBlocks(lod));
            int top = Math.floorDiv(maxWorldY - 1, BrickPos.brickBlocks(lod));
            for (int column = 0; column < 64; ++column) {
                for (int y = bottom; y <= top; ++y) {
                    long bk = BrickPos.pack(lod, (rx << 3) + (column & 7), y, (rz << 3) + (column >> 3));
                    DistantBrick b = bricks[lod].get(bk);
                    if (b != null) batch.put(bk, b.copy());
                }
            }
            if (!batch.isEmpty()) {
                if (unloadedDisk) {
                    Long2ObjectOpenHashMap<DistantBrick> onDisk = storage.loadRegion(lod, rx, rz);
                    for (var be : batch.long2ObjectEntrySet()) {
                        DistantBrick diskBrick = onDisk.get(be.getLongKey());
                        if (diskBrick != null) {
                            DistantBrick copy = be.getValue();
                            copy.mergeMissingOctantsFrom(diskBrick);
                            copy.compactStorage();
                        }
                    }
                }
                storage.saveRegion(lod, rx, rz, batch);
                diskRegions.add(rKey);
            }
        }
        dirtySaveRegions.addAll(deferred);
    }

    void close() {
        cancelled.set(true);
        workerPool.shutdownNow();
        ioPool.execute(() -> flushDirtyToDisk(Integer.MAX_VALUE));
        ioPool.shutdown();
        try {
            ioPool.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    final DistantTracker.Residency residency = new DistantTracker.Residency() {
        @Override
        public boolean exists(long key) {
            return bricks[BrickPos.lod(key)].containsKey(key);
        }

        @Override
        public boolean hasReadyMesh(long key) {
            return gpuMeshes.containsKey(key);
        }

        @Override
        public boolean isEmpty(long key) {
            return emptyMeshes.contains(key);
        }

        @Override
        public boolean childrenLoaded(long parentKey) {
            int childLod = BrickPos.lod(parentKey) - 1;
            if (childLod < 0) return false;
            return loadedRegions.contains(BrickPos.regionOf(BrickPos.child(parentKey, 0)));
        }
    };
}
