package dev.nacre;

import dev.nacre.distant.BrickPos;
import dev.nacre.distant.DistantConfig;
import dev.nacre.distant.DistantMesher;
import dev.nacre.distant.DistantProjection;
import dev.nacre.distant.DistantTracker;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

public final class DistantWorld {
    private static final int MAX_UPLOADS_PER_FRAME = 64;
    private static final int MAX_UPLOAD_BYTES_PER_FRAME = 4 << 20;
    private static final int MAX_GPU_RESIDENT = 12288;

    static {
        DistantConfig.init(FabricLoader.getInstance().getConfigDir());
    }

    private final DistantTracker tracker = new DistantTracker();
    private final ByteBuffer frameBuf = ByteBuffer.allocateDirect(224).order(ByteOrder.nativeOrder());
    private ByteBuffer keysBuf = ByteBuffer.allocateDirect(4096 * Long.BYTES).order(ByteOrder.nativeOrder());
    private ByteBuffer shadowKeysBuf = ByteBuffer.allocateDirect(2048 * Long.BYTES).order(ByteOrder.nativeOrder());
    private ByteBuffer uploadBuf = ByteBuffer.allocateDirect(MAX_UPLOAD_BYTES_PER_FRAME + (256 << 10)).order(ByteOrder.nativeOrder());
    private final ByteBuffer removeBuf = ByteBuffer.allocateDirect(512 * Long.BYTES).order(ByteOrder.nativeOrder());
    private ByteBuffer maskBuf = ByteBuffer.allocateDirect(64 * 64).order(ByteOrder.nativeOrder());

    private final Matrix4f distantProj = new Matrix4f();
    private final Matrix4f distantClip = new Matrix4f();
    private final Matrix4f depthTransform = new Matrix4f();

    private DistantSession session;
    private ClientLevel sessionLevel;
    final DistantProjection.Coverage coverage = new DistantProjection.Coverage();
    private long cachedMaskRevision, openedMaskRevision;
    private DistantProjection.SectionMask cachedMask;
    private int uploadedStyleRevision = -1;
    private int logFrame;

    public void onChunkLoaded(ClientLevel level, LevelChunk chunk) {
        DistantSession active = activeSession(level);
        if (active != null) active.submitOnlineChunk(captureChunk(level, chunk));
    }

    public void markChunkDirty(ClientLevel level, int cx, int cz) {
        DistantSession active = activeSession(level);
        if (active != null) active.dirtyOnlineChunks.put(ChunkPos.pack(cx, cz), System.nanoTime());
    }

    private DistantSession activeSession(ClientLevel level) {
        DistantSession active = session;
        return DistantConfig.enabled() && level != null && active != null && active.dimension == level.dimension() ? active : null;
    }

    private static DistantSession.ChunkSnapshot captureChunk(ClientLevel level, LevelChunk chunk) {
        LevelLightEngine light = level.getChunkSource().getLightEngine();
        int minSection = chunk.getMinSectionY();
        int count = chunk.getSectionsCount();
        List<DistantSession.SectionSnapshot> list = new ArrayList<>(count);
        ChunkPos pos = chunk.getPos();
        for (int i = 0; i < count; ++i) {
            LevelChunkSection section = chunk.getSection(i);
            if (section == null) continue;
            int sy = minSection + i;
            SectionPos spos = SectionPos.of(pos.x(), sy, pos.z());
            DataLayer blk = light.getLayerListener(LightLayer.BLOCK).getDataLayerData(spos);
            DataLayer sky = light.getLayerListener(LightLayer.SKY).getDataLayerData(spos);
            boolean air = section.hasOnlyAir();
            list.add(new DistantSession.SectionSnapshot(sy,
                    air ? null : section.getStates().copy(),
                    air ? null : section.getBiomes().copy(),
                    blk == null || blk.isEmpty() ? null : blk.copy(),
                    sky == null || sky.isEmpty() ? null : sky.copy()));
        }
        return list.isEmpty() ? null : new DistantSession.ChunkSnapshot(pos.x(), pos.z(), list);
    }

