package dev.nacre;

import dev.nacre.distant.BrickPos;
import dev.nacre.distant.DistantBrick;
import dev.nacre.distant.DistantConfig;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

/** Imports a singleplayer world's saved regions into a distant session on its worker threads. */
final class DistantImporter {
    private final DistantSession session;
    private final Path regionDir;
    private final LevelHeightAccessor heightAccessor;
    private final PalettedContainerFactory containerFactory;
    private final Long2LongOpenHashMap manifest;
    private final AtomicBoolean manifestDirty = new AtomicBoolean();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean hasDeferred = new AtomicBoolean();
    private final AtomicInteger deferredRetries = new AtomicInteger();
    final AtomicInteger importedRegions = new AtomicInteger();
    volatile int totalRegions;
    private volatile long finishedNanos;
    private volatile DistantSession.Camera lastScan;

    DistantImporter(DistantSession session, ClientLevel level, Path regionDir) {
        this.session = session;
        this.regionDir = regionDir;
        this.heightAccessor = LevelHeightAccessor.create(level.getMinY(), level.getHeight());
        this.containerFactory = PalettedContainerFactory.create(level.registryAccess());
        this.manifest = session.storage.loadImportedManifest();
    }

    boolean complete() {
        return !running.get() && (regionDir == null || !DistantConfig.autoImport() || finishedNanos != 0L);
    }

    boolean unsaved() {
        return manifestDirty.get();
    }

    void saveManifest() {
        if (!manifestDirty.compareAndSet(true, false)) return;
        Long2LongOpenHashMap copy;
        synchronized (manifest) {
            copy = new Long2LongOpenHashMap(manifest);
        }
        session.storage.saveImportedManifest(copy);
    }

    void scan() {
        if (regionDir == null || !DistantConfig.autoImport()) return;
        long finished = finishedNanos;
        if (finished != 0L) {
            boolean retryDeferred = hasDeferred.get() && deferredRetries.get() < 4;
            long cooldown = retryDeferred ? 4_000_000_000L : 15_000_000_000L;
            if (System.nanoTime() - finished < cooldown) return;
            if (!retryDeferred) {
                var view = session.camera;
                double moved = Math.hypot(view.x() - lastScan.x(), view.z() - lastScan.z());
                if (moved < 256.0 && view.rangeChunks() <= lastScan.rangeChunks()) return;
            }
        }
        if (!running.compareAndSet(false, true)) return;
        boolean retryDeferred = hasDeferred.getAndSet(false) && deferredRetries.get() < 4;
        if (retryDeferred) {
            deferredRetries.incrementAndGet();
        } else if (finished != 0L) {
            deferredRetries.set(0);
        }
        final boolean checkMtime = (finished == 0L) || retryDeferred;
        lastScan = session.camera;
        session.workerPool.execute(() -> {
            try {
                var view = session.camera;
                int camCx = Math.floorDiv((int) Math.floor(view.x()), 16);
                int camCz = Math.floorDiv((int) Math.floor(view.z()), 16);
                List<DistantRegionScanner.RegionEntry> pending;
                synchronized (manifest) {
                    pending = DistantRegionScanner.discoverPending(
                            regionDir, camCx, camCz, view.rangeChunks(), manifest, checkMtime);
                }
                totalRegions = pending.size();
                importedRegions.set(0);
                if (pending.isEmpty()) {
                    finishedNanos = System.nanoTime();
                    running.set(false);
                    return;
                }
                ConcurrentLinkedQueue<DistantRegionScanner.RegionEntry> queue = new ConcurrentLinkedQueue<>(pending);
                int scanners = Math.min(2, pending.size());
                AtomicInteger activeScanners = new AtomicInteger(scanners);
                Runnable scanWorker = () -> {
                    try {
                        DistantRegionScanner.RegionEntry entry;
                        while (!session.cancelled.get() && DistantConfig.enabled() && DistantConfig.autoImport()
                                && (entry = queue.poll()) != null) {
                            importRegion(entry);
                        }
                    } finally {
                        if (activeScanners.decrementAndGet() == 0) {
                            finishedNanos = System.nanoTime();
                            running.set(false);
                        }
                    }
                };
                for (int i = 1; i < scanners; ++i) {
                    session.workerPool.execute(scanWorker);
                }
                scanWorker.run();
            } catch (RuntimeException failure) {
                finishedNanos = System.nanoTime();
                running.set(false);
                throw failure;
            }
        });
    }

