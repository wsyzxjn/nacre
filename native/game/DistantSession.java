package dev.nacre;

import com.mojang.logging.LogUtils;
import dev.nacre.distant.DistantConfig;
import dev.nacre.distant.DistantStorage;
import dev.nacre.distant.DistantStyleTable;
import dev.nacre.distant.DistantTile;
import dev.nacre.distant.DistantTileMesher;
import dev.nacre.distant.DistantTracker;
import dev.nacre.distant.SeedGenProgram;
import dev.nacre.distant.TilePos;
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
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;

/** 2D column tiles, disk cache and mesh scheduling for one dimension. */
final class DistantSession {
    private static final Pattern NTILE_NAME = Pattern.compile("r\\.(\\d+)\\.(-?\\d+)\\.(-?\\d+)\\.ntile");
    private static final int MESH_BATCH = 96;
    private static final long SAVE_INTERVAL_NANOS = 10_000_000_000L;
    private static final int[] NB_DX = {0, 0, -1, 1};
    private static final int[] NB_DZ = {-1, 1, 0, 0};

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
    final DistantImporter importer;

    final AtomicBoolean cancelled = new AtomicBoolean();
    final AtomicLong mountainRevision = new AtomicLong();
    final AtomicInteger savedStyleRevision = new AtomicInteger();

    /** Explored columns only. Those that the CPU made up for unexplored terrain are kept apart in {@link #generated}. */
    final ConcurrentHashMap<Long, DistantTile>[] tiles;
    final ConcurrentHashMap<Long, DistantTile> generated = new ConcurrentHashMap<>();
    final Set<Long> rootTiles = ConcurrentHashMap.newKeySet();
    final Set<Long> realTiles = ConcurrentHashMap.newKeySet();
    final Set<Long> syntheticTiles = ConcurrentHashMap.newKeySet();
    final Set<Long> seedGenInFlight = ConcurrentHashMap.newKeySet();
    final Set<Long> loadedRegions = ConcurrentHashMap.newKeySet();
    final Set<Long> loadingRegions = ConcurrentHashMap.newKeySet();
    final Set<Long> diskRegions = ConcurrentHashMap.newKeySet();
    final Set<Long> dirtySaveRegions = ConcurrentHashMap.newKeySet();
    final Set<Long>[] dirtyMeshes;
    final Set<Long>[] dirtyDownsample;
    final ConcurrentHashMap<Long, GpuMeshInfo> gpuMeshes = new ConcurrentHashMap<>();
    final Set<Long> emptyMeshes = ConcurrentHashMap.newKeySet();
    final ConcurrentHashMap<Long, DistantTileMesher.MeshResult>[] pendingUploads;
    final ConcurrentLinkedQueue<Long> pendingRemovals = new ConcurrentLinkedQueue<>();
    final ConcurrentHashMap<Long, Long> dirtyOnlineChunks = new ConcurrentHashMap<>();
    final boolean seedGen = DistantConfig.seedGen();
    final SeedGenProgram seedGenProgram;
    final SeedGenCpu seedGenCpu;
    volatile boolean seedGenUploaded;

    final int workers = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
    final ExecutorService workerPool;
    final ExecutorService ioPool;
    final AtomicBoolean pumpScheduled = new AtomicBoolean();
    volatile Camera camera;
    volatile long lastSaveNanos = System.nanoTime();
    private Camera lastEnsure;
    int ensureCooldown;

    final ThreadLocal<DistantTileMesher.Scratch> scratch = ThreadLocal.withInitial(DistantTileMesher.Scratch::new);
    final ThreadLocal<ChunkExtractor> extractor;

    static final class ChunkExtractor {
        /** How far down the blocks below the surface are looked at to find the soil and the most common rock. */
        private static final int SOIL_DEPTH = 6;
        private static final int ROCK_DEPTH = 24;

