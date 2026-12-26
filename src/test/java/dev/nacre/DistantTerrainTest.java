package dev.nacre;

import dev.nacre.distant.DistantConfig;
import dev.nacre.distant.DistantProjection;
import dev.nacre.distant.DistantStorage;
import dev.nacre.distant.DistantStyleTable;
import dev.nacre.distant.DistantStyleTable.FaceSpec;
import dev.nacre.distant.DistantStyleTable.StyleSpec;
import dev.nacre.distant.DistantTile;
import dev.nacre.distant.DistantTileMesher;
import dev.nacre.distant.DistantTracker;
import dev.nacre.distant.TilePos;
import com.mojang.serialization.Lifecycle;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.DeflaterOutputStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class DistantTerrainTest {
    /** Every direction is in view. */
    private static final Matrix4f EVERYWHERE = new Matrix4f().zero();

    private static StyleSpec solidStyle(int meanRGBA, int flags, byte cls, int emission) {
        FaceSpec face = new FaceSpec(1, flags);
        return new StyleSpec(new FaceSpec[]{face, face, face, face, face, face},
                0xFFFFFF, 0, cls, (byte) emission, cls == DistantStyleTable.CLASS_OPAQUE);
    }

    @Test void tilePosRoundTripAndHierarchy() {
        int[] coords = {-500000, -17, -1, 0, 1, 17, 500000};
        for (int lod = 0; lod <= TilePos.MAX_LOD; ++lod) {
            for (int x : coords) {
                long key = TilePos.pack(lod, x, -x);
                assertEquals(lod, TilePos.lod(key));
                assertEquals(x, TilePos.x(key));
                assertEquals(-x, TilePos.z(key));
            }
        }
        long parent = TilePos.pack(2, -3, 4);
        long expectedChildRegion = TilePos.regionOf(TilePos.child(parent, 0));
        for (int q = 0; q < 4; ++q) {
            long child = TilePos.child(parent, q);
            assertEquals(parent, TilePos.parent(child));
            assertEquals(expectedChildRegion, TilePos.regionOf(child));
        }
        for (int wy : new int[]{-1024, -64, 0, 63, 319, 3071}) {
            assertEquals(wy, TilePos.decodeWorldY(TilePos.encodeWorldY(wy)));
        }
    }

    @Test void configClampingAndAtomicPersistence(@TempDir Path dir) throws Exception {
        assertFalse(DistantConfig.Values.DEFAULT.enabled());
        assertFalse(DistantConfig.read(dir.resolve("missing.json")).enabled());
        assertTrue(DistantConfig.Values.DEFAULT.seedGen());
        assertEquals(DistantConfig.Curvature.OFF, DistantConfig.Values.DEFAULT.curvature());
        assertEquals(DistantConfig.MIN_DISTANCE, DistantConfig.Values.clampDistance(4));
        assertEquals(DistantConfig.MAX_DISTANCE, DistantConfig.Values.clampDistance(9999));
        assertEquals(128, DistantConfig.Values.clampDistance(127));
        assertEquals(144, DistantConfig.Values.clampDistance(137));

        Path file = dir.resolve("nacre").resolve("distant.json");
        var saved = new DistantConfig.Values(true, 1024, DistantConfig.Detail.QUALITY, false, false, true, DistantConfig.Curvature.EARTH);
        DistantConfig.write(file, saved);
        assertEquals(saved, DistantConfig.read(file));
        assertThrows(IllegalArgumentException.class, () -> DistantConfig.decode("{broken"));

        // Title-screen early init loads existing config, persists edits immediately, and is idempotent on re-init.
        DistantConfig.init(dir);
        assertEquals(saved, DistantConfig.current());
        DistantConfig.setRenderDistance(512);
        DistantConfig.setHalfResolution(true);
        DistantConfig.setSeedGen(false);
        DistantConfig.setCurvature(DistantConfig.Curvature.PLANET);
        DistantConfig.init(dir); // Second init (e.g. when DistantWorld class loads) must not clobber edits.
        var expected = new DistantConfig.Values(true, 512, DistantConfig.Detail.QUALITY, true, false, false, DistantConfig.Curvature.PLANET);
        assertEquals(expected, DistantConfig.current());
        assertEquals(expected, DistantConfig.read(file));
    }

    @Test void styleTableGpuLayoutMatchesShaderStructs() {
        var table = new DistantStyleTable();
        int baseTile = table.registerSolidTile(0xFF112233);
        int[] halfAlpha = new int[256];
        for (int i = 0; i < 128; ++i) halfAlpha[i] = 0xFF808080;
        int overlayTile = table.registerTile(halfAlpha, false);
        FaceSpec[] faces = new FaceSpec[6];
        for (int f = 0; f < 6; ++f) {
            int flags = DistantStyleTable.packFaceFlags(
                    DistantStyleTable.TINT_GRASS, false, false, false, false, false, false, f >= 2, 0, 2);
            faces[f] = new FaceSpec(baseTile, flags);
        }
        int id = table.registerStyle("minecraft:grass_block",
                new StyleSpec(faces, 0x336699, overlayTile,
                        DistantStyleTable.CLASS_OPAQUE, (byte) 0, true));
        assertEquals(1, id);
        assertEquals(id, table.registerStyle("minecraft:grass_block", null));
        int biome = table.registerBiome("minecraft:forest", 0x79C05A, 0x59AE30, 0x8B6B3E, 0x3F76E4);
        assertEquals(1, biome);

        var gpu = table.packGpuBuffers();
        assertEquals(2 * 6 * DistantStyleTable.FACE_BYTES, gpu.faces().remaining());
        assertEquals(2 * DistantStyleTable.META_BYTES, gpu.meta().remaining());
        assertEquals(2 * DistantStyleTable.BIOME_BYTES, gpu.biomes().remaining());
        assertEquals(DistantStyleTable.ATLAS_WIDTH, gpu.atlasWidth());
        assertEquals(DistantStyleTable.TILE_SIZE, gpu.atlasHeight());
        assertEquals(4, gpu.tileCount());
        int expectedAtlasBytes = 0;
        for (int m = 0; m < DistantStyleTable.MIP_LEVELS; ++m) {
            expectedAtlasBytes += (gpu.atlasWidth() >> m) * (gpu.atlasHeight() >> m) * Integer.BYTES;
        }
        assertEquals(expectedAtlasBytes, gpu.atlas().remaining());

        int face2Off = (id * 6 + 2) * DistantStyleTable.FACE_BYTES;
        assertEquals(baseTile, gpu.faces().getInt(face2Off));
        assertNotEquals(0, gpu.faces().getInt(face2Off + 4) & DistantStyleTable.FLAG_HAS_OVERLAY);

        int metaOff = id * DistantStyleTable.META_BYTES;
        assertEquals(0x336699, gpu.meta().getInt(metaOff));
        assertEquals(overlayTile, gpu.meta().getInt(metaOff + 4));

        // Verify solidify + mip chain preserves non-darkened overlay RGB while averaging alpha cleanly.
        int[][] ovMips = DistantStyleTable.buildTileMips(halfAlpha, false);
        assertEquals(0x00808080, ovMips[0][255]); // Solidified transparent pixel carries neighbor RGB, alpha=0.
        int mip4 = ovMips[4][0];
        assertEquals(0x80, mip4 & 0xFF);
        assertEquals(0x80, (mip4 >>> 8) & 0xFF);
        assertEquals(0x80, (mip4 >>> 16) & 0xFF);
        assertTrue(((mip4 >>> 24) & 0xFF) >= 126 && ((mip4 >>> 24) & 0xFF) <= 130);

        // Verify darkened leaf mip chain darkens gaps instead of solidifying them.
        int[][] leafMips = DistantStyleTable.buildTileMips(halfAlpha, true);
        assertEquals(0, leafMips[0][255]);
        assertTrue((leafMips[4][0] & 0xFF) < 0x80);
    }

    @Test void transparentTileEdgesUseNearestColorWithoutWrappingRows() {
        int[] rgba = new int[16 * 16];
        rgba[15] = 0xFFFF0000;
        rgba[19] = 0x8000FF00;
        DistantStyleTable.solidify16(rgba);
        assertEquals(0x0000FF00, rgba[16]); // The last texel of row zero is not a neighbor.
        assertEquals(0x00FF0000, rgba[31]);
        assertEquals(0x8000FF00, rgba[19]);
    }

    @Test void tileDownsamplePreservesExact1BlockHeightAndMergesQuadrants() {
        var styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF808080, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int grass = styles.registerStyle("minecraft:grass_block", solidStyle(0xFF55AA44, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int waterFlags = DistantStyleTable.packFaceFlags(DistantStyleTable.TINT_WATER, false, true, true, false, true, false, false, 0, 0);
        int water = styles.registerStyle("minecraft:water", solidStyle(0x803F76E4, waterFlags, DistantStyleTable.CLASS_WATER, 0));

        DistantTile child = new DistantTile();
        for (int z = 0; z < 32; ++z) {
            for (int x = 0; x < 32; ++x) {
                int c = TilePos.columnIndex(x, z);
                child.setBiome(c, (x < 16) ? 1 : 2);
                child.addSpan(c, -64, 65, grass, stone, 0, 15);
            }
        }
        int peakCol = TilePos.columnIndex(2, 0);
        child.clearColumn(peakCol);
        child.setBiome(peakCol, 3);
        child.addSpan(peakCol, -64, 143, grass, stone, 0, 15);

        for (int dz = 4; dz < 6; ++dz) {
            for (int dx = 4; dx < 6; ++dx) {
                int wc = TilePos.columnIndex(dx, dz);
                child.clearColumn(wc);
                child.setBiome(wc, 1);
                child.addSpan(wc, -64, 50, stone, stone, 0, 15);
                child.setFluid(wc, 62, water, 0, 15, 3);
            }
        }
        child.markOnlineQuadrant(0, 0);
        for (int qz = 0; qz < 2; ++qz)
            for (int qx = 0; qx < 2; ++qx) child.markPopulatedQuadrant(qx, qz);
        assertTrue(child.isComplete());

        DistantTile parent = new DistantTile();
        assertTrue(parent.downsampleFromChild(0, 0, child, styles));
        assertFalse(parent.isComplete());
        assertEquals(1, parent.populatedQuadrantMask() & 0xF);
        assertEquals(65, parent.spanMaxY(TilePos.columnIndex(0, 0), 0));
        assertEquals(143, parent.spanMaxY(TilePos.columnIndex(1, 0), 0));
        assertEquals(62, parent.fluidY(TilePos.columnIndex(2, 2)));
        assertEquals(water, parent.fluidStyle(TilePos.columnIndex(2, 2)));
        assertFalse(parent.hasOnlineQuadrant(0, 0));
        assertFalse(parent.downsampleFromChild(0, 0, child, styles));
        DistantTile seen = child.copy();
        for (int q = 0; q < 4; ++q) seen.markOnlineQuadrant(q & 1, q >> 1);
        parent.downsampleFromChild(0, 0, seen, styles);
        assertTrue(parent.hasOnlineQuadrant(0, 0));

        byte[] encoded = child.encodeCompressed();
        DistantTile decoded = DistantTile.decodeCompressed(encoded);
        assertEquals(143, decoded.spanMaxY(peakCol, 0));
        assertEquals(3, decoded.biome(peakCol));
        assertEquals(62, decoded.fluidY(TilePos.columnIndex(4, 4)));
        assertEquals(water, decoded.fluidStyle(TilePos.columnIndex(4, 4)));
        assertEquals(0, decoded.onlineQuadrantMask());
        assertTrue(decoded.isComplete());

        DistantTile online = new DistantTile();
        online.addSpan(TilePos.columnIndex(0, 0), -64, 99, grass, stone, 0, 15);
        online.markOnlineQuadrant(0, 0);
        assertTrue(online.merge(child, false));
        assertEquals(99, online.spanMaxY(TilePos.columnIndex(0, 0), 0));
        assertEquals(65, online.spanMaxY(TilePos.columnIndex(16, 0), 0));
        assertFalse(online.merge(child, true));
    }

    @Test void partlyExploredChildrenAndOlderCachesNeverReplaceWhatIsKnown() {
        var styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF808080, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        DistantTile full = new DistantTile();
        for (int col = 0; col < TilePos.AREA; ++col) full.addSpan(col, -64, 70, stone, stone, 0, 15);
        for (int q = 0; q < 4; ++q) full.markPopulatedQuadrant(q & 1, q >> 1);

        DistantTile parent = new DistantTile();
        assertTrue(parent.downsampleFromChild(0, 0, full, styles));
        DistantTile chunk = new DistantTile();
        for (int z = 0; z < 16; ++z)
            for (int x = 0; x < 16; ++x) chunk.addSpan(TilePos.columnIndex(x, z), -64, 90, stone, stone, 0, 15);
        assertTrue(chunk.markPopulatedQuadrant(0, 0));
        assertFalse(chunk.markPopulatedQuadrant(0, 0));
        assertTrue(parent.downsampleFromChild(0, 0, chunk, styles));
        assertEquals(90, parent.spanMaxY(TilePos.columnIndex(7, 7), 0));
        assertEquals(70, parent.spanMaxY(TilePos.columnIndex(8, 7), 0), "An unexplored chunk erased known terrain");
        assertEquals(70, parent.spanMaxY(TilePos.columnIndex(15, 15), 0));

        DistantTile cached = chunk.copy();
        assertTrue(cached.merge(full, false));
        assertTrue(cached.isComplete());
        assertEquals(90, cached.spanMaxY(0, 0), "An older cache replaced a newer chunk");
        assertTrue(cached.merge(full, true));
        assertEquals(70, cached.spanMaxY(0, 0), "A newer import has to replace whole chunks");

        DistantTile lit = full.copy();
        DistantTile torch = new DistantTile();
        torch.addSpan(0, -64, 70, stone, stone, 14, 15);
        assertTrue(lit.replaceColumn(5, torch, 0), "Light alone is a change as well");
        assertFalse(lit.replaceColumn(5, torch, 0));
        assertEquals(14, lit.spanBlockLight(5, 0));
    }

    @Test void tileMesher2dGreedyMergesAndWritesBiomeGridAndHeightAo() {
        var styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF808080, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int grass = styles.registerStyle("minecraft:grass_block", solidStyle(0xFF55AA44, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int waterFlags = DistantStyleTable.packFaceFlags(DistantStyleTable.TINT_WATER, false, true, true, false, true, false, false, 0, 0);
        int water = styles.registerStyle("minecraft:water", solidStyle(0x803F76E4, waterFlags, DistantStyleTable.CLASS_WATER, 0));

        DistantTile flat = new DistantTile();
        for (int z = 0; z < 32; ++z) {
            for (int x = 0; x < 32; ++x) {
                int c = TilePos.columnIndex(x, z);
                flat.setBiome(c, 7);
                flat.addSpan(c, -64, 64, grass, stone, 0, 15);
            }
        }
        long key = TilePos.pack(3, 1, -2);
        var scratch = new DistantTileMesher.Scratch();
        var res = DistantTileMesher.mesh(key, flat, null, styles, scratch);
        assertFalse(res.isEmpty());
        assertEquals(DistantTileMesher.PREFIX_BYTES + (res.opaqueCount() + res.translucentCount()) * DistantTileMesher.QUAD_BYTES,
                res.bytes().length);

        ByteBuffer bb = ByteBuffer.wrap(res.bytes()).order(ByteOrder.nativeOrder());
        assertEquals(1 * TilePos.tileBlocks(3), bb.getInt(0));
        assertEquals(-2 * TilePos.tileBlocks(3), bb.getInt(4));
        assertEquals((float) TilePos.stride(3), bb.getFloat(8));
        int upStart = bb.getInt(20 + DistantTileMesher.FACE_UP * 4);
        int upEnd = bb.getInt(20 + (DistantTileMesher.FACE_UP + 1) * 4);
        assertEquals(1, upEnd - upStart, "Flat 32x32 tile must greedy-merge into 1 UP quad");
        assertEquals(7, bb.get(64) & 0xFF);
        assertEquals(7, bb.get(64 + 34 * 34 - 1) & 0xFF);

        DistantTile stepped = new DistantTile();
        for (int z = 0; z < 32; ++z) {
            for (int x = 0; x < 32; ++x) {
                int c = TilePos.columnIndex(x, z);
                stepped.setBiome(c, 1);
                int h = (x >= 16) ? 80 : 64;
                stepped.addSpan(c, -64, h, grass, stone, 0, 15);
                if (x < 4) stepped.setFluid(c, 68, water, 0, 15, 3);
            }
        }
        var stepRes = DistantTileMesher.mesh(TilePos.pack(0, 0, 0), stepped, null, styles, scratch);
        assertTrue(stepRes.translucentCount() >= 1);
        ByteBuffer sbb = ByteBuffer.wrap(stepRes.bytes()).order(ByteOrder.nativeOrder());
        int sUpStart = sbb.getInt(20 + DistantTileMesher.FACE_UP * 4);
        int sUpEnd = sbb.getInt(20 + (DistantTileMesher.FACE_UP + 1) * 4);
        int maxAo = 0;
        for (int i = sUpStart; i < sUpEnd; ++i) {
            int hi = sbb.getInt(DistantTileMesher.PREFIX_BYTES + i * 8 + 4);
            int ao = (hi >>> 27) & 0xF;
            if (ao > maxAo) maxAo = ao;
        }
        assertTrue(maxAo > 0, "Expected non-zero 8-neighbor height AO at cliff foot");
    }

    @Test void storageLz4RoundTripAndPalettePersistence(@TempDir Path dir) {
        var storage = new DistantStorage(dir);
        var styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF808080, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        styles.registerBiome("minecraft:desert", 0xBFB755, 0xAEA42A, 0x9E814D, 0x3F76E4);
        storage.savePalette(styles);
        var pal = storage.loadPalette();
        assertNotNull(pal);
        assertEquals(List.of("minecraft:air", "minecraft:stone"), pal.styles());
        assertEquals(2, pal.biomes().size());
        assertEquals("minecraft:desert", pal.biomes().get(1).id());

        var manifest = new Long2LongOpenHashMap();
        manifest.put(42L, 123456789L);
        storage.saveImportedManifest(manifest);
        assertEquals(123456789L, storage.loadImportedManifest().get(42L));

        DistantTile t1 = new DistantTile();
        for (int i = 0; i < TilePos.AREA; ++i) {
            t1.setBiome(i, i & 7);
            t1.addSpan(i, -64, 60 + (i % 17), stone, stone, 4, 15);
        }
        DistantTile t2 = new DistantTile();
        t2.addSpan(0, 0, 72, stone, stone, 0, 15);
        long k1 = TilePos.pack(0, 1, 2);
        long k2 = TilePos.pack(0, 2, 2);
        var map = new Long2ObjectOpenHashMap<DistantTile>();
        map.put(k1, t1);
        map.put(k2, t2);
        storage.saveRegion(0, 0, 0, map);

        var reloaded = storage.loadRegion(0, 0, 0);
        assertEquals(2, reloaded.size());
        assertEquals(72, reloaded.get(k2).spanMaxY(0, 0));
        assertEquals(60 + (15 % 17), reloaded.get(k1).spanMaxY(15, 0));

        // A partial update must retain the older payload and keep the new payload aligned.
        long k3 = TilePos.pack(0, 3, 2);
        DistantTile t3 = t1.copy();
        t3.addSpan(1, 80, 95, stone, stone, 0, 15);
        map.clear();
        map.put(k3, t3);
        map.put(k2, null);
        storage.saveRegion(0, 0, 0, map);
        var merged = storage.loadRegion(0, 0, 0);
        assertFalse(merged.containsKey(k2));
        assertEquals(60 + (15 % 17), merged.get(k1).spanMaxY(15, 0));
        assertEquals(95, merged.get(k3).spanMaxY(1, merged.get(k3).spanCount(1) - 1));

        // Removing the last geometry in a region must not bring back its old mesh after reopening the world.
        map.clear();
        map.put(k1, new DistantTile());
        map.put(k3, null);
        storage.saveRegion(0, 0, 0, map);
        assertTrue(storage.loadRegion(0, 0, 0).isEmpty());

        var exploredVoid = new DistantTile();
        exploredVoid.markPopulatedQuadrant(0, 1);
        map.put(k1, exploredVoid);
        storage.saveRegion(0, 0, 0, map);
        assertTrue(storage.loadRegion(0, 0, 0).get(k1).hasPopulatedQuadrant(0, 1));
    }

    @Test void trackerGuaranteesNoOverlapAndReadinessGating() {
        var existing = new LongOpenHashSet();
        var ready = new LongOpenHashSet();
        long root = TilePos.pack(4, 0, 0);
        existing.add(root);
        ready.add(root);
        // Populate complete 2D quadtree subtree down to LOD 0 for quadrant 0 chain.
        long cur = root;
        for (int lod = 4; lod >= 1; --lod) {
            for (int q = 0; q < 4; ++q) {
                long child = TilePos.child(cur, q);
                existing.add(child);
                ready.add(child);
            }
            cur = TilePos.child(cur, 0);
        }
        long leafLod0 = cur;

        DistantTracker.Residency res = new DistantTracker.Residency() {
            @Override public boolean exists(long key) { return existing.contains(key); }
            @Override public boolean hasReadyMesh(long key) { return ready.contains(key); }
            @Override public boolean isEmpty(long key) { return false; }
        };

        var roots = new LongOpenHashSet();
        roots.add(root);
        var tracker = new DistantTracker();
        LongArrayList drawn = tracker.select(8.0, 8.0, 8.0, 2048f, DistantConfig.Detail.BALANCED, 514f, roots, res);
        assertTrue(drawn.contains(leafLod0));
        assertEquals(drawn.size(), tracker.selectedMeta().size());

        // Verify NO selected node is an ancestor of any other selected node.
        var selectedSet = new LongOpenHashSet(drawn);
        for (int i = 0; i < drawn.size(); ++i) {
            long k = drawn.getLong(i);
            if ((tracker.selectedMeta().getInt(i) & 0xF) != 0) continue;
            long p = k;
            while (TilePos.lod(p) < TilePos.MAX_LOD) {
                p = TilePos.parent(p);
                assertFalse(selectedSet.contains(p), "Overlap between descendant and ancestor");
            }
        }

        // If one LOD 0 sibling isn't ready, parent LOD 1 must remain drawn instead of leaving a hole.
        long sibling = TilePos.child(TilePos.parent(leafLod0), 1);
        ready.remove(sibling);
        LongArrayList gated = tracker.select(8.0, 8.0, 8.0, 2048f, DistantConfig.Detail.BALANCED, 514f, roots, res);
        assertTrue(gated.contains(TilePos.parent(leafLod0)));
        assertFalse(gated.contains(leafLod0));

        // Bayer 4x4 crossfade: when a parent on the screen splits with nowNanos > 0, both parent (fade-out)
        // and children (fade-in) emit complementary dither metadata until FADE_NANOS elapses.
        var fadeTracker = new DistantTracker();
        long t0 = 1_000_000_000L;
        fadeTracker.select(8.0, 8.0, 8.0, 2048f, DistantConfig.Detail.BALANCED, 514f,
                -64, 320, roots, res, null, null, t0);
        for (int meta : fadeTracker.selectedMeta()) assertEquals(0, meta, "There is nothing to fade from at first");
        ready.add(sibling);
        LongArrayList midFade = fadeTracker.select(8.0, 8.0, 8.0, 2048f, DistantConfig.Detail.BALANCED, 514f,
                -64, 320, roots, res, null, null, t0 + 1L);
        boolean sawFadeOut = false;
        boolean sawFadeIn = false;
        for (int i = 0; i < midFade.size(); ++i) {
            int meta = fadeTracker.selectedMeta().getInt(i);
            if ((meta & 0xF) != 0) {
                if ((meta & DistantTracker.FADE_IN_BIT) != 0) sawFadeIn = true;
                else sawFadeOut = true;
            }
        }
        assertTrue(sawFadeOut && sawFadeIn, "Expected active Bayer crossfade parent+child pair during FADE_NANOS");
        LongArrayList afterFade = fadeTracker.select(8.0, 8.0, 8.0, 2048f, DistantConfig.Detail.BALANCED, 514f,
                -64, 320, roots, res, null, null, t0 + DistantTracker.FADE_NANOS + 1_000_000L);
        for (int i = 0; i < afterFade.size(); ++i) {
            assertEquals(0, fadeTracker.selectedMeta().getInt(i) & 0xF, "Crossfade must finish after FADE_NANOS");
        }
    }

    @Test void emptyCoarseSamplesDoNotHideFinerIslands() {
        // An island between the samples of a coarse grid only appears at a finer level.
        long root = TilePos.pack(TilePos.MAX_LOD, 0, 0);
        long island = TilePos.pack(1, 16, 16);
        double eye = TilePos.x(island) * TilePos.tileBlocks(1) + 16;
        var resolved = new LongOpenHashSet();
        resolved.add(root);
        var res = new DistantTracker.Residency() {
            @Override public boolean exists(long key) { return resolved.contains(key); }
            @Override public boolean hasReadyMesh(long key) { return key == island && exists(key); }
            @Override public boolean isEmpty(long key) { return key != island && exists(key); }
        };
        var tracker = new DistantTracker();
        var demand = new LongArrayList();
        for (int i = 0; i < TilePos.LOD_COUNT * 2; ++i) {
            tracker.collectDemand(eye, 80, eye, 512f, DistantConfig.Detail.BALANCED, 514f,
                    0, 256, res, null, demand);
            if (demand.isEmpty()) break;
            for (long key : demand) assertTrue(resolved.add(key), "Resolved tiles must not be generated again");
            if (resolved.contains(island)) break;
        }
        assertTrue(resolved.contains(island), "A blank parent must still request nearby children");
        var roots = LongOpenHashSet.of(root);
        var selected = tracker.select(eye, 80, eye, 512f, DistantConfig.Detail.BALANCED, 514f, roots, res);
        assertEquals(LongArrayList.of(island), selected);
        assertEquals(LongArrayList.of(island), DistantTracker.selectMountainCasters(eye, eye, 512f, roots, res));
    }

    @Test void levelsOfDetailOutliveLookingAwayAndFadeBothWays() {
        DistantTracker.Residency res = new DistantTracker.Residency() {
            @Override public boolean exists(long key) { return true; }
            @Override public boolean hasReadyMesh(long key) { return true; }
            @Override public boolean isEmpty(long key) { return false; }
        };
        var roots = new LongOpenHashSet();
        long root = TilePos.pack(TilePos.MAX_LOD, 0, 0);
        roots.add(root);
        var projection = new Matrix4f().perspective((float) Math.toRadians(70), 16f / 9f, 0.05f, 4096f, true);
        var ahead = DistantProjection.distantProjection(projection, 2048f, new Matrix4f());
        var toward = new DistantProjection.View(DistantProjection.frustum(new Matrix4f(ahead).rotateY((float) Math.PI), 1f, 1f), 0f, 0f);
        var away = new DistantProjection.View(DistantProjection.frustum(ahead, 1f, 1f), 0f, 0f);
        var tracker = new DistantTracker();
        long second = 1_000_000_000L, now = second;

        LongArrayList before = select(tracker, 16, toward, roots, res, now);
        assertTrue(before.size() > 8);
        for (int turn = 0; turn < 3; ++turn) {
            assertTrue(select(tracker, 16, away, roots, res, now += second).size() < before.size());
            LongArrayList back = select(tracker, 16, toward, roots, res, now += second);
            assertEquals(before, back, "Looking away changed the level of detail");
            for (int meta : tracker.selectedMeta()) assertEquals(0, meta, "Terrain that comes back into view must not fade in");
        }

        // Backing off merges tiles, coming closer again splits them. Both go on from where the other one stopped.
        int coarse = 0;
        double eye = 16;
        while (coarse == 0) {
            LongArrayList drawn = select(tracker, eye -= 16, toward, roots, res, now += second);
            for (int i = 0; i < drawn.size(); ++i) {
                int meta = tracker.selectedMeta().getInt(i);
                if (meta != 0 && (meta & DistantTracker.FADE_IN_BIT) == 0) coarse = meta;
            }
        }
        assertEquals(15, coarse, "The coarse tile begins with the fewest pixels");
        assertFade(tracker, 15);
        select(tracker, eye, toward, roots, res, now += DistantTracker.FADE_NANOS / 2);
        assertFade(tracker, 8);
        select(tracker, eye, toward, roots, res, now + DistantTracker.FADE_NANOS);
        for (int meta : tracker.selectedMeta()) assertEquals(0, meta, "Merging has to end as well");
    }

    private static LongArrayList select(DistantTracker tracker, double eyeZ, DistantProjection.View view, LongOpenHashSet roots,
                                        DistantTracker.Residency residency, long now) {
        return new LongArrayList(tracker.select(16, 80, eyeZ, 2048f, DistantConfig.Detail.BALANCED, 514f,
                -64, 320, roots, residency, view, null, now));
    }

    private static void assertFade(DistantTracker tracker, int step) {
        for (int meta : tracker.selectedMeta())
            assertTrue(meta == 0 || (meta & 15) == step, "Both levels of detail need the same step: " + meta);
    }

    @Test void tilesThatSinkWithDistanceStayInView() {
        long tile = TilePos.pack(4, 4, 0);
        var projection = new Matrix4f().perspective((float) Math.toRadians(40), 1f, 0.05f, 8192f, true);
        var clip = DistantProjection.distantProjection(projection, 8192f, new Matrix4f())
                .rotateX((float) Math.toRadians(35)).rotateY((float) Math.toRadians(90));
        var frustum = DistantProjection.frustum(clip, 1f, 1f);
        assertFalse(new DistantProjection.View(frustum, 0f, 0f).sees(tile, 0, 320, 256, -64, 320));
        assertTrue(new DistantProjection.View(frustum, 1f / 8192f, 192f).sees(tile, 0, 320, 256, -64, 320));
    }

    @Test void distantCoverageFollowsDrawnSectionsEvenWhenMaskBoundsStayFixed() {
        var coverage = new DistantProjection.Coverage();
        var hidden = new LongArrayList();
        var visibility = IntBuffer.allocate(64 * 64);
        for (int column = -2; column <= 0; ++column) {
            coverage.setResident(SectionPos.asLong(column, -1, 1), true);
            visibility.put(64 + (column & 63), 1 << 31);
        }
        var low = new Vec3(0, 64, 0);
        var complete = coverage.update(hidden, visibility, low, 192f, 0f, EVERYWHERE);
        assertEquals(3, complete.width());
        assertTrue((complete.flags()[1] & 1) != 0);
        visibility.put(127, 1 << 3);
        var gap = coverage.update(hidden, visibility, low, 192f, 0f, EVERYWHERE);
        assertEquals(complete.width(), gap.width());
        assertEquals(0, gap.flags()[1]);
        assertSame(gap, coverage.update(hidden, visibility, low, 192f, 0f, EVERYWHERE));
        coverage.setResident(SectionPos.asLong(-1, 3, 1), true);
        var upper = coverage.update(hidden, visibility, low, 192f, 0f, EVERYWHERE);
        assertEquals(0, upper.flags()[1]);
        assertEquals(31, upper.flags()[4 * upper.width() + 1]);
        visibility.put(127, 0);
        assertEquals(0, coverage.update(hidden, visibility, low, 192f, 0f, EVERYWHERE).flags()[1]);
        var high = coverage.update(hidden, visibility, new Vec3(0, 256, 0), 192f, 0f, EVERYWHERE);
        assertEquals(5, high.height());
        assertEquals(complete.flags()[1], high.flags()[1]);
    }

    @Test void hiddenAndEmptySectionsCountAsCoveredOnlyWhereNearTerrainIsComplete() {
        var coverage = new DistantProjection.Coverage();
        var visibility = IntBuffer.allocate(64 * 64);
        var hidden = new LongArrayList();
        for (int x = 0; x <= 11; ++x)
            for (int z = -1; z <= 2; ++z) coverage.setResident(SectionPos.asLong(x, 3, z), true);
        var eye = new Vec3(8, 72, 8);

        // Hidden sections are covered up to 48 blocks short of the search distance.
        var inside = coverage.update(hidden, visibility, eye, 192f, 192f, EVERYWHERE);
        assertEquals(10, inside.width());
        assertTrue(inside.isFullyInterior(4, 3, 0, 1));
        assertFalse(coverage.update(hidden, visibility, eye, 192f, 96f, EVERYWHERE).isFullyInterior(4, 3, 0, 1));
        visibility.put(DistantProjection.visibilityIndex(11, 0), 1 << 3);
        assertEquals(12, coverage.update(hidden, visibility, eye, 192f, 192f, EVERYWHERE).width());

        // Air above the surface completes a brick only once Sodium has reported every section as empty.
        assertFalse(coverage.update(hidden, visibility, eye, 192f, 192f, EVERYWHERE).isFullyInterior(4, 3, 0, 2));
        for (int x = 3; x <= 6; ++x)
            for (int z = -1; z <= 2; ++z) coverage.setEmpty(SectionPos.asLong(x, 4, z), true);
        assertTrue(coverage.update(hidden, visibility, eye, 192f, 192f, EVERYWHERE).isFullyInterior(4, 3, 0, 2));
        coverage.setEmpty(SectionPos.asLong(5, 4, 1), false);
        assertFalse(coverage.update(hidden, visibility, eye, 192f, 192f, EVERYWHERE).isFullyInterior(4, 3, 0, 2));
        hidden.add(SectionPos.asLong(5, 4, 1));
        assertTrue(coverage.update(hidden, visibility, eye, 192f, 192f, EVERYWHERE).isFullyInterior(4, 3, 0, 2));

        // Beyond that distance a column needs a section in view, and sections far above the eye never qualify.
        hidden.clear();
        hidden.add(SectionPos.asLong(11, 2, 0));
        hidden.add(SectionPos.asLong(11, 2, 1));
        hidden.add(SectionPos.asLong(2, 14, 0));
        var ring = coverage.update(hidden, visibility, eye, 192f, 192f, EVERYWHERE);
        assertEquals(1, ring.flags()[(-ring.minZ()) * ring.width() + 11] & 1);
        assertEquals(0, ring.flags()[(1 - ring.minZ()) * ring.width() + 11]);
        assertEquals(3, ring.height());
    }

    @Test void undergroundBypassCannotHideTheSurfaceOrReuseItsMask() {
        var coverage = new DistantProjection.Coverage();
        var hidden = new LongArrayList();
        var visibility = IntBuffer.allocate(64 * 64);
        for (int x = -1; x <= 2; ++x) {
            for (int z = -1; z <= 2; ++z) {
                coverage.setResident(SectionPos.asLong(x, -2, z), true);
                coverage.setResident(SectionPos.asLong(x, 4, z), true);
            }
        }
        var low = coverage.update(hidden, visibility, new Vec3(0, 159, 0), 192f, 0f, EVERYWHERE);
        assertFalse(low.isFullyInterior(0, -2, 0, 1));
        var high = coverage.update(hidden, visibility, new Vec3(0, 160, 0), 192f, 0f, EVERYWHERE);
        assertTrue(high.isFullyInterior(0, -2, 0, 1));
        assertFalse(high.isFullyInterior(0, 4, 0, 1));
        for (int i = 0; i < visibility.capacity(); ++i) visibility.put(i, 1 << 4);
        var visible = coverage.update(hidden, visibility, new Vec3(0, 160, 0), 192f, 0f, EVERYWHERE);
        assertNotSame(high, visible);
        assertTrue(visible.isFullyInterior(0, 4, 0, 1));
        assertFalse(visible.isFullyInterior(0, 3, 0, 2));
        assertFalse(visible.isFullyInterior(0, -1, 0, 1));
        coverage.setResident(SectionPos.asLong(0, 4, 0), false);
        var missing = coverage.update(hidden, visibility, new Vec3(0, 160, 0), 192f, 0f, EVERYWHERE);
        assertFalse(missing.isFullyInterior(0, 4, 0, 1));
        assertTrue(missing.isFullyInterior(0, -2, 0, 1));
    }

    @Test void coverageRechecksSectionReplacementsAndInPlaceVisibilityChanges() {
        var coverage = new DistantProjection.Coverage();
        var hidden = new LongArrayList();
        var bits = ByteBuffer.allocateDirect(64 * 64 * Integer.BYTES).order(ByteOrder.nativeOrder()).asIntBuffer();
        var eye = new Vec3(8, 72, 8);
        long left = SectionPos.asLong(0, 4, 0);
        long right = SectionPos.asLong(1, 4, 0);
        bits.put(0, 1 << 4).put(1, 1 << 4);
        coverage.setResident(left, true);
        var first = coverage.update(hidden, bits, eye, 192f, 0f, EVERYWHERE);
        assertEquals(0, first.minX());
        assertSame(first, coverage.update(hidden, bits, new Vec3(8, 72, 8), 192f, 0f, EVERYWHERE));
        coverage.setResident(left, false);
        coverage.setResident(right, true);
        assertEquals(1, coverage.update(hidden, bits, eye, 192f, 0f, EVERYWHERE).minX());
        bits.put(1, 0);
        assertEquals(0, coverage.update(hidden, bits, eye, 192f, 0f, EVERYWHERE).flags()[0]);
        coverage.setEmpty(left, true);
        assertEquals(31, coverage.update(hidden, bits, eye, 192f, 0f, EVERYWHERE).flags()[0]);
        coverage.setEmpty(left, false);
        coverage.setEmpty(right, true);
        assertEquals(1, coverage.update(hidden, bits, eye, 192f, 0f, EVERYWHERE).minX());
        coverage.clear();
        assertEquals(0, coverage.update(hidden, bits, eye, 192f, 0f, EVERYWHERE).flags()[0]);
        hidden.add(left);
        assertEquals(0, coverage.update(hidden, bits, eye, 192f, 192f, EVERYWHERE).minX());
        hidden.set(0, right);
        assertEquals(1, coverage.update(hidden, bits, eye, 192f, 192f, EVERYWHERE).minX());
        assertEquals(0, bits.position());
    }

    @Test void coverageOutsideTheViewStaysUntilItIsSeenAgain() {
        var coverage = new DistantProjection.Coverage();
        var hidden = new LongArrayList();
        var visibility = IntBuffer.allocate(64 * 64);
        var eye = new Vec3(8, 72, 8);
        int front = DistantProjection.visibilityIndex(0, -11), rear = DistantProjection.visibilityIndex(0, 11);
        coverage.setResident(SectionPos.asLong(0, 4, -11), true);
        coverage.setResident(SectionPos.asLong(0, 4, 11), true);
        var forward = new Matrix4f().setPerspective((float) Math.toRadians(70), 16f / 9f, 12f, 16384f, true);
        var back = new Matrix4f(forward).rotateY((float) Math.PI);
        visibility.put(front, 1 << 4);
        assertEquals(1, coverage.update(hidden, visibility, eye, 192f, 192f, forward).depth());
        assertTrue(coverage.opened());

        // Turning around brings the second section into view. The first one is no longer drawn but keeps its place.
        visibility.put(front, 0).put(rear, 1 << 4);
        var both = coverage.update(hidden, visibility, eye, 192f, 192f, back);
        assertEquals(23, both.depth());
        assertFalse(coverage.opened());
        assertSame(both, coverage.update(hidden, visibility, eye, 192f, 192f, back));

        // Seen again without being drawn, it leaves a hole. That has to show even if the visibility stays the same.
        var gone = coverage.update(hidden, visibility, eye, 192f, 192f, forward);
        assertEquals(11, gone.minZ());
        assertTrue(coverage.opened());
        coverage.setResident(SectionPos.asLong(0, 4, 11), false);
        assertEquals(0, coverage.update(hidden, visibility, eye, 192f, 192f, forward).flags()[0]);
        assertFalse(coverage.opened());
    }

    @Test void projectionReverseZDepthTransformAndSectionMask() {
        // Standard reverse-Z main projection (near=0.05, far=512).
        Matrix4f mainProj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16f / 9f, 512f, 0.05f, true);
        Matrix4f distProj = DistantProjection.distantProjection(mainProj, 2048f, new Matrix4f());
        Matrix4f xform = DistantProjection.depthTransform(mainProj, distProj, new Matrix4f());

        // Check near=12 -> 1.0 and far=16384 -> 0.0 in distant projection.
        Vector4f nearPt = new Vector4f(0, 0, -12f, 1).mul(distProj);
        assertEquals(1f, nearPt.z / nearPt.w, 1e-5f);
        Vector4f farPt = new Vector4f(0, 0, -16384f, 1).mul(distProj);
        assertEquals(0f, farPt.z / farPt.w, 1e-5f);

        // At d=200 blocks, xform * distClip must equal mainClip Z.
        Vector4f viewPt = new Vector4f(10f, -5f, -200f, 1f);
        Vector4f mainClip = new Vector4f(viewPt).mul(mainProj);
        Vector4f distClip = new Vector4f(viewPt).mul(distProj);
        Vector4f remapped = new Vector4f(distClip).mul(xform);
        assertEquals(mainClip.z / mainClip.w, remapped.z / remapped.w, 1e-5f);

        // Screen-space focal length scales with render size and handles degenerate matrices safely.
        assertEquals(514f, DistantProjection.focalPixels(new Matrix4f().zero(), 1280, 720), 1e-3f);
        float focalHalf = DistantProjection.focalPixels(mainProj, 1280, 720);
        float focalDirect = DistantProjection.focalPixels(mainProj, 2560, 1440);
        Matrix4f spyglassProj = new Matrix4f().setPerspective((float) Math.toRadians(7.0), 16f / 9f, 0.05f, 512f);
        float focalZoom = DistantProjection.focalPixels(spyglassProj, 2560, 1440);
        assertEquals(514.13f, focalHalf, 1.0f);
        assertEquals(1028.27f, focalDirect, 1.0f);
        assertTrue(focalZoom > 4000f, "Spyglass zoom must scale focal length to trigger LOD refinement");
        assertEquals(focalDirect, DistantProjection.focalPixels(1440, 70f), 0.01f);
        assertEquals(focalHalf, DistantProjection.focalPixels(720, 70f), 0.01f);
        assertEquals(focalZoom, DistantProjection.focalPixels(1440, 7f), 0.01f);
        assertTrue(DistantTracker.splitRadius(1, DistantConfig.Detail.BALANCED, focalHalf) > 175f);
        assertTrue(DistantTracker.splitRadius(1, DistantConfig.Detail.QUALITY, focalHalf)
                > DistantTracker.splitRadius(1, DistantConfig.Detail.BALANCED, focalHalf));
        assertTrue(DistantTracker.splitRadius(4, DistantConfig.Detail.BALANCED, focalZoom)
                > DistantTracker.splitRadius(4, DistantConfig.Detail.BALANCED, focalDirect) * 1.5f);

        // Top-down demand collector returns MAX_LOD roots first, then refines children once roots resolve.
        var resolved = new LongOpenHashSet();
        DistantTracker.Residency demandRes = new DistantTracker.Residency() {
            @Override public boolean exists(long key) { return resolved.contains(key); }
            @Override public boolean hasReadyMesh(long key) { return resolved.contains(key); }
            @Override public boolean isEmpty(long key) { return false; }
        };
        var tracker = new DistantTracker();
        var demand = new LongArrayList();
        tracker.collectDemand(0, 80, 0, 8192f, DistantConfig.Detail.BALANCED, focalDirect,
                -64, 320, demandRes, null, demand);
        assertFalse(demand.isEmpty());
        for (int i = 0; i < demand.size(); ++i) {
            assertEquals(TilePos.MAX_LOD, TilePos.lod(demand.getLong(i)));
        }
        for (int i = 0; i < demand.size(); ++i) resolved.add(demand.getLong(i));
        tracker.collectDemand(0, 80, 0, 8192f, DistantConfig.Detail.BALANCED, focalDirect,
                -64, 320, demandRes, null, demand);
        assertFalse(demand.isEmpty());
        for (int i = 0; i < demand.size(); ++i) {
            assertEquals(TilePos.MAX_LOD - 1, TilePos.lod(demand.getLong(i)));
        }

        // BFS demand must never starve the +X root when the -X root has already subdivided deep.
        var westOnly = new LongOpenHashSet();
        long westRoot = TilePos.pack(TilePos.MAX_LOD, -1, -1);
        long eastRoot = TilePos.pack(TilePos.MAX_LOD, 0, -1);
        westOnly.add(westRoot);
        for (int lod = TilePos.MAX_LOD; lod >= 2; --lod) {
            for (int q = 0; q < 4; ++q) westOnly.add(TilePos.child(TilePos.pack(lod, -1, -1), q));
        }
        DistantTracker.Residency asymRes = new DistantTracker.Residency() {
            @Override public boolean exists(long key) { return westOnly.contains(key); }
            @Override public boolean hasReadyMesh(long key) { return westOnly.contains(key); }
            @Override public boolean isEmpty(long key) { return false; }
        };
        tracker.collectDemand(68, 122, 374, 2048f, DistantConfig.Detail.BALANCED, focalDirect,
                -64, 320, asymRes, null, demand);
        assertTrue(demand.contains(eastRoot), "BFS must demand missing +X root before fine -X children");

        // 3x3 chunk grid: center has flag 1 (fully interior), corners have 1 + two edge bits.
        var sections = new LongOpenHashSet();
        for (int cz = -1; cz <= 1; ++cz) {
            for (int cx = -1; cx <= 1; ++cx) {
                sections.add(SectionPos.asLong(cx, 4, cz));
            }
        }
        var mask = DistantProjection.buildSectionMask(sections);
        assertEquals(-1, mask.minX());
        assertEquals(-1, mask.minZ());
        assertEquals(3, mask.width());
        assertEquals(3, mask.depth());
        assertEquals(1, mask.height());
        assertEquals(1, mask.flags()[1 * 3 + 1] & 0xFF);
        assertEquals(1 | 2 | 8, mask.flags()[0] & 0xFF);
        assertEquals(1 | 4 | 16, mask.flags()[8] & 0xFF);
        assertTrue(mask.isFullyInterior(0, 4, 0, 1));
        assertFalse(mask.isFullyInterior(-1, 4, -1, 2));

        // 4x4 interior core inside a 6x6 Sodium grid: central 2x2 brick (chunks 0..1) is fully interior.
        var wide = new LongOpenHashSet();
        for (int cz = -2; cz <= 3; ++cz) {
            for (int cx = -2; cx <= 3; ++cx) {
                wide.add(SectionPos.asLong(cx, 4, cz));
                wide.add(SectionPos.asLong(cx, 5, cz));
            }
        }
        var wideMask = DistantProjection.buildSectionMask(wide);
        assertTrue(wideMask.isFullyInterior(0, 4, 0, 2));
        assertFalse(wideMask.isFullyInterior(-2, 4, 0, 2));
        assertFalse(wideMask.isFullyInterior(2, 4, 0, 2));

        // Frustum culling with overscan margin (camera looking down -Z).
        var frustum = DistantProjection.frustum(distProj, 1.08f, 1.09f);
        assertTrue(frustum.testAab(-16f, -16f, -200f, 16f, 16f, -168f));
        assertFalse(frustum.testAab(-16f, -16f, 50f, 16f, 16f, 82f));
        assertFalse(frustum.testAab(300f, -16f, -100f, 332f, 16f, -68f));
        assertTrue(frustum.testAab(-400f, -16f, -200f, 400f, 16f, -168f));
        var view = new DistantProjection.View(frustum, 0f, 0f);

        var existing = new LongOpenHashSet();
        var ready = new LongOpenHashSet();
        long front = TilePos.pack(0, 0, -4);
        long behind = TilePos.pack(0, 0, 4);
        long interior = TilePos.pack(0, 0, 0);
        for (long leaf : new long[]{front, behind, interior}) {
            long cur = leaf;
            while (true) {
                existing.add(cur);
                ready.add(cur);
                if (TilePos.lod(cur) == TilePos.MAX_LOD) break;
                cur = TilePos.parent(cur);
            }
        }
        var roots = new LongOpenHashSet();
        roots.add(TilePos.pack(TilePos.MAX_LOD, 0, 0));
        roots.add(TilePos.pack(TilePos.MAX_LOD, 0, -1));
        DistantTracker.Residency res = new DistantTracker.Residency() {
            @Override public boolean exists(long key) { return existing.contains(key); }
            @Override public boolean hasReadyMesh(long key) { return ready.contains(key); }
            @Override public boolean isEmpty(long key) { return false; }
        };
        LongArrayList culled = new DistantTracker().select(
                16.0, 16.0, 16.0, 2048f, DistantConfig.Detail.BALANCED, 514f, 0, 32, roots, res, view, wideMask);
        assertTrue(culled.contains(front));
        assertFalse(culled.contains(behind));
        assertTrue(culled.contains(interior));
        for (int z = -1; z <= 2; ++z) {
            for (int x = -1; x <= 2; ++x) {
                wide.add(SectionPos.asLong(x, 0, z));
                wide.add(SectionPos.asLong(x, 1, z));
            }
        }
        var covered = new DistantTracker().select(16, 16, 16, 2048f, DistantConfig.Detail.BALANCED, 514f, 0, 32,
                roots, res, view, DistantProjection.buildSectionMask(wide));
        assertFalse(covered.contains(interior));
        assertTrue(covered.contains(front));
    }

    @Test void regionScannerRejectsTornAndMismatchedRegions(@TempDir Path dir) throws Exception {
        AtomicInteger completed = new AtomicInteger();
        DistantRegionScanner.ChunkSink sink = new DistantRegionScanner.ChunkSink() {
            @Override public void accept(int cx, int cz, SerializableChunkData data) {}
            @Override public void onRegionComplete(int rx, int rz, long mtimeMillis) { completed.incrementAndGet(); }
        };
        AtomicBoolean cancelled = new AtomicBoolean();

        // 1. Small/empty region (< 2 sectors) completes cleanly.
        Path emptyMca = dir.resolve("r.0.0.mca");
        Files.write(emptyMca, new byte[4096]);
        assertTrue(DistantRegionScanner.scanRegion(
                new DistantRegionScanner.RegionEntry(0, 0, emptyMca, 1L, 0.0), null, null, cancelled, sink));
        assertEquals(1, completed.get());

        // 2. Torn region pointing past EOF is rejected without marking complete.
        Path eofMca = dir.resolve("r.0.1.mca");
        byte[] eofBytes = new byte[8192];
        ByteBuffer.wrap(eofBytes).putInt(0, (2 << 8) | 1);
        Files.write(eofMca, eofBytes);
        assertFalse(DistantRegionScanner.scanRegion(
                new DistantRegionScanner.RegionEntry(0, 1, eofMca, 1L, 0.0), null, null, cancelled, sink));
        assertEquals(1, completed.get());

        // 3. Torn region whose declared length overflows sectorCount * 4096 is rejected.
        Path overflowMca = dir.resolve("r.1.0.mca");
        byte[] overflowBytes = new byte[12288];
        ByteBuffer.wrap(overflowBytes).putInt(0, (2 << 8) | 1);
        ByteBuffer.wrap(overflowBytes, 8192, 4).putInt(5000);
        overflowBytes[8196] = 2;
        Files.write(overflowMca, overflowBytes);
        assertFalse(DistantRegionScanner.scanRegion(
                new DistantRegionScanner.RegionEntry(1, 0, overflowMca, 1L, 0.0), null, null, cancelled, sink));
        assertEquals(1, completed.get());

        // 4. Torn region where slot (0,0) holds a chunk tagged with wrong coordinates (5,7) is rejected.
        Path mismatchMca = dir.resolve("r.2.0.mca");
        byte[] mismatchBytes = makeSingleChunkRegion(0, 0, 5, 7);
        Files.write(mismatchMca, mismatchBytes);
        assertFalse(DistantRegionScanner.scanRegion(
                new DistantRegionScanner.RegionEntry(2, 0, mismatchMca, 1L, 0.0), null, null, cancelled, sink));
        assertEquals(1, completed.get());

        // 5. Region where slot (0,0) holds matching coordinates (64,0) passes coordinate validation cleanly.
        Path okMca = dir.resolve("r.2.1.mca");
        byte[] okBytes = makeSingleChunkRegion(0, 0, 64, 32);
        Files.write(okMca, okBytes);
        assertTrue(DistantRegionScanner.scanRegion(
                new DistantRegionScanner.RegionEntry(2, 1, okMca, 1L, 0.0), null, null, cancelled, sink));
        assertEquals(2, completed.get());
    }

    @Test void maxLodOriginTileDoesNotCollideWithInvalidSentinelAndCaveSpansStayCompact() {
        long originRoot = TilePos.pack(TilePos.MAX_LOD, 0, 0);
        assertEquals(Long.MIN_VALUE, originRoot);
        assertNotEquals(TilePos.INVALID, originRoot);
        assertEquals(TilePos.MAX_LOD, TilePos.lod(originRoot));
        assertEquals(0, TilePos.x(originRoot));
        assertEquals(0, TilePos.z(originRoot));

        DistantStyleTable styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF888888, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int grass = styles.registerStyle("minecraft:grass_block", solidStyle(0xFF55AA55, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int leaves = styles.registerStyle("minecraft:oak_leaves", solidStyle(0xFF338833, 0, DistantStyleTable.CLASS_LEAVES, 0));

        DistantTile tile = new DistantTile();
        for (int z = 0; z < TilePos.SIDE; ++z) {
            for (int x = 0; x < TilePos.SIDE; ++x) {
                int col = TilePos.columnIndex(x, z);
                tile.addSpan(col, -64, 20, stone, stone, 0, 0);
                tile.addSpan(col, 30, 64, grass, stone, 0, 15);
                if (x >= 10 && x <= 14 && z >= 10 && z <= 14) {
                    tile.addSpan(col, 68, 72, leaves, leaves, 0, 15);
                }
            }
        }
        DistantTile[] neighbors = {tile, tile, tile, tile};
        DistantTileMesher.MeshResult mesh = DistantTileMesher.mesh(
                TilePos.pack(1, 0, 0), tile, neighbors, styles, new DistantTileMesher.Scratch());
        assertFalse(mesh.isEmpty());
        assertTrue(mesh.opaqueCount() < 128, "Buried dark cave spans must not explode side quads: " + mesh.opaqueCount());
    }

    @Test void wallsBesideTreesAndBelowDarkHollowsStayClosedAndLit() {
        DistantStyleTable styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF888888, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int grass = styles.registerStyle("minecraft:grass_block", solidStyle(0xFF55AA55, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int leaves = styles.registerStyle("minecraft:spruce_leaves", solidStyle(0xFF336633, 0, DistantStyleTable.CLASS_LEAVES, 0));

        DistantTile tile = new DistantTile();
        for (int z = 0; z < TilePos.SIDE; ++z) {
            for (int x = 0; x < TilePos.SIDE; ++x) {
                int col = TilePos.columnIndex(x, z);
                if (x < 16) {
                    // A cliff over lower ground, with a dark cave inside.
                    tile.addSpan(col, -64, 50, stone, stone, 0, 0);
                    tile.addSpan(col, 58, 66, grass, stone, 0, 15);
                } else {
                    // Lower ground beneath a floating spruce canopy.
                    tile.addSpan(col, -64, 40, grass, stone, 0, 11);
                    tile.addSpan(col, 60, 64, leaves, leaves, 0, 15);
                }
            }
        }
        DistantTile[] neighbors = {tile, tile, tile, tile};
        var mesh = DistantTileMesher.mesh(TilePos.pack(0, 0, 0), tile, neighbors, styles, new DistantTileMesher.Scratch(), true);
        int[] wall = new int[128];
        for (Quad quad : quads(mesh)) {
            assertTrue(quad.sky > 0, "Nothing in sight is dark here: " + quad);
            if (quad.face != DistantTileMesher.FACE_EAST || quad.x != 15) continue;
            assertEquals(quad.y >= 65 ? 15 : 11, quad.sky, "A wall is as bright as the air beside it");
            for (int y = quad.y; y < quad.y + quad.h; ++y) wall[y] += quad.w;
        }
        for (int y = 41; y <= 66; ++y) assertEquals(TilePos.SIDE, wall[y], "Hole or overlap in the cliff at " + y);
        assertEquals(0, wall[40]);
        assertEquals(0, wall[67]);
    }

    @Test void coarserTilesKeepHeightsAndRiversWhileWoodsCloseUp() {
        DistantStyleTable styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF888888, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int water = styles.registerStyle("minecraft:water", solidStyle(0x803F76E4, 0, DistantStyleTable.CLASS_WATER, 0));
        int leaves = styles.registerStyle("minecraft:oak_leaves", solidStyle(0xFF338833, 0, DistantStyleTable.CLASS_LEAVES, 0));
        int snow = styles.registerStyle("minecraft:snow", solidStyle(0xFFFFFFFF, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        var random = new java.util.Random(7);
        for (float chance : new float[]{0f, 0.1f, 0.5f}) {
            DistantTile child = new DistantTile();
            for (int col = 0; col < TilePos.AREA; ++col) {
                int ground = 64 + random.nextInt(40);
                child.addSpan(col, -64, ground, stone, stone, 0, 15);
                if ((col & 31) < 8) child.setFluid(col, ground + 3, water, 0, 15, 3);
                else if (random.nextFloat() < chance) child.addSpan(col, ground + 3, ground + 7, random.nextBoolean() ? leaves : snow, leaves, 0, 15);
            }
            for (int q = 0; q < 4; ++q) child.markPopulatedQuadrant(q & 1, q >> 1);
            DistantTile parent = new DistantTile();
            parent.downsampleFromChild(0, 0, child, styles);
            int crowns = 0;
            for (int z = 0; z < 16; ++z) {
                for (int x = 0; x < 16; ++x) {
                    int col = TilePos.columnIndex(x, z), first = TilePos.columnIndex(2 * x, 2 * z);
                    assertEquals(x < 4, parent.fluidY(col) != DistantTile.NO_Y, "The banks of a river moved");
                    if (chance == 0f) assertEquals(child.spanMaxY(first, 0), parent.spanMaxY(col, 0), "The ground drifts from level to level");
                    if (parent.spanCount(col) > 1) ++crowns;
                }
            }
            float cover = crowns / 192f;
            assertTrue(chance == 0.5f ? cover > 0.6f : cover < 0.1f, chance + " became " + cover);
        }
    }

    @Test void downsamplingKeepsTheSpaceUnderTheCrownsUnlessMostColumnsAreTrunks() {
        var styles = new DistantStyleTable();
        int rock = styles.registerStyle("rock", solidStyle(0, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int trunk = styles.registerStyle("trunk", solidStyle(0, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int leaves = styles.registerStyle("leaves", solidStyle(0, 0, DistantStyleTable.CLASS_LEAVES, 0));
        for (int trunks = 1; trunks <= 4; ++trunks) {
            var child = new DistantTile();
            for (int i = 0; i < 4; ++i) {
                int col = TilePos.columnIndex(i & 1, i >> 1);
                child.addSpan(col, -64, 70, rock, rock, 0, 12);
                if (i < trunks) child.addSpan(col, 71, 74, trunk, trunk, 0, 13);
                child.addSpan(col, 75, 77, leaves, leaves, 0, 15);
            }
            var parent = new DistantTile();
            parent.downsampleFromChild(0, 0, child, styles);
            assertEquals(trunks > 2 ? 3 : 2, parent.spanCount(0));
            assertEquals(leaves, parent.spanSideStyle(0, parent.spanCount(0) - 1));
            if (trunks > 2) assertEquals(trunk, parent.spanSideStyle(0, 1));
        }
    }

    @Test void wallsShowSoilAndRockAsFarAsTheyAreInSight() {
        DistantStyleTable styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF888888, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int dirt = styles.registerStyle("minecraft:dirt", solidStyle(0xFF775533, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int grass = styles.registerStyle("minecraft:grass_block", solidStyle(0xFF55AA55, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        for (int lod = 0; lod <= 4; ++lod) {
            int stride = TilePos.stride(lod);
            for (int drop : new int[]{1, 3, 7, 12, 40}) {
                // The cliff is in the middle of a tile and again at its western border.
                DistantTile tile = new DistantTile();
                for (int col = 0; col < TilePos.AREA; ++col) {
                    int ground = (col & 31) < 16 ? 100 : 100 - drop;
                    tile.addSpan(col, -64, ground - 4, stone, stone, 0, 0);
                    tile.addSpan(col, ground - 3, ground, grass, dirt, 0, 15);
                }
                DistantTile[] neighbors = {tile, tile, tile, tile};
                var mesh = DistantTileMesher.mesh(TilePos.pack(lod, 0, 0), tile, neighbors, styles, new DistantTileMesher.Scratch(), true);
                for (int face : new int[]{DistantTileMesher.FACE_EAST, DistantTileMesher.FACE_WEST}) {
                    int[] wall = new int[drop + 1];
                    for (Quad quad : quads(mesh)) {
                        assertFalse(quad.face == DistantTileMesher.FACE_UP && quad.style != grass, "Rock below soil has no surface");
                        assertNotEquals(DistantTileMesher.FACE_DOWN, quad.face);
                        if (quad.face != face || quad.x != (face == DistantTileMesher.FACE_EAST ? 15 : 0) || quad.z != 0) continue;
                        for (int y = quad.y; y < quad.y + quad.h; ++y) if (y > 100 - drop) wall[100 - y] = quad.style;
                    }
                    for (int depth = 0; depth < drop; ++depth) {
                        int expected = drop < 2 * stride || depth == 0 && stride < 8 ? grass
                                : stride > 1 && drop <= 4 + 2 * stride || depth <= 3 && stride < 8 ? dirt : stone;
                        assertEquals(expected, wall[depth], "lod " + lod + " face " + face + " drop " + drop + " depth " + depth);
                    }
                }
            }
        }
    }

    @Test void chunksAreStoredAsSoilOnRockWithoutWhatNobodyCanSee() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        DistantStyleTable styles = new DistantStyleTable();
        Map<Block, Integer> looks = new HashMap<>();
        for (Block block : List.of(Blocks.STONE, Blocks.DIRT, Blocks.GRASS_BLOCK, Blocks.COAL_ORE, Blocks.OAK_LEAVES, Blocks.WATER)) {
            byte kind = block == Blocks.WATER ? DistantStyleTable.CLASS_WATER : block == Blocks.OAK_LEAVES ? DistantStyleTable.CLASS_LEAVES : DistantStyleTable.CLASS_OPAQUE;
            looks.put(block, styles.registerStyle(block.toString(), solidStyle(0xFF888888, 0, kind, 0)));
        }
        var biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        biomes.register(Biomes.PLAINS, VanillaRegistries.createWorldLookup().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS).value(), RegistrationInfo.BUILT_IN);
        var containers = PalettedContainerFactory.create(biomes.freeze());

        // Ground that falls off by 20 blocks in the middle, a flooded cave below it, a pond, and a bush on the lower part.
        var sections = new LevelChunkSection[3];
        var light = new DataLayer[3];
        for (int i = 0; i < 3; ++i) {
            sections[i] = new LevelChunkSection(containers);
            light[i] = new DataLayer();
        }
        for (int x = 0; x < 16; ++x) {
            for (int z = 0; z < 16; ++z) {
                int ground = x < 8 ? 100 : 80;
                boolean pond = x == 0;
                for (int y = 64; y < 112; ++y) {
                    Block block = y > ground ? x == 12 && z == 12 && y < ground + 3 ? Blocks.OAK_LEAVES : null
                            : pond && y == ground ? Blocks.WATER : y == ground ? Blocks.GRASS_BLOCK : y >= ground - 3 ? Blocks.DIRT
                            : y == ground - 6 ? Blocks.COAL_ORE : y >= 68 && y < 72 ? y < 70 ? Blocks.WATER : null : Blocks.STONE;
                    if (block != null) sections[y / 16 - 4].setBlockState(x, y & 15, z, block.defaultBlockState(), false);
                    if (y > ground || pond && y == ground) light[y / 16 - 4].set(x, y & 15, z, 15);
                }
            }
        }
        var extractor = new DistantSession.ChunkExtractor(styles, state -> looks.getOrDefault(state.getBlock(), 0), biome -> 1, true);
        extractor.beginChunk();
        for (int i = 2; i >= 0; --i) extractor.feedSectionTopDown(i + 4, sections[i].getStates(), sections[i].getBiomes(), null, light[i], true);
        DistantTile tile = new DistantTile();
        assertTrue(extractor.writeQuadrant(tile, 1, 0, true));

        int stone = looks.get(Blocks.STONE), dirt = looks.get(Blocks.DIRT), grass = looks.get(Blocks.GRASS_BLOCK);
        for (int x : new int[]{0, 4, 7, 8, 12, 15}) {
            int col = TilePos.columnIndex(16 + x, 12), ground = x == 0 ? 99 : x < 8 ? 100 : 80;
            assertEquals(x == 12 ? 4 : 3, tile.spanCount(col), "column " + x);
            assertEquals(67, tile.spanMaxY(col, 0));
            assertEquals(72, tile.spanMinY(col, 1));
            assertEquals(ground - (x == 0 ? 3 : 4), tile.spanMaxY(col, 1));
            assertEquals(stone, tile.spanSideStyle(col, 1), "One block of ore does not make a cliff of ore");
            assertEquals(ground, tile.spanMaxY(col, 2));
            assertEquals(x == 0 ? dirt : grass, tile.spanTopStyle(col, 2));
            assertEquals(dirt, tile.spanSideStyle(col, 2));
            assertEquals(x == 12 ? 14 : 15, tile.spanSkyLight(col, 2), "Leaves take some of the light");
            assertEquals(tile.spanMaxY(col, 1) + 1, tile.spanMinY(col, 2));
            assertEquals(0, tile.spanSkyLight(col, 1));
            assertEquals(x == 0 ? 100 : DistantTile.NO_Y, tile.fluidY(col), "Only water in the open counts");
        }
        assertEquals(looks.get(Blocks.OAK_LEAVES), tile.spanTopStyle(TilePos.columnIndex(28, 12), 3));
        assertEquals(1, tile.biome(TilePos.columnIndex(20, 3)));
        assertTrue(tile.hasOnlineQuadrant(1, 0));
        assertFalse(tile.hasPopulatedQuadrant(0, 0));
    }

    @Test void iceAndGlassAreDrawnAfterTheWaterBelowThem() {
        DistantStyleTable styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF888888, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int water = styles.registerStyle("minecraft:water", solidStyle(0x803F76E4, 0, DistantStyleTable.CLASS_WATER, 0));
        int ice = styles.registerStyle("minecraft:ice", solidStyle(0xA0A0C0FF, 0, DistantStyleTable.CLASS_TRANSLUCENT, 0));
        DistantTile tile = new DistantTile();
        for (int col = 0; col < TilePos.AREA; ++col) {
            tile.addSpan(col, -64, 40, stone, stone, 0, 0);
            tile.addSpan(col, 62, 62, ice, ice, 0, 15);
            tile.setFluid(col, 61, water, 0, 13, 3);
        }
        DistantTile[] neighbors = {tile, tile, tile, tile};
        var mesh = DistantTileMesher.mesh(TilePos.pack(0, 0, 0), tile, neighbors, styles, new DistantTileMesher.Scratch(), true);
        var drawn = quads(mesh).subList(mesh.opaqueCount(), mesh.opaqueCount() + mesh.translucentCount());
        assertEquals(List.of(water, ice), drawn.stream().map(quad -> quad.style).toList());
        assertEquals(List.of(61, 62), drawn.stream().map(quad -> quad.y).toList());
    }

    @Test void biomeGridReachesOneColumnIntoTheNeighbors() {
        DistantStyleTable styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF888888, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        DistantTile[] tiles = new DistantTile[5];
        for (int i = 0; i < tiles.length; ++i) {
            tiles[i] = new DistantTile();
            for (int col = 0; col < TilePos.AREA; ++col) {
                tiles[i].addSpan(col, -64, 64, stone, stone, 0, 15);
                tiles[i].setBiome(col, i);
            }
        }
        var mesh = DistantTileMesher.mesh(TilePos.pack(0, 0, 0), tiles[0],
                new DistantTile[]{tiles[1], tiles[2], tiles[3], null}, styles, new DistantTileMesher.Scratch(), true);
        int side = DistantTileMesher.BIOME_SIDE;
        assertEquals(1, mesh.bytes()[64 + 10]);
        assertEquals(2, mesh.bytes()[64 + 33 * side + 10]);
        assertEquals(3, mesh.bytes()[64 + 10 * side]);
        assertEquals(0, mesh.bytes()[64 + 10 * side + 1]);
        assertEquals(0, mesh.bytes()[64 + 10 * side + 33], "Without a neighbor the own biome goes on");
    }

    private record Quad(int x, int z, int y, int face, int w, int h, int style, int sky) {}

    private static List<Quad> quads(DistantTileMesher.MeshResult mesh) {
        ByteBuffer buf = ByteBuffer.wrap(mesh.bytes()).order(ByteOrder.nativeOrder());
        List<Quad> out = new ArrayList<>();
        for (int i = 0; i < mesh.opaqueCount() + mesh.translucentCount(); ++i) {
            int lo = buf.getInt(DistantTileMesher.PREFIX_BYTES + i * 8);
            int hi = buf.getInt(DistantTileMesher.PREFIX_BYTES + i * 8 + 4);
            out.add(new Quad(lo & 31, (lo >>> 5) & 31, TilePos.decodeWorldY(lo >>> 10), (lo >>> 22) & 7,
                    ((lo >>> 25) & 31) + 1, (hi & 31) + 1, (hi >>> 5) & 0x3FFF, (hi >>> 23) & 15));
        }
        return out;
    }

    private static byte[] makeSingleChunkRegion(int localX, int localZ, int tagX, int tagZ) throws Exception {
        CompoundTag tag = new CompoundTag();
        tag.putInt("xPos", tagX);
        tag.putInt("zPos", tagZ);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(compressed))) {
            NbtIo.write(tag, out);
        }
        byte[] payload = compressed.toByteArray();
        byte[] region = new byte[12288];
        int slot = (localZ << 5) | localX;
        ByteBuffer.wrap(region).putInt(slot * 4, (2 << 8) | 1);
        ByteBuffer.wrap(region, 8192, 4).putInt(payload.length + 1);
        region[8196] = 2; // zlib (RegionFileVersion.VERSION_DEFLATE)
        System.arraycopy(payload, 0, region, 8197, payload.length);
        return region;
    }
}