    /**
     * Streams a single .mca region (32x32 chunks) through local LOD 0 -> LOD 1 -> global LOD 2..4,
     * LZ4-compacting immediately and spilling distant LOD 0/1 bricks straight to .nlod disk cache
     * so Java heap stays tiny even across hundreds of regions.
     */
    private void importRegion(DistantRegionScanner.RegionEntry entry) {
        Long2ObjectOpenHashMap<DistantBrick> local0 = new Long2ObjectOpenHashMap<>(512);
        int[] sectionVoxels = new int[4096];
        int[] columnSky = session.hasSky ? new int[256] : null;

        for (int attempt = 0; attempt < 3 && !session.cancelled.get(); ++attempt) {
            local0.clear();
            boolean ok = DistantRegionScanner.scanRegion(entry, heightAccessor, containerFactory, session.cancelled,
                    new DistantRegionScanner.ChunkSink() {
                        @Override
                        public void accept(int cx, int cz, SerializableChunkData data) {
                            if (columnSky != null) Arrays.fill(columnSky, 15);
                            boolean lightOk = data.lightCorrect();
                            List<SerializableChunkData.SectionData> secs = new ArrayList<>(data.sectionData());
                            secs.sort((a, b) -> Integer.compare(b.y(), a.y()));
                            for (var sec : secs) {
                                if (session.cancelled.get()) return;
                                LevelChunkSection chunkSection = sec.chunkSection();
                                if (chunkSection == null) continue;
                                boolean airOnly = chunkSection.hasOnlyAir();
                                session.buildSectionVoxels(airOnly ? null : chunkSection.getStates(),
                                        airOnly ? null : chunkSection.getBiomes(),
                                        sec.blockLight(), sec.skyLight(), lightOk, columnSky, sectionVoxels);
                                long key = BrickPos.pack(0, cx >> 1, sec.y() >> 1, cz >> 1);
                                DistantBrick brick = local0.computeIfAbsent(key, k -> new DistantBrick());
                                brick.writeOctant(cx & 1, sec.y() & 1, cz & 1, sectionVoxels);
                            }
                        }

                        @Override
                        public void onRegionComplete(int rx, int rz, long mtimeMillis) {
                            if (session.cancelled.get()) return;
                            commitRegion(rx, rz, mtimeMillis, local0);
                        }
                    });
            if (ok) return;
            if (attempt < 2) {
                try {
                    Thread.sleep(250L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        if (!session.cancelled.get()) {
            hasDeferred.set(true);
        }
    }

    private void commitRegion(int mcaRx, int mcaRz, long mtimeMillis,
                              Long2ObjectOpenHashMap<DistantBrick> local0) {
        // Each .mca region maps to one LOD 1 cache region.
        Long2ObjectOpenHashMap<DistantBrick> local1 = new Long2ObjectOpenHashMap<>(128);
        for (var e : local0.long2ObjectEntrySet()) {
            long k0 = e.getLongKey();
            DistantBrick b0 = e.getValue();
            DistantBrick existing0 = session.bricks[0].get(k0);
            if (existing0 != null) {
                synchronized (existing0) {
                    if (existing0.mergeMissingOctantsFrom(b0)) existing0.compactStorage();
                    b0 = existing0.copy();
                }
                e.setValue(b0);
            } else {
                b0.compactStorage();
            }
            DistantBrick b1 = local1.computeIfAbsent(BrickPos.parent(k0), k -> new DistantBrick());
            b1.downsampleFromChild(BrickPos.x(k0) & 1, BrickPos.y(k0) & 1, BrickPos.z(k0) & 1, b0, session.styles);
        }

        // Save all LOD 0/1 regions, but retain only nearby ones in memory.
        publishLevel(0, local0);
        local0.clear();

        // Compact LOD 1 and cascade into global LOD 2 -> 3 -> 4 (LOD 2+ are tiny & stay LZ4-compacted).
        LongOpenHashSet dirty2 = new LongOpenHashSet();
        for (var e : local1.long2ObjectEntrySet()) {
            long k1 = e.getLongKey();
            DistantBrick b1 = e.getValue();
            b1.compactStorage();
            long p2 = BrickPos.parent(k1);
            DistantBrick b2 = session.bricks[2].computeIfAbsent(p2, k -> new DistantBrick());
            synchronized (b2) {
                b2.downsampleFromChild(BrickPos.x(k1) & 1, BrickPos.y(k1) & 1, BrickPos.z(k1) & 1, b1, session.styles);
                b2.compactStorage();
            }
            dirty2.add(p2);
        }
        publishLevel(1, local1);
        local1.clear();

        // Finalize touched LOD 2 bricks and cascade into LOD 3 and LOD 4.
        for (long k2 : dirty2) {
            DistantBrick b2 = session.bricks[2].get(k2);
            if (b2 == null) continue;
            long r2 = BrickPos.regionOf(k2);
            if (!session.diskRegions.contains(r2)) session.loadedRegions.add(r2);
            session.dirtySaveRegions.add(r2);
            session.publish(2, k2, b2.isEmpty());
            session.dirtyDownsample[3].add(BrickPos.parent(k2));
        }

        synchronized (manifest) {
            manifest.put(DistantRegionScanner.packRegion(mcaRx, mcaRz), mtimeMillis);
        }
        manifestDirty.set(true);
        importedRegions.incrementAndGet();
        session.schedulePump();
    }

    private void publishLevel(int lod, Long2ObjectOpenHashMap<DistantBrick> local) {
        if (local.isEmpty()) return;
        Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<DistantBrick>> byRegion = new Long2ObjectOpenHashMap<>();
        for (var e : local.long2ObjectEntrySet()) {
            long key = e.getLongKey();
            byRegion.computeIfAbsent(BrickPos.regionOf(key), k -> new Long2ObjectOpenHashMap<>())
                    .put(key, e.getValue());
        }

        var view = session.camera;
        int regionSpan = BrickPos.brickBlocks(lod) * 8;

        for (var regEntry : byRegion.long2ObjectEntrySet()) {
            long rKey = regEntry.getLongKey();
            var batch = regEntry.getValue();
            session.diskRegions.add(rKey);
            session.ioPool.execute(() -> {
                if (!session.cancelled.get()) session.storage.saveRegion(lod, BrickPos.x(rKey), BrickPos.z(rKey), batch);
            });

            // Far imports can still fill missing data in bricks already held for online edits.
            boolean keepInRam = DistantSession.distanceToRegion(rKey, regionSpan, view.x(), view.z()) <= view.keepRadius(lod);
            for (var be : batch.long2ObjectEntrySet()) {
                long key = be.getLongKey();
                DistantBrick brick = be.getValue();
                DistantBrick existing = keepInRam ? session.bricks[lod].putIfAbsent(key, brick) : session.bricks[lod].get(key);
                boolean empty;
                if (existing != null) {
                    synchronized (existing) {
                        boolean changed = (lod == 1)
                                ? existing.replaceFrom(brick)
                                : existing.mergeMissingOctantsFrom(brick);
                        if (changed) existing.compactStorage();
                        empty = existing.isEmpty();
                    }
                } else {
                    empty = brick.isEmpty();
                }
                if (keepInRam) session.publish(lod, key, empty);
            }
            if (keepInRam) session.loadedRegions.add(rKey);
        }
    }
}