        final DistantStyleTable styles;
        final ToIntFunction<BlockState> blocks;
        final ToIntFunction<Holder<Biome>> biomes;
        final boolean hasSky;
        private BlockState lastState;
        private int lastStyle;
        final int[] columnSky = new int[256];
        final int[] columnBlk = new int[256];
        final int[] biomeCache = new int[64];
        final int[] colBiome = new int[256];
        final boolean[] hasBiome = new boolean[256];
        final boolean[] inSpan = new boolean[256];
        final int[] curMinY = new int[256];
        final int[] curMaxY = new int[256];
        final int[] curTopStyle = new int[256];
        final int[] curSideStyle = new int[256];
        final int[] curSoil = new int[256];
        final int[] curRockStyle = new int[256];
        final int[] curRockLead = new int[256];
        final int[] curStyle = new int[256];
        final boolean[] inTree = new boolean[256];
        final int[] curBlk = new int[256];
        final int[] curSky = new int[256];
        final int[] fluidY = new int[256];
        final int[] fluidStyle = new int[256];
        final int[] fluidBlk = new int[256];
        final int[] fluidSky = new int[256];
        final int[] fluidDepth = new int[256];
        final int[] spanCount = new int[256];
        final int[] sMinY = new int[256 * DistantTile.MAX_SPANS];
        final int[] sMaxY = new int[256 * DistantTile.MAX_SPANS];
        final int[] sTop = new int[256 * DistantTile.MAX_SPANS];
        final int[] sSide = new int[256 * DistantTile.MAX_SPANS];
        final int[] sSoil = new int[256 * DistantTile.MAX_SPANS];
        final int[] sRock = new int[256 * DistantTile.MAX_SPANS];
        final boolean[] sTree = new boolean[256 * DistantTile.MAX_SPANS];
        final int[] sBlk = new int[256 * DistantTile.MAX_SPANS];
        final int[] sSky = new int[256 * DistantTile.MAX_SPANS];
        final DistantTile column = new DistantTile();

        ChunkExtractor(DistantStyleTable styles, ToIntFunction<BlockState> blocks, ToIntFunction<Holder<Biome>> biomes, boolean hasSky) {
            this.styles = styles;
            this.blocks = blocks;
            this.biomes = biomes;
            this.hasSky = hasSky;
        }

        void beginChunk() {
            lastState = null;
            Arrays.fill(columnSky, hasSky ? 15 : 0);
            Arrays.fill(columnBlk, 0);
            Arrays.fill(colBiome, 0);
            Arrays.fill(hasBiome, false);
            Arrays.fill(inSpan, false);
            Arrays.fill(fluidY, DistantTile.NO_Y);
            Arrays.fill(fluidStyle, 0);
            Arrays.fill(spanCount, 0);
        }

        private void closeSpan(int col) {
            if (!inSpan[col]) return;
            inSpan[col] = false;
            int cnt = spanCount[col];
            if (cnt < DistantTile.MAX_SPANS) {
                int idx = col * DistantTile.MAX_SPANS + cnt;
                sMinY[idx] = curMinY[col];
                sMaxY[idx] = curMaxY[col];
                sTop[idx] = curTopStyle[col];
                sSide[idx] = curSideStyle[col];
                sSoil[idx] = curSoil[col];
                sRock[idx] = curRockStyle[col];
                sTree[idx] = inTree[col];
                sBlk[idx] = curBlk[col];
                sSky[idx] = curSky[col];
                spanCount[col] = cnt + 1;
            } else {
                int idx = col * DistantTile.MAX_SPANS + DistantTile.MAX_SPANS - 1;
                if (curMinY[col] < sMinY[idx]) sMinY[idx] = curMinY[col];
            }
        }