    void render(long nativeHandle, ClientLevel level, LevelRenderState state, int targetWidth, int targetHeight,
                Matrix4fc projection, Matrix4fc viewRotation, Vec3 eye,
                LongArrayList hiddenSections, IntBuffer visibility, float reach) {
        DistantConfig.Values cfg = DistantConfig.current();
        if (!cfg.enabled() || level == null) {
            if (session != null) {
                MetalWorld.distantClear(nativeHandle);
                closeSession();
            }
            return;
        }

        Minecraft client = Minecraft.getInstance();
        ensureSession(nativeHandle, level, client, eye);
        DistantSession active = session;

        // Keep appearance synced with live block atlas (handles resource pack reloads seamlessly).
        active.appearance.bindClientResources(client);
        int styleRev = active.styles.revision();
        if (styleRev != uploadedStyleRevision) {
            var gpu = active.styles.packGpuBuffers();
            MetalWorld.distantStyles(nativeHandle, gpu.faces(), gpu.meta(), gpu.biomes(),
                    gpu.atlas(), gpu.atlasWidth(), gpu.atlasHeight());
            uploadedStyleRevision = gpu.revision();
        }

        // Drain debounced online block/light edits (max 6 chunks per frame after 200 ms debounce).
        drainDirtyOnlineChunks(active, level);

        int effW = cfg.halfResolution() ? Math.max(1, (targetWidth + 1) / 2) : Math.max(1, targetWidth);
        int effH = cfg.halfResolution() ? Math.max(1, (targetHeight + 1) / 2) : Math.max(1, targetHeight);
        float focalPx = DistantProjection.focalPixels(projection, effW, effH);

        // Ensure cached disk regions & singleplayer .mca scanner cover camera neighborhood.
        active.importer.scan();
        var view = new DistantSession.Camera(eye.x, eye.y, eye.z, cfg.renderDistance(), cfg.detail(), focalPx);
        active.ensureRegionsAroundCamera(view);
        active.maybeScheduleSave();

        // Drain throttled mesh upload/removal batch to native MTLHeap pool.
        syncNativeMeshes(nativeHandle, active, view);

        if (active.gpuMeshes.isEmpty()) return;

        float rangeBlocks = cfg.rangeBlocks();
        DistantProjection.distantProjection(projection, rangeBlocks, distantProj);
        distantClip.set(distantProj).mul(viewRotation);
        DistantProjection.depthTransform(projection, distantProj, depthTransform);

        float nearEnd = client.options.getEffectiveRenderDistance() * 16f;
        var mask = coverage.update(hiddenSections, visibility, eye, nearEnd, reach, distantClip);
        if (cachedMask != mask) {
            cachedMask = mask;
            if (maskBuf.capacity() < cachedMask.flags().length) {
                maskBuf = ByteBuffer.allocateDirect(cachedMask.flags().length).order(ByteOrder.nativeOrder());
            }
            maskBuf.clear().put(cachedMask.flags()).flip();
            ++cachedMaskRevision;
            if (coverage.opened()) openedMaskRevision = cachedMaskRevision;
        }

        // Build 224-byte DistantFrame uniform block.
        var camera = state.cameraRenderState;
        CardinalLighting cardinal = level.cardinalLighting();
        frameBuf.clear();
        distantClip.get(0, frameBuf);
        depthTransform.get(64, frameBuf);
        var anchor = MetalWorld.anchor;
        Sampling.vector(frameBuf, 128, anchor.localX(eye.x), (float) eye.y, anchor.localZ(eye.z), nearEnd);
        Sampling.vector(frameBuf, 144, cardinal.down(), cardinal.up(), cardinal.north(), cardinal.east());
        camera.fogData.color.get(160, frameBuf);
        frameBuf.putFloat(172, 1f);
        boolean overworld = state.skyRenderState.skybox == DimensionType.Skybox.OVERWORLD;
        float envStart = camera.fogData.environmentalStart;
        float envEnd = camera.fogData.environmentalEnd;
        boolean denseEnv = Float.isFinite(envEnd) && envEnd > envStart && envEnd < Math.min(nearEnd * 0.85f, 160f);
        float farStart = denseEnv ? envStart : (overworld ? Math.max(nearEnd, rangeBlocks * 0.72f) : Math.min(rangeBlocks * 0.65f, envStart));
        float farEnd = denseEnv ? envEnd : Math.max(farStart + 16f, rangeBlocks * 0.98f);
        float midStart = (!denseEnv && overworld) ? nearEnd : 0f;
        float midEnd = (!denseEnv && overworld) ? Math.max(nearEnd + 64f, rangeBlocks) : 0f;
        Sampling.vector(frameBuf, 176, farStart, farEnd, midStart, midEnd);
        frameBuf.putInt(192, cachedMask.minX() - (anchor.x() >> 4))
                .putInt(196, cachedMask.minY())
                .putInt(200, cachedMask.minZ() - (anchor.z() >> 4))
                .putInt(204, cachedMask.depth());
        Sampling.vector(frameBuf, 208, 3f, 0f, 0f, 0f);

        // 1. Far mountain shadows (including offscreen mountains up to 1024 blocks around camera).
        if (VisualOptions.current().advanced().contains(VisualProfile.Feature.MOUNTAIN_SHADOWS)
                && MetalWorld.needsSunMap(nativeHandle, active.mountainRevision.get())) {
            LongSet roots = new LongOpenHashSet(active.rootLod4);
            LongArrayList casters = DistantTracker.selectMountainCasters(
                    eye.x, eye.z, Math.min(1024f, rangeBlocks), roots, active.residency);
            if (!casters.isEmpty()) {
                shadowKeysBuf = packLongs(shadowKeysBuf, casters);
                MetalWorld.drawSunMap(nativeHandle, shadowKeysBuf, casters.size(), active.mountainRevision.get());
            }
        }

        // 2. Half-resolution cached reprojection fast path (skips LOD traversal & sorting when valid!).
        if (cfg.halfResolution() && MetalWorld.reproject(nativeHandle, frameBuf, cachedMaskRevision, openedMaskRevision)) {
            return;
        }

        // 3. Full or refresh distant draw. The image may be for a camera other than the current one.
        distantClip.set(0, frameBuf);
        float padX = 1.03f, padY = 1.03f;
        if (cfg.halfResolution() && targetWidth > 0 && targetHeight > 0) {
            // Room for the camera to turn. The native side keeps an image of this size.
            padX = (effW + 256f) / effW + 0.04f;
            padY = (effH + 128f) / effH + 0.04f;
        }

        LongSet roots = new LongOpenHashSet(active.rootLod4);
        LongArrayList drawn = tracker.select(eye.x, eye.y, eye.z, rangeBlocks, cfg.detail(), focalPx,
                roots, active.residency, DistantProjection.frustum(distantClip, padX, padY), cachedMask);

        // An empty selection goes on as well, or the last image would stay.
        keysBuf = packLongs(keysBuf, drawn);
        MetalWorld.distant(nativeHandle, cfg.halfResolution(),
                cachedMaskRevision, cachedMask.width(), cachedMask.height() * cachedMask.depth(), maskBuf,
                frameBuf, keysBuf, drawn.size());

        ++logFrame;
        if (logFrame == 1 || logFrame % 240 == 0) {
            int opaque = 0, water = 0;
            int[] lodCounts = new int[BrickPos.LOD_COUNT];
            for (int i = 0; i < drawn.size(); ++i) {
                long k = drawn.getLong(i);
                ++lodCounts[BrickPos.lod(k)];
                DistantSession.GpuMeshInfo info = active.gpuMeshes.get(k);
                if (info != null) {
                    opaque += info.opaque();
                    water += info.water();
                }
            }
            System.err.printf("NACRE_DISTANT resident=%d drawn=%d opaque=%d water=%d styles=%d biomes=%d heap=%d imported=%d/%d lods=%d/%d/%d/%d/%d tiles=%d%n",
                    active.gpuMeshes.size(), drawn.size(), opaque, water,
                    active.styles.styleCount(), active.styles.biomeCount(), MetalWorld.distantHeapBytes(nativeHandle),
                    active.importer.importedRegions.get(), active.importer.totalRegions,
                    lodCounts[0], lodCounts[1], lodCounts[2], lodCounts[3], lodCounts[4],
                    active.styles.tileCount());
        }
    }