        void feedSectionTopDown(int sy,
                                PalettedContainer<BlockState> states,
                                PalettedContainerRO<Holder<Biome>> biomeCells,
                                DataLayer blockLight, DataLayer skyLight,
                                boolean lightCorrect) {
            if (!lightCorrect || (skyLight != null && skyLight.isEmpty())) skyLight = null;
            if (states == null && blockLight != null && blockLight.isEmpty()) blockLight = null;
            if (states == null) {
                for (int c = 0; c < 256; ++c) {
                    closeSpan(c);
                    if (skyLight != null) {
                        columnSky[c] = skyLight.get(c & 15, 0, c >> 4);
                    }
                    columnBlk[c] = blockLight != null ? blockLight.get(c & 15, 0, c >> 4) : 0;
                }
                return;
            }
            for (int i = 0; i < 64; ++i) {
                biomeCache[i] = biomes.applyAsInt(biomeCells.get(i & 3, i >> 4, (i >> 2) & 3));
            }
            int baseY = sy << 4;
            for (int y = 15; y >= 0; --y) {
                int wy = baseY + y;
                int biomeY = (y >> 2) << 4;
                for (int z = 0; z < 16; ++z) {
                    int biomeRow = biomeY | ((z >> 2) << 2);
                    int colRow = z << 4;
                    for (int x = 0; x < 16; ++x) {
                        int col = colRow | x;
                        BlockState state = states.get(x, y, z);
                        if (state != lastState) {
                            lastState = state;
                            lastStyle = blocks.applyAsInt(state);
                        }
                        int style = lastStyle;
                        int blk = blockLight == null ? 0 : blockLight.get(x, y, z);
                        int prevSky = columnSky[col];
                        int prevBlk = columnBlk[col];
                        int sky = skyLight != null ? skyLight.get(x, y, z) : prevSky;
                        boolean blocked = style != 0 && styles.isOpaque(style) && styles.isFullCube(style);
                        int surfaceSky = hasSky ? (blocked ? Math.max(sky, prevSky) : sky) : 0;
                        if (hasSky) {
                            columnSky[col] = blocked ? 0 : (styles.isLeaves(style) ? Math.max(0, sky - 1) : sky);
                        }
                        columnBlk[col] = blocked ? 0 : blk;
                        int biome = biomeCache[biomeRow | (x >> 2)];
                        if (style == 0) {
                            closeSpan(col);
                            if (!hasBiome[col]) colBiome[col] = biome;
                            continue;
                        }
                        if (!hasBiome[col]) {
                            colBiome[col] = biome;
                            hasBiome[col] = true;
                        }
                        if (styles.isFluid(style)) {
                            closeSpan(col);
                            // Water in dark caves cannot be seen from anywhere on the surface.
                            boolean hidden = hasSky && spanCount[col] > 0 && Math.max(sky, prevSky) == 0;
                            if (fluidY[col] == DistantTile.NO_Y && !hidden) {
                                fluidY[col] = wy;
                                fluidStyle[col] = style;
                                fluidBlk[col] = Math.max(Math.max(blk, styles.emission(style)), prevBlk);
                                fluidSky[col] = hasSky ? Math.max(sky, prevSky) : 0;
                                fluidDepth[col] = DistantAppearance.waterDepthMeta(state);
                            }
                            continue;
                        }
                        int emit = Math.max(Math.max(blk, styles.emission(style)), blocked ? prevBlk : 0);
                        if (!inSpan[col] || style != curStyle[col]) {
                            boolean leaves = styles.isLeaves(style);
                            boolean tree = leaves || state.is(BlockTags.LOGS);
                            // A log directly under the leaves must not supply the sides of the whole crown.
                            if (inSpan[col] && (tree != inTree[col] || leaves != styles.isLeaves(curStyle[col])
                                    || styles.isTranslucent(style) != styles.isTranslucent(curStyle[col]))) closeSpan(col);
                            inTree[col] = tree;
                            curStyle[col] = style;
                        }
                        if (!inSpan[col]) {
                            inSpan[col] = true;
                            curMaxY[col] = wy;
                            curMinY[col] = wy;
                            curTopStyle[col] = style;
                            curSideStyle[col] = style;
                            curSoil[col] = 0;
                            curRockStyle[col] = style;
                            curRockLead[col] = 0;
                            curBlk[col] = emit;
                            curSky[col] = surfaceSky;
                        } else {
                            curMinY[col] = wy;
                            int depth = curMaxY[col] - wy;
                            if (depth <= 2) curSideStyle[col] = style;
                            if (depth <= 2 || depth <= SOIL_DEPTH && style == curSideStyle[col] && curSoil[col] == depth - 1) {
                                curSoil[col] = depth;
                            } else if (depth <= ROCK_DEPTH) {
                                if (style == curRockStyle[col]) ++curRockLead[col];
                                else if (--curRockLead[col] < 0) {
                                    curRockStyle[col] = style;
                                    curRockLead[col] = 1;
                                }
                            }
                        }
                    }
                }
            }
        }

        /** The span with the topmost ground if there is rock below its soil, or -1. */
        private int layeredSpan(int col) {
            int idx = col * DistantTile.MAX_SPANS, end = idx + spanCount[col];
            while (idx < end && sTree[idx]) ++idx;
            return idx < end && sMaxY[idx] - sSoil[idx] > sMinY[idx] && sRock[idx] != sSide[idx] ? idx : -1;
        }

        /** Stores a chunk. The ground becomes two spans, one of soil and one of the rock below, for which the deepest cave may have to go. */
        boolean writeQuadrant(DistantTile tile, int qx, int qz, boolean markOnline) {
            int offX = qx << 4;
            int offZ = qz << 4;
            boolean changed = tile.markPopulatedQuadrant(qx, qz);
            for (int col = 0; col < 256; ++col) closeSpan(col);
            for (int z = 0; z < 16; ++z) {
                for (int x = 0; x < 16; ++x) {
                    int src = (z << 4) | x;
                    column.clearColumn(0);
                    column.setBiome(0, colBiome[src]);
                    int base = src * DistantTile.MAX_SPANS;
                    int last = base + spanCount[src] - 1;
                    int layered = layeredSpan(src);
                    if (layered >= 0 && spanCount[src] == DistantTile.MAX_SPANS) {
                        if (layered == last) layered = -1;
                        else sMinY[last - 1] = sMinY[last--];
                    }
                    for (int idx = last; idx >= base; --idx) {
                        int bottom = sMinY[idx];
                        if (idx == layered) {
                            bottom = sMaxY[idx] - sSoil[idx];
                            column.addSpan(0, sMinY[idx], bottom - 1, sRock[idx], sRock[idx], 0, 0);
                        }
                        column.addSpan(0, bottom, sMaxY[idx], sTop[idx], sSide[idx], sBlk[idx], sSky[idx]);
                    }
                    if (fluidY[src] != DistantTile.NO_Y && fluidStyle[src] != 0) {
                        column.setFluid(0, fluidY[src], fluidStyle[src], fluidBlk[src], fluidSky[src], fluidDepth[src]);
                    }
                    changed |= tile.replaceColumn(TilePos.columnIndex(offX + x, offZ + z), column, 0);
                }
            }
            if (markOnline) tile.markOnlineQuadrant(qx, qz);
            tile.recomputeNonEmpty();
            return changed;
        }
    }

    record Camera(double x, double y, double z, int rangeChunks, DistantConfig.Detail detail, float focalPx) {
        boolean near(Camera other) {
            float f0 = Math.min(1200f, focalPx);
            float f1 = other == null ? 0f : Math.min(1200f, other.focalPx);
            return other != null && Math.abs(x - other.x) < 16.0 && Math.abs(y - other.y) < 16.0 && Math.abs(z - other.z) < 16.0
                    && rangeChunks == other.rangeChunks && detail == other.detail && Math.abs(f0 - f1) < 48f;
        }

        float distance(long key) {
            return DistantTracker.distanceToTile(key, x, z);
        }

        float meshRadius(int lod) {
            float rangeBlocks = rangeChunks * 16f;
            if (lod >= TilePos.MAX_LOD) return rangeBlocks + 1024f;
            float split = DistantTracker.splitRadius(lod + 1, detail, Math.min(1200f, focalPx)) * DistantTracker.MERGE_HYSTERESIS
                    + TilePos.tileBlocks(lod) * 2.5f;
            return Math.min(rangeBlocks + TilePos.tileBlocks(lod) * 2f, split);
        }