    private static ByteBuffer packLongs(ByteBuffer buf, LongArrayList list) {
        int bytes = list.size() * Long.BYTES;
        if (buf.capacity() < bytes) {
            buf = ByteBuffer.allocateDirect(Math.max(bytes, buf.capacity() * 2)).order(ByteOrder.nativeOrder());
        }
        buf.clear();
        for (int i = 0; i < list.size(); ++i) buf.putLong(list.getLong(i));
        buf.flip();
        return buf;
    }

    private void ensureSession(long nativeHandle, ClientLevel level, Minecraft client, Vec3 eye) {
        if (session != null && sessionLevel == level) return;
        Path cacheDir = resolveCacheDirectory(level, client);
        if (session != null && session.dimension == level.dimension() && session.storage.directory().equals(cacheDir)) {
            sessionLevel = level;
            return;
        }

        closeSession();
        MetalWorld.distantClear(nativeHandle);
        logFrame = 0;

        Path spRegionDir = resolveSingleplayerRegionDir(level, client);
        DistantSession next = new DistantSession(level, cacheDir, spRegionDir, client, new DistantSession.Camera(
                eye.x, eye.y, eye.z, DistantConfig.renderDistance(), DistantConfig.Detail.BALANCED, 514f));
        session = next;
        sessionLevel = level;

        // Snapshot already-loaded client chunks so initial join populates LOD immediately.
        int cx0 = Math.floorDiv((int) Math.floor(eye.x), 16);
        int cz0 = Math.floorDiv((int) Math.floor(eye.z), 16);
        int r = client.options.getEffectiveRenderDistance();
        var source = level.getChunkSource();
        for (int dz = -r; dz <= r; ++dz) {
            for (int dx = -r; dx <= r; ++dx) {
                int cx = cx0 + dx;
                int cz = cz0 + dz;
                if (next.diskRegions.contains(BrickPos.regionKey(0, (cx >> 1) >> 3, (cz >> 1) >> 3))) continue;
                LevelChunk chunk = source.getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk != null) next.submitOnlineChunk(captureChunk(level, chunk));
            }
        }
        System.err.printf("NACRE_DISTANT_OPEN dim=%s cache=%s singleplayer=%b diskRegions=%d%n",
                level.dimension().identifier(), cacheDir, spRegionDir != null, next.diskRegions.size());
    }

    private void drainDirtyOnlineChunks(DistantSession active, ClientLevel level) {
        if (active.dirtyOnlineChunks.isEmpty()) return;
        long now = System.nanoTime();
        int processed = 0;
        var source = level.getChunkSource();
        for (var entry : active.dirtyOnlineChunks.entrySet()) {
            if (processed >= 6) break;
            if (now - entry.getValue() < 200_000_000L) continue;
            long packed = entry.getKey();
            if (!active.dirtyOnlineChunks.remove(packed, entry.getValue())) continue;
            int cx = ChunkPos.getX(packed);
            int cz = ChunkPos.getZ(packed);
            LevelChunk chunk = source.getChunk(cx, cz, ChunkStatus.FULL, false);
            if (chunk == null) continue;
            DistantSession.ChunkSnapshot snap = captureChunk(level, chunk);
            if (snap == null) continue;
            active.submitOnlineChunk(snap);
            ++processed;
        }
    }

    private void syncNativeMeshes(long nativeHandle, DistantSession active, DistantSession.Camera view) {
        // Evict distant GPU meshes if over budget to keep memory bounded during endless flight.
        if (active.gpuMeshes.size() > MAX_GPU_RESIDENT) {
            int evicted = 0;
            for (Long keyObj : active.gpuMeshes.keySet()) {
                if (evicted >= 256) break;
                long key = keyObj;
                int lod = BrickPos.lod(key);
                double cullDist = Math.min((view.rangeChunks() + 48) * 16.0, view.keepRadius(lod) + BrickPos.brickBlocks(lod) * 2.0);
                if (view.distance(key) > cullDist && active.gpuMeshes.remove(key) != null) {
                    active.pendingRemovals.add(key);
                    ++evicted;
                }
            }
        }

        int uploadCount = 0;
        int uploadBytes = 0;
        boolean mountainChanged = false;
        uploadBuf.clear();
        for (int lod = BrickPos.MAX_LOD; lod >= 0
                && uploadCount < MAX_UPLOADS_PER_FRAME
                && uploadBytes < MAX_UPLOAD_BYTES_PER_FRAME; --lod) {
            var map = active.pendingUploads[lod];
            if (map.isEmpty()) continue;
            var it = map.entrySet().iterator();
            while (it.hasNext()
                    && uploadCount < MAX_UPLOADS_PER_FRAME
                    && uploadBytes < MAX_UPLOAD_BYTES_PER_FRAME) {
                var entry = it.next();
                DistantMesher.MeshResult res = entry.getValue();
                if (!map.remove(entry.getKey(), res)) continue;
                if (res == null || res.isEmpty() || res.bytes() == null) continue;
                int needed = 24 + res.bytes().length;
                if (uploadBuf.remaining() < needed) {
                    int nextCap = Math.max(uploadBuf.capacity() * 2, uploadBuf.position() + needed);
                    ByteBuffer grown = ByteBuffer.allocateDirect(nextCap).order(ByteOrder.nativeOrder());
                    uploadBuf.flip();
                    grown.put(uploadBuf);
                    uploadBuf = grown;
                }
                uploadBuf.putLong(res.key())
                        .putInt(res.opaqueCount())
                        .putInt(res.translucentCount())
                        .putInt(res.bytes().length)
                        .putInt(0)
                        .put(res.bytes());
                active.gpuMeshes.put(res.key(), new DistantSession.GpuMeshInfo(res.opaqueCount(), res.translucentCount()));
                if (lod >= 1) mountainChanged = true;
                uploadBytes += needed;
                ++uploadCount;
            }
        }

        removeBuf.clear();
        while (removeBuf.hasRemaining()) {
            Long key = active.pendingRemovals.poll();
            if (key == null) break;
            removeBuf.putLong(key);
            if (BrickPos.lod(key) >= 1) mountainChanged = true;
        }
        int removeCount = removeBuf.position() / Long.BYTES;

        if (uploadCount > 0 || removeCount > 0) {
            uploadBuf.flip();
            removeBuf.flip();
            MetalWorld.distantSync(nativeHandle,
                    uploadCount > 0 ? uploadBuf : null, uploadBytes, uploadCount,
                    removeCount > 0 ? removeBuf : null, removeCount);
            if (mountainChanged) active.mountainRevision.incrementAndGet();
        }
    }

    private static Path resolveCacheDirectory(ClientLevel level, Minecraft client) {
        String dimName = sanitize(level.dimension().identifier().getNamespace() + "_" + level.dimension().identifier().getPath());
        IntegratedServer sp = client.getSingleplayerServer();
        if (sp != null) {
            return sp.storageSource.getLevelPath(net.minecraft.world.level.storage.LevelResource.ROOT)
                    .resolve("nacre-lod").resolve(dimName);
        }
        ServerData server = client.getCurrentServer();
        String host = server != null && server.ip != null && !server.ip.isBlank() ? sanitize(server.ip) : "local";
        return client.gameDirectory.toPath().resolve("nacre-lod").resolve("servers").resolve(host).resolve(dimName);
    }

    private static Path resolveSingleplayerRegionDir(ClientLevel level, Minecraft client) {
        IntegratedServer sp = client.getSingleplayerServer();
        if (sp == null) return null;
        Path dimPath = sp.storageSource.getDimensionPath(level.dimension());
        Path region = dimPath.resolve("region");
        return Files.isDirectory(region) ? region : null;
    }

    private static String sanitize(String raw) {
        return raw.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    void closeSession() {
        DistantSession active = session;
        session = null;
        sessionLevel = null;
        if (active != null) active.close();
        tracker.reset();
        uploadedStyleRevision = -1;
        cachedMask = null;
    }
}