        float keepRadius(int lod) {
            if (lod >= 3) return rangeChunks * 16f + 1024f;
            return meshRadius(lod) + TilePos.tileBlocks(lod) * 3.5f;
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
        this.extractor = ThreadLocal.withInitial(() -> new ChunkExtractor(styles, appearance::resolveBlock, appearance::resolveBiome, hasSky));

        this.tiles = new ConcurrentHashMap[TilePos.LOD_COUNT];
        this.dirtyMeshes = new Set[TilePos.LOD_COUNT];
        this.dirtyDownsample = new Set[TilePos.LOD_COUNT];
        this.pendingUploads = new ConcurrentHashMap[TilePos.LOD_COUNT];
        for (int lod = 0; lod < TilePos.LOD_COUNT; ++lod) {
            this.tiles[lod] = new ConcurrentHashMap<>();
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
        SeedGenProgram compiled = null;
        SeedGenCpu cpuFallback = null;
        IntegratedServer sp = client.getSingleplayerServer();
        if (seedGen && sp != null) {
            ServerLevel serverLevel = sp.getLevel(dimension);
            if (serverLevel != null) {
                compiled = SeedGenCompiler.compile(serverLevel, appearance);
                if (compiled == null) {
                    cpuFallback = SeedGenCpu.create(serverLevel, appearance);
                }
            }
        }
        this.seedGenProgram = compiled;
        this.seedGenCpu = cpuFallback;

        workerPool = Executors.newFixedThreadPool(workers, Thread.ofPlatform()
                .name("Nacre-Distant-", 1).daemon().priority(Thread.NORM_PRIORITY - 1).factory());
        ioPool = Executors.newSingleThreadExecutor(Thread.ofPlatform()
                .name("Nacre-Distant-IO").daemon().priority(Thread.NORM_PRIORITY - 2).factory());
    }

    boolean withinMeshRadius(long key) {
        Camera view = camera;
        return view.distance(key) <= view.meshRadius(TilePos.lod(key));
    }

    static double distanceToRegion(long key, int span, double x, double z) {
        double minX = TilePos.x(key) * (double) span;
        double minZ = TilePos.z(key) * (double) span;
        double dx = Math.max(0.0, Math.max(minX - x, x - (minX + span)));
        double dz = Math.max(0.0, Math.max(minZ - z, z - (minZ + span)));
        return Math.hypot(dx, dz);
    }

    private void discoverDiskRegions() {
        Path cacheDir = storage.directory();
        if (!Files.isDirectory(cacheDir)) return;
        try (var stream = Files.list(cacheDir)) {
            for (Path p : stream.toList()) {
                Matcher m = NTILE_NAME.matcher(p.getFileName().toString());
                if (!m.matches()) continue;
                int lod = Integer.parseInt(m.group(1));
                int rx = Integer.parseInt(m.group(2));
                int rz = Integer.parseInt(m.group(3));
                if (lod >= 0 && lod <= TilePos.MAX_LOD) {
                    diskRegions.add(TilePos.regionKey(lod, rx, rz));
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

        // Load regions within the split radius, with one extra tile for neighboring columns.
        for (int lod = TilePos.MAX_LOD; lod >= 0; --lod) {
            float mRadius = view.meshRadius(lod);
            float radius = mRadius + TilePos.tileBlocks(lod);
            int regionSpanBlocks = TilePos.tileBlocks(lod) * 8;
            int minRx = Math.floorDiv((int) Math.floor(view.x - radius), regionSpanBlocks);
            int maxRx = Math.floorDiv((int) Math.floor(view.x + radius), regionSpanBlocks);
            int minRz = Math.floorDiv((int) Math.floor(view.z - radius), regionSpanBlocks);
            int maxRz = Math.floorDiv((int) Math.floor(view.z + radius), regionSpanBlocks);
            for (int rz = minRz; rz <= maxRz; ++rz) {
                for (int rx = minRx; rx <= maxRx; ++rx) {
                    long rKey = TilePos.regionKey(lod, rx, rz);
                    if (loadedRegions.contains(rKey)) continue;
                    if (!diskRegions.contains(rKey)) {
                        if (importer.complete()) loadedRegions.add(rKey);
                        continue;
                    }
                    if (loadingRegions.add(rKey)) ioPool.execute(() -> loadDiskRegion(rKey));
                }
            }

            // Queue any resident tiles that entered meshRadius after camera movement.
            boolean queued = false;
            for (var entry : tiles[lod].entrySet()) {
                Long key = entry.getKey();
                if (!canPublishTile(entry.getValue())) continue;
                if (gpuMeshes.containsKey(key) || emptyMeshes.contains(key)) continue;
                if (view.distance(key) <= mRadius && dirtyMeshes[lod].add(key)) queued = true;
            }
            if (queued) schedulePump();
        }

        // Evict saved low-LOD in-RAM tiles far beyond keepRadius to keep heap bounded during long flights.
        for (int lod = 0; lod <= 2; ++lod) {
            int regionSpan = TilePos.tileBlocks(lod) * 8;
            float evictDist = Math.max(view.keepRadius(lod) * 1.6f,
                    view.meshRadius(lod) + regionSpan + TilePos.tileBlocks(lod) * 2f);
            if (tiles[lod].size() <= 1024) continue;
            int evicted = 0;
            for (Long key : tiles[lod].keySet()) {
                if (evicted >= 256) break;
                long rKey = TilePos.regionOf(key);
                if (distanceToRegion(rKey, regionSpan, view.x, view.z) <= evictDist ||
                        dirtySaveRegions.contains(rKey) || !diskRegions.contains(rKey)) continue;
                tiles[lod].remove(key);
                dirtyMeshes[lod].remove(key);
                pendingUploads[lod].remove(key);
                loadedRegions.remove(rKey);
                if (gpuMeshes.remove(key) != null) pendingRemovals.add(key);
                ++evicted;
            }
        }
    }

    private void loadDiskRegion(long rKey) {
        if (cancelled.get()) return;
        int lod = TilePos.lod(rKey);
        var loaded = storage.loadRegion(lod, TilePos.x(rKey), TilePos.z(rKey));
        boolean queued = false;
        for (var entry : loaded.long2ObjectEntrySet()) {
            long key = entry.getLongKey();
            DistantTile tile = entry.getValue();
            DistantTile existing = tiles[lod].putIfAbsent(key, tile);
            if (existing == null) {
                queued |= publish(lod, key, tile);
                continue;
            }
            boolean changed;
            synchronized (existing) {
                changed = existing.merge(tile, false);
            }
            if (!changed) continue;
            queued |= publish(lod, key, existing);
            if (lod < TilePos.MAX_LOD) {
                dirtyDownsample[lod + 1].add(TilePos.parent(key));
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
        ChunkExtractor ext = extractor.get();
        ext.beginChunk();
        for (SectionSnapshot sec : snapshot.sections().reversed()) {
            if (cancelled.get()) return;
            ext.feedSectionTopDown(sec.sy(), sec.states(), sec.biomes(), sec.blockLight(), sec.skyLight(), true);
        }
        long key = TilePos.pack(0, cx >> 1, cz >> 1);
        int qx = cx & 1;
        int qz = cz & 1;
        DistantTile tile = tiles[0].computeIfAbsent(key, k -> new DistantTile());
        boolean changed;
        synchronized (tile) {
            changed = ext.writeQuadrant(tile, qx, qz, true);
        }
        finishEdit(key, tile, changed);
        schedulePump();
    }

    private void finishEdit(long key, DistantTile tile, boolean changed) {
        int lod = TilePos.lod(key);
        long region = TilePos.regionOf(key);
        if (!diskRegions.contains(region) && (lod >= 2 || importer.complete())) loadedRegions.add(region);
        if (changed) {
            dirtySaveRegions.add(region);
            publish(lod, key, tile);
            if (lod < TilePos.MAX_LOD) dirtyDownsample[lod + 1].add(TilePos.parent(key));
        } else if (canPublishTile(tile) && !gpuMeshes.containsKey(key) && !emptyMeshes.contains(key)) {
            queueMesh(lod, key, tile.isEmpty());
        }
    }

    /** Requests a new mesh near the camera. An empty tile has none, and elsewhere the old one only goes away. */
    private boolean queueMesh(int lod, long key, boolean empty) {
        boolean wanted = !empty && withinMeshRadius(key);
        if (empty) emptyMeshes.add(key);
        else emptyMeshes.remove(key);
        if (wanted) dirtyMeshes[lod].add(key);
        else dropMesh(lod, key);
        return wanted;
    }

    /**
     * Shows what is known about a tile and queues it together with its neighbors. While terrain can be generated from
     * the seed, a tile with unexplored parts keeps its generated mesh.
     */
    boolean publish(int lod, long key, DistantTile tile) {
        if (!canPublishTile(tile)) return false;
        realTiles.add(key);
        syntheticTiles.remove(key);
        generated.remove(key);
        if (lod == TilePos.MAX_LOD) rootTiles.add(key);
        boolean queued = queueMesh(lod, key, tile.isEmpty());
        markAdjacentDirty(key);
        return queued;
    }

    boolean canPublishTile(DistantTile tile) {
        return tile != null && (!seedGenActive() || tile.isComplete());
    }

    /** The columns that a tile shows, or null if there are none or only the GPU has them. */
    private DistantTile shownTile(long key) {
        DistantTile tile = tiles[TilePos.lod(key)].get(key);
        return canPublishTile(tile) ? tile : generated.get(key);
    }

    boolean seedGenActive() {
        return seedGen && (seedGenProgram != null || seedGenCpu != null);
    }

    void onGpuSeedGenCompleted(long key, int opaque, int water) {
        seedGenInFlight.remove(key);
        if (realTiles.contains(key)) return;
        int lod = TilePos.lod(key);
        syntheticTiles.add(key);
        if (lod == TilePos.MAX_LOD) rootTiles.add(key);
        if (opaque > 0 || water > 0) {
            emptyMeshes.remove(key);
            gpuMeshes.put(key, new GpuMeshInfo(opaque, water));
            if (lod >= 1) mountainRevision.incrementAndGet();
        } else {
            emptyMeshes.add(key);
        }
    }

    void submitCpuSeedGen(long key) {
        if (seedGenCpu == null || cancelled.get()) return;
        if (realTiles.contains(key) || !seedGenInFlight.add(key)) return;
        workerPool.execute(() -> {
            try {
                if (cancelled.get() || realTiles.contains(key)) return;
                int lod = TilePos.lod(key);
                DistantTile tile = seedGenCpu.generateTile(key);
                if (cancelled.get() || realTiles.contains(key)) return;
                syntheticTiles.add(key);
                if (lod == TilePos.MAX_LOD) rootTiles.add(key);
                generated.put(key, tile);
                if (queueMesh(lod, key, tile.isEmpty())) schedulePump();
            } catch (RuntimeException failure) {
                LogUtils.getLogger().warn("Cannot CPU-generate Nacre distant tile", failure);
            } finally {
                seedGenInFlight.remove(key);
            }
        });
    }

    private void dropMesh(int lod, long key) {
        dirtyMeshes[lod].remove(key);
        pendingUploads[lod].remove(key);
        if (gpuMeshes.remove(key) != null) pendingRemovals.add(key);
    }

    void markAdjacentDirty(long key) {
        int lod = TilePos.lod(key);
        for (int d = 0; d < 4; ++d) {
            long nb = TilePos.neighbor(key, NB_DX[d], NB_DZ[d]);
            DistantTile adj = shownTile(nb);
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
            for (int lod = 1; lod <= TilePos.MAX_LOD; ++lod) {
                Set<Long> set = dirtyDownsample[lod];
                if (set.isEmpty()) continue;
                for (long parentKey : takeBatch(set, 128)) {
                    if (cancelled.get()) return;
                    downsampleTile(lod, parentKey);
                }
            }
            batch = nearestDirtyMeshes();
        } finally {
            if (batch.isEmpty()) finishPump();
        }
        if (batch.isEmpty()) return;

        // Keys within a batch are distinct and the next pump waits for all of them,
        // so an older mesh can never replace a newer one of the same tile.
        List<Long> keys = batch;
        AtomicInteger next = new AtomicInteger();
        AtomicInteger remaining = new AtomicInteger(keys.size());
        Runnable work = () -> {
            for (int index; (index = next.getAndIncrement()) < keys.size();) {
                try {
                    if (!cancelled.get()) meshTile(keys.get(index));
                } catch (RuntimeException failure) {
                    LogUtils.getLogger().warn("Cannot mesh Nacre distant tile", failure);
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

    /** Takes up to one batch, coarse to fine and nearest to the camera first. */
    private List<Long> nearestDirtyMeshes() {
        List<Long> batch = new ArrayList<>(MESH_BATCH);
        Camera view = camera;
        for (int lod = TilePos.MAX_LOD; lod >= 0 && batch.size() < MESH_BATCH; --lod) {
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
        for (int lod = 0; lod <= TilePos.MAX_LOD; ++lod)
            if (!dirtyMeshes[lod].isEmpty() || !dirtyDownsample[lod].isEmpty()) return true;
        return false;
    }

    private void downsampleTile(int lod, long parentKey) {
        DistantTile parent = tiles[lod].computeIfAbsent(parentKey, k -> new DistantTile());
        boolean changed = false;
        synchronized (parent) {
            for (int q = 0; q < 4; ++q) {
                DistantTile child = tiles[lod - 1].get(TilePos.child(parentKey, q));
                if (child == null) continue;
                DistantTile snapshot = child.copy();
                changed |= parent.downsampleFromChild(q & 1, (q >>> 1) & 1, snapshot, styles);
            }
        }
        finishEdit(parentKey, parent, changed);
    }

    private void meshTile(long key) {
        int lod = TilePos.lod(key);
        DistantTile shown = shownTile(key);
        if (shown == null) return;
        DistantTile tile = shown.copy();
        DistantTile[] neighbors = new DistantTile[4];
        for (int d = 0; d < 4; ++d) {
            DistantTile nb = shownTile(TilePos.neighbor(key, NB_DX[d], NB_DZ[d]));
            if (nb != null) neighbors[d] = nb.copy();
        }
        DistantTileMesher.MeshResult result = DistantTileMesher.mesh(key, tile, neighbors, styles, scratch.get(), hasSky);
        if (result.isEmpty()) {
            emptyMeshes.add(key);
            dropMesh(lod, key);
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
        List<Long> deferred = new ArrayList<>();
        int taken = 0;
        for (var pending = dirtySaveRegions.iterator(); pending.hasNext() && taken < maxRegions; ++taken) {
            long rKey = pending.next();
            // One at a time, since tiles of regions without unsaved changes may leave the memory at any moment.
            pending.remove();
            int lod = TilePos.lod(rKey);
            int rx = TilePos.x(rKey);
            int rz = TilePos.z(rKey);
            boolean unloadedDisk = diskRegions.contains(rKey) && !loadedRegions.contains(rKey);
            if (unloadedDisk && maxRegions != Integer.MAX_VALUE) {
                deferred.add(rKey);
                continue;
            }
            Long2ObjectOpenHashMap<DistantTile> batch = new Long2ObjectOpenHashMap<>();
            for (int column = 0; column < 64; ++column) {
                long tk = TilePos.pack(lod, (rx << 3) + (column & 7), (rz << 3) + (column >> 3));
                DistantTile t = tiles[lod].get(tk);
                if (t != null) batch.put(tk, t.copy());
            }
            if (!batch.isEmpty()) {
                if (unloadedDisk) {
                    Long2ObjectOpenHashMap<DistantTile> onDisk = storage.loadRegion(lod, rx, rz);
                    for (var be : batch.long2ObjectEntrySet()) {
                        DistantTile diskTile = onDisk.get(be.getLongKey());
                        if (diskTile != null) {
                            be.getValue().merge(diskTile, false);
                        }
                    }
                }
                storage.saveRegion(lod, rx, rz, batch);
                diskRegions.add(rKey);
            }
        }
        dirtySaveRegions.addAll(deferred);
        if (dirtySaveRegions.isEmpty()) importer.saveManifest();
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
            return tiles[TilePos.lod(key)].containsKey(key)
                    || gpuMeshes.containsKey(key)
                    || emptyMeshes.contains(key);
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
            int childLod = TilePos.lod(parentKey) - 1;
            if (childLod < 0) return false;
            if (seedGenActive()) return true;
            return loadedRegions.contains(TilePos.regionOf(TilePos.child(parentKey, 0)));
        }

        @Override
        public boolean childrenComplete(long parentKey, double eyeX, double eyeZ, float maxRangeSq) {
            if (!seedGenActive()) return true;
            int childLod = TilePos.lod(parentKey) - 1;
            if (childLod < 0) return false;
            for (int q = 0; q < 4; ++q) {
                long child = TilePos.child(parentKey, q);
                if (!DistantTracker.withinRange(child, eyeX, eyeZ, maxRangeSq)) continue;
                if (!gpuMeshes.containsKey(child) && !emptyMeshes.contains(child)) return false;
            }
            return true;
        }
    };
}
