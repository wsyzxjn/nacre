package dev.nacre;

import dev.nacre.distant.BrickPos;
import dev.nacre.distant.DistantBrick;
import dev.nacre.distant.DistantConfig;
import dev.nacre.distant.DistantMesher;
import dev.nacre.distant.DistantProjection;
import dev.nacre.distant.DistantStorage;
import dev.nacre.distant.DistantStyleTable;
import dev.nacre.distant.DistantStyleTable.FaceSpec;
import dev.nacre.distant.DistantStyleTable.StyleSpec;
import dev.nacre.distant.DistantTracker;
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
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.DeflaterOutputStream;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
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

    @Test void brickPosRoundTripAndHierarchy() {
        int[] coords = {-500000, -17, -1, 0, 1, 17, 500000};
        int[] ys = {-2048, -3, -1, 0, 1, 12, 2047};
        for (int lod = 0; lod <= BrickPos.MAX_LOD; ++lod) {
            for (int x : coords) {
                for (int y : ys) {
                    long key = BrickPos.pack(lod, x, y, -x);
                    assertEquals(lod, BrickPos.lod(key));
                    assertEquals(x, BrickPos.x(key));
                    assertEquals(y, BrickPos.y(key));
                    assertEquals(-x, BrickPos.z(key));
                }
            }
        }
        long parent = BrickPos.pack(2, -3, 1, 4);
        long expectedChildRegion = BrickPos.regionOf(BrickPos.child(parent, 0));
        for (int oct = 0; oct < 8; ++oct) {
            long child = BrickPos.child(parent, oct);
            assertEquals(parent, BrickPos.parent(child));
            assertEquals(expectedChildRegion, BrickPos.regionOf(child));
        }
        int v = BrickPos.packVoxel(1234, 77, 13, 9, 2);
        assertEquals(1234, BrickPos.styleId(v));
        assertEquals(77, BrickPos.biomeId(v));
        assertEquals(13, BrickPos.blockLight(v));
        assertEquals(9, BrickPos.skyLight(v));
        assertEquals(2, BrickPos.meta(v));
    }

    @Test void configClampingAndAtomicPersistence(@TempDir Path dir) throws Exception {
        assertFalse(DistantConfig.Values.DEFAULT.enabled());
        assertFalse(DistantConfig.read(dir.resolve("missing.json")).enabled());
        assertEquals(DistantConfig.MIN_DISTANCE, DistantConfig.Values.clampDistance(4));
        assertEquals(DistantConfig.MAX_DISTANCE, DistantConfig.Values.clampDistance(999));
        assertEquals(128, DistantConfig.Values.clampDistance(127));
        assertEquals(136, DistantConfig.Values.clampDistance(133));

        Path file = dir.resolve("nacre").resolve("distant.json");
        var saved = new DistantConfig.Values(true, 192, DistantConfig.Detail.QUALITY, false, false);
        DistantConfig.write(file, saved);
        assertEquals(saved, DistantConfig.read(file));
        assertThrows(IllegalArgumentException.class, () -> DistantConfig.decode("{broken"));

        // Title-screen early init loads existing config, persists edits immediately, and is idempotent on re-init.
        DistantConfig.init(dir);
        assertEquals(saved, DistantConfig.current());
        DistantConfig.setRenderDistance(160);
        DistantConfig.setHalfResolution(true);
        DistantConfig.init(dir); // Second init (e.g. when DistantWorld class loads) must not clobber edits.
        var expected = new DistantConfig.Values(true, 160, DistantConfig.Detail.QUALITY, true, false);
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

    @Test void brickCompactionAndDownsamplePreserveTopAndExposedEmissive() {
        var styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF808080, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int grass = styles.registerStyle("minecraft:grass_block", solidStyle(0xFF55AA44, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int lantern = styles.registerStyle("minecraft:lantern", solidStyle(0xFFFFCC66,
                DistantStyleTable.FLAG_EMISSIVE, DistantStyleTable.CLASS_CUTOUT, 15));

        DistantBrick child = new DistantBrick();
        int[] oct = new int[4096];
        Arrays.fill(oct, BrickPos.packVoxel(stone, 0, 0, 0, 0));
        // Top layer y=1 at (0..1, 1, 0..1) is grass -> should win over stone below via 3x top bias.
        oct[(1 << 8) | 0] = BrickPos.packVoxel(grass, 0, 0, 15, 0);
        oct[(1 << 8) | 1] = BrickPos.packVoxel(grass, 0, 0, 15, 0);
        oct[(1 << 8) | (1 << 4) | 0] = BrickPos.packVoxel(grass, 0, 0, 15, 0);
        oct[(1 << 8) | (1 << 4) | 1] = BrickPos.packVoxel(grass, 0, 0, 15, 0);

        // Exposed lantern at (2, 1, 0) with air around it -> must survive downsampling.
        for (int y = 0; y < 2; ++y)
            for (int z = 0; z < 2; ++z)
                for (int x = 2; x < 4; ++x)
                    oct[(y << 8) | (z << 4) | x] = BrickPos.packAir(12, 15);
        oct[(1 << 8) | 2] = BrickPos.packVoxel(lantern, 0, 15, 15, 0);

        // Buried lantern at (4, 0, 0) underneath 4 opaque stone blocks -> must NOT leak through roof.
        oct[4] = BrickPos.packVoxel(lantern, 0, 15, 0, 0);

        child.writeOctant(0, 0, 0, oct);
        assertFalse(child.isUniform());

        DistantBrick parent = new DistantBrick();
        parent.downsampleFromChild(0, 0, 0, child, styles);
        assertEquals(grass, BrickPos.styleId(parent.get(0, 0, 0)));
        assertEquals(lantern, BrickPos.styleId(parent.get(1, 0, 0)));
        assertEquals(stone, BrickPos.styleId(parent.get(2, 0, 0)));

        // Compact to LZ4-at-rest and confirm reads, downsampling, and meshing match uncompressed behavior.
        int beforeNonAir = child.nonAirCount();
        child.compactStorage();
        assertTrue(child.isCompressed());
        assertNotNull(child.compressedOrNull());
        assertTrue(child.compressedOrNull().length < 4096);
        // Identical octant write into compressed brick must return zero and stay compressed (zero churn).
        assertEquals(0, child.writeOctant(0, 0, 0, oct));
        assertTrue(child.isCompressed());
        assertEquals(0, parent.downsampleFromChild(0, 0, 0, child, styles));
        // Single-voxel edit must report the change and propagate cleanly.
        int[] edited = oct.clone();
        edited[10] = BrickPos.packVoxel(grass, 0, 0, 15, 0);
        assertNotEquals(0, child.writeOctant(0, 0, 0, edited));
        child.writeOctant(0, 0, 0, oct);
        child.compactStorage();
        DistantBrick restored = DistantBrick.fromCompressed(child.compressedOrNull(), beforeNonAir);
        assertTrue(restored.isCompressed());
        assertEquals(beforeNonAir, restored.nonAirCount());
        DistantBrick parent2 = new DistantBrick();
        parent2.downsampleFromChild(0, 0, 0, restored, styles);
        assertEquals(grass, BrickPos.styleId(parent2.get(0, 0, 0)));
        assertEquals(lantern, BrickPos.styleId(parent2.get(1, 0, 0)));
        DistantMesher.MeshResult mesh = DistantMesher.mesh(
                BrickPos.pack(0, 0, 0, 0), restored, null, styles, -64, 320, true, false, new DistantMesher.Scratch());
        assertFalse(mesh.isEmpty());
        assertTrue(restored.isCompressed());

        // Writing uniform air back compacts brick cleanly.
        child.writeOctant(0, 0, 0, new int[4096]);
        assertTrue(child.isUniform());
        assertTrue(child.isEmpty());
    }

    @Test void mergeMissingOctantsPreservesOnlineEditsAndWaterMetaTracksFill() {
        var styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF808080, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int grass = styles.registerStyle("minecraft:grass_block", solidStyle(0xFF55AA44, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int waterFlags = DistantStyleTable.packFaceFlags(DistantStyleTable.TINT_WATER, false, true, true, false, true, false, false, 0, 0);
        int water = styles.registerStyle("minecraft:water", solidStyle(0x803F76E4, waterFlags, DistantStyleTable.CLASS_WATER, 0));

        // Online partial brick wrote only octant (0,0,0) with grass; complete disk/.mca brick has stone everywhere.
        DistantBrick online = new DistantBrick();
        int[] grassOct = new int[4096];
        Arrays.fill(grassOct, BrickPos.packVoxel(grass, 0, 0, 15, 0));
        online.writeOctant(0, 0, 0, grassOct);
        online.markOnlineOctant(0, 0, 0);
        online.compactStorage();

        DistantBrick complete = new DistantBrick(BrickPos.packVoxel(stone, 0, 0, 0, 0));
        assertTrue(online.mergeMissingOctantsFrom(complete));
        assertEquals(grass, BrickPos.styleId(online.get(0, 0, 0)));
        assertEquals(stone, BrickPos.styleId(online.get(16, 0, 0)));
        assertEquals(stone, BrickPos.styleId(online.get(0, 16, 0)));
        assertEquals(stone, BrickPos.styleId(online.get(16, 16, 16)));

        // Sea-level water at even y=62 (local y=30 water, y=31 air) -> LOD 1 meta=1 (half), LOD 2 meta=2 (3/4).
        int[] lod0Raw = new int[BrickPos.VOLUME];
        Arrays.fill(lod0Raw, BrickPos.packAir(0, 15));
        for (int z = 0; z < 32; ++z) {
            for (int x = 0; x < 32; ++x) {
                for (int y = 0; y <= 30; ++y) {
                    lod0Raw[BrickPos.index(x, y, z)] = BrickPos.packVoxel(water, 0, 0, 15, 3);
                }
            }
        }
        DistantBrick lod0 = DistantBrick.fromRaw(lod0Raw);
        DistantBrick lod1 = new DistantBrick();
        lod1.downsampleFromChild(0, 0, 0, lod0, styles);
        // Local y=15 in LOD 1 covers y=30 (water) and y=31 (air) -> meta must be 1 (2/4 fill).
        int v1Top = lod1.get(0, 15, 0);
        assertEquals(water, BrickPos.styleId(v1Top));
        assertEquals(1, BrickPos.meta(v1Top));
        // Local y=14 in LOD 1 covers y=28..29 (full water) -> meta must be 3 (4/4 fill).
        assertEquals(3, BrickPos.meta(lod1.get(0, 14, 0)));

        DistantBrick lod2 = new DistantBrick();
        lod2.downsampleFromChild(0, 0, 0, lod1, styles);
        // Local y=7 in LOD 2 covers LOD 1 y=14 (full, meta=3) and y=15 (half, meta=1) -> meta must be 2 (3/4 fill).
        int v2Top = lod2.get(0, 7, 0);
        assertEquals(water, BrickPos.styleId(v2Top));
        assertEquals(2, BrickPos.meta(v2Top));
    }

    @Test void editingCompressedBricksKeepsIndependentStorage() {
        int[] section = new int[4096];
        section[0] = BrickPos.packVoxel(1, 0, 0, 15, 0);
        var first = new DistantBrick();
        first.writeOctant(0, 0, 0, section);
        first.compactStorage();
        var second = first.copy();
        byte[] original = first.compressedOrNull();
        assertEquals(0, first.writeOctant(0, 0, 0, section));
        assertSame(original, first.compressedOrNull());

        // Both edits reuse the same thread's unpacking buffer. Neither may retain it.
        section[0] = BrickPos.packVoxel(1, 0, 14, 15, 0);
        first.writeOctant(0, 0, 0, section);
        second.markOnlineOctant(0, 0, 0);
        second.mergeMissingOctantsFrom(new DistantBrick(section[0]));
        assertEquals(section[0], first.get(0, 0, 0));
        assertEquals(1, first.nonAirCount());
        assertEquals(0, first.get(31, 31, 31));
        assertEquals(0, BrickPos.blockLight(second.get(0, 0, 0)));
        assertEquals(section[0], second.get(31, 31, 31));
    }

    @Test void paletteCompressionFormatsRoundTripLosslessly() {
        int[] counts = {5, 64, 512, 5000};
        for (int unique : counts) {
            int[] src = new int[BrickPos.VOLUME];
            for (int i = 0; i < src.length; ++i) {
                int k = i % unique;
                src[i] = BrickPos.packVoxel((k % 1000) + 1, (k / 1000) & 255, k & 15, (k >>> 4) & 15, k & 3);
            }
            DistantBrick brick = DistantBrick.fromRaw(src.clone());
            brick.compactStorage();
            assertTrue(brick.isCompressed());
            if (unique <= 16) assertTrue(brick.compressedOrNull().length < 2048);
            int[] unpacked = new int[BrickPos.VOLUME];
            assertSame(unpacked, brick.unpackInto(new byte[DistantBrick.RAW_BYTES], unpacked));
            assertArrayEquals(src, unpacked);
        }
    }

    @Test void greedyMesherMergesSheetAndCullsOccludedWater() {
        var styles = new DistantStyleTable();
        int stone = styles.registerStyle("minecraft:stone", solidStyle(0xFF808080, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int waterFlags = DistantStyleTable.packFaceFlags(DistantStyleTable.TINT_WATER, false, true, true, false, true, false, false, 0, 0);
        int water = styles.registerStyle("minecraft:water", solidStyle(0x803F76E4, waterFlags, DistantStyleTable.CLASS_WATER, 0));

        // Build an interior 16x1x16 flat stone sheet at x=4..19, y=4, z=4..19 surrounded by sky=15 air.
        int[] raw = new int[BrickPos.VOLUME];
        Arrays.fill(raw, BrickPos.packAir(0, 15));
        int stoneVoxel = BrickPos.packVoxel(stone, 0, 0, 0, 0);
        for (int z = 4; z < 20; ++z) {
            for (int x = 4; x < 20; ++x) {
                raw[BrickPos.index(x, 4, z)] = stoneVoxel;
            }
        }
        DistantBrick brick = DistantBrick.fromRaw(raw);
        long key = BrickPos.pack(0, 0, 0, 0);
        DistantMesher.MeshResult res = DistantMesher.mesh(
                key, brick, null, styles, -64, 320, true, false, new DistantMesher.Scratch());

        // A 16x1x16 slab has 6 faces total (top, bottom, N, S, W, E) when greedily merged!
        assertEquals(6, res.opaqueCount());
        assertEquals(0, res.translucentCount());
        assertEquals(DistantMesher.HEADER_BYTES + 6 * DistantMesher.QUAD_BYTES, res.bytes().length);

        ByteBuffer bb = ByteBuffer.wrap(res.bytes()).order(ByteOrder.nativeOrder());
        assertEquals(0f, bb.getFloat(0));
        assertEquals(1f, bb.getFloat(12));
        for (int f = 0; f < 6; ++f) assertEquals(f, bb.getInt(16 + f * 4));
        assertEquals(6, bb.getInt(40));
        assertEquals(6, bb.getInt(44));
        int minB = bb.getInt(48);
        int maxB = bb.getInt(52);
        assertEquals(4, minB & 255);
        assertEquals(4, (minB >>> 8) & 255);
        assertEquals(4, (minB >>> 16) & 255);
        assertEquals(20, maxB & 255);
        assertEquals(5, (maxB >>> 8) & 255);
        assertEquals(20, (maxB >>> 16) & 255);

        // Unloaded-border underground stone at x=0,z=0 with sky=0 should cull WEST and NORTH skirts (leaving 4 faces).
        int[] borderRaw = new int[BrickPos.VOLUME];
        Arrays.fill(borderRaw, BrickPos.packAir(0, 15));
        borderRaw[BrickPos.index(0, 4, 0)] = stoneVoxel;
        DistantMesher.MeshResult borderRes = DistantMesher.mesh(
                key, DistantBrick.fromRaw(borderRaw), null, styles, -64, 320, true, false, new DistantMesher.Scratch());
        assertEquals(4, borderRes.opaqueCount());

        // Water covered by stone above should emit zero water UP faces.
        int[] wRaw = new int[BrickPos.VOLUME];
        Arrays.fill(wRaw, BrickPos.packAir(0, 15));
        wRaw[BrickPos.index(4, 4, 4)] = BrickPos.packVoxel(water, 0, 0, 15, 3);
        wRaw[BrickPos.index(4, 5, 4)] = stoneVoxel;
        DistantMesher.MeshResult wRes = DistantMesher.mesh(
                key, DistantBrick.fromRaw(wRaw), null, styles, -64, 320, true, false, new DistantMesher.Scratch());
        // Water block has 5 exposed faces (not UP, which is occluded by stone above).
        assertEquals(5, wRes.translucentCount());

        // Crevice AO: floor voxel directly adjacent to a raised step gets non-zero AO packed in bits 30..31 of lo/hi.
        int[] stepRaw = new int[BrickPos.VOLUME];
        Arrays.fill(stepRaw, BrickPos.packAir(0, 15));
        stepRaw[BrickPos.index(8, 4, 8)] = stoneVoxel;
        stepRaw[BrickPos.index(9, 4, 8)] = stoneVoxel;
        stepRaw[BrickPos.index(9, 5, 8)] = stoneVoxel;
        DistantMesher.MeshResult stepRes = DistantMesher.mesh(
                key, DistantBrick.fromRaw(stepRaw), null, styles, -64, 320, true, false, new DistantMesher.Scratch());
        ByteBuffer sbb = ByteBuffer.wrap(stepRes.bytes()).order(ByteOrder.nativeOrder());
        int upStart = sbb.getInt(16 + DistantMesher.FACE_UP * 4);
        int upEnd = sbb.getInt(16 + (DistantMesher.FACE_UP + 1) * 4);
        int maxUpAo = 0;
        for (int i = upStart; i < upEnd; ++i) {
            int lo = sbb.getInt(DistantMesher.HEADER_BYTES + i * 8);
            int hi = sbb.getInt(DistantMesher.HEADER_BYTES + i * 8 + 4);
            int ao = ((lo >>> 30) & 3) | (((hi >>> 30) & 3) << 2);
            if (ao > maxUpAo) maxUpAo = ao;
        }
        assertTrue(maxUpAo > 0, "Expected non-zero surface occlusion on recessed terrace floor");
    }

    @Test void mixedMeshKeepsFaceRangesBoundsAndWaterDepthAcrossScratchReuse() {
        var styles = new DistantStyleTable();
        int stone = styles.registerStyle("stone", solidStyle(0, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int water = styles.registerStyle("water", solidStyle(0, 0, DistantStyleTable.CLASS_WATER, 0));
        var scratch = new DistantMesher.Scratch();
        int[] raw = new int[BrickPos.VOLUME];
        raw[BrickPos.index(2, 3, 5)] = BrickPos.packVoxel(stone, 0, 0, 15, 0);
        raw[BrickPos.index(13, 9, 17)] = BrickPos.packVoxel(water, 0, 0, 15, 1);
        raw[BrickPos.index(14, 9, 17)] = BrickPos.packVoxel(water, 0, 0, 15, 3);
        var mesh = DistantMesher.mesh(0, DistantBrick.fromRaw(raw), null, styles, -64, 320, true, false, scratch);
        assertEquals(6, mesh.opaqueCount());
        assertEquals(10, mesh.translucentCount()); // The two water cells share one internal face.
        var buffer = ByteBuffer.wrap(mesh.bytes()).order(ByteOrder.nativeOrder());
        for (int face = 0; face < 6; ++face) assertEquals(face, buffer.getInt(16 + face * 4));
        assertEquals(mesh.opaqueCount(), buffer.getInt(40));
        assertEquals(mesh.opaqueCount() + mesh.translucentCount(), buffer.getInt(44));
        assertEquals(2 | (3 << 8) | (5 << 16), buffer.getInt(48));
        assertEquals(15 | (10 << 8) | (18 << 16), buffer.getInt(52));
        buffer.position(DistantMesher.HEADER_BYTES);
        for (int i = 0; buffer.hasRemaining(); ++i) {
            int lo = buffer.getInt(), hi = buffer.getInt();
            assertEquals(i < mesh.opaqueCount() ? stone : water, BrickPos.styleId(hi));
            if (i < mesh.opaqueCount()) continue;
            assertEquals((lo & 31) == 13 ? 1 : 3, (lo >>> 28) & 3);
            assertEquals(0, hi >>> 30, "Water depth leaked into the AO bits");
        }

        var solid = new DistantBrick(BrickPos.packVoxel(stone, 0, 0, 15, 0));
        var next = DistantMesher.mesh(0, solid, null, styles, -64, 320, true, false, scratch);
        var fresh = DistantMesher.mesh(0, solid, null, styles, -64, 320, true, false, new DistantMesher.Scratch());
        assertArrayEquals(fresh.bytes(), next.bytes());
    }

    @Test void editsInvalidateOnlyTouchedBrickFacesIncludingRemovalAndDownsampling() {
        var styles = new DistantStyleTable();
        int stone = styles.registerStyle("stone", solidStyle(0xFF808080, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int solid = BrickPos.packVoxel(stone, 0, 0, 0, 0);
        var brick = new DistantBrick();
        var parent = new DistantBrick();
        int[] oct = new int[4096];
        int east = DistantBrick.CHANGED | (1 << DistantMesher.FACE_EAST);
        oct[0x888] = solid;
        assertEquals(DistantBrick.CHANGED, brick.writeOctant(1, 0, 0, oct));
        oct[0x88f] = solid;
        assertEquals(east, brick.writeOctant(1, 0, 0, oct));
        assertEquals(east, parent.downsampleFromChild(1, 0, 0, brick, styles));
        brick.compactStorage();
        oct[0x88f] = 0;
        assertEquals(east, brick.writeOctant(1, 0, 0, oct));
        assertFalse(brick.isEmpty());
        assertEquals(east, parent.downsampleFromChild(1, 0, 0, brick, styles));
        oct[0] = solid;
        int corner = DistantBrick.CHANGED | (1 << DistantMesher.FACE_WEST)
                | (1 << DistantMesher.FACE_NORTH) | (1 << DistantMesher.FACE_DOWN);
        assertEquals(corner, brick.writeOctant(0, 0, 0, oct));
        oct[0] = BrickPos.packVoxel(stone, 0, 5, 0, 0);
        assertEquals(corner, brick.writeOctant(0, 0, 0, oct));
        assertEquals(0, brick.writeOctant(0, 0, 0, oct));
        var single = new DistantBrick();
        int opposite = DistantBrick.CHANGED | (1 << DistantMesher.FACE_EAST)
                | (1 << DistantMesher.FACE_SOUTH) | (1 << DistantMesher.FACE_UP);
        int[] last = new int[4096];
        last[4095] = solid;
        assertEquals(opposite, single.writeOctant(1, 1, 1, last));
        assertEquals(opposite, single.writeOctant(1, 1, 1, new int[4096]));
        assertTrue(single.isEmpty());
    }

    @Test void coarseBrickKeepsItsEdgeWhenTheAdjacentBrickSplits() {
        var styles = new DistantStyleTable();
        int stone = styles.registerStyle("stone", solidStyle(0xFF808080, 0, DistantStyleTable.CLASS_OPAQUE, 0));
        int solid = BrickPos.packVoxel(stone, 0, 0, 0, 0);
        int[] ground = new int[BrickPos.VOLUME];
        Arrays.fill(ground, BrickPos.packAir(0, 15));
        Arrays.fill(ground, 0, BrickPos.index(0, 1, 0), solid);
        var fine = DistantBrick.fromRaw(ground);
        var coarse = new DistantBrick();
        coarse.downsampleFromChild(0, 0, 0, fine, styles);
        var north = new DistantBrick();
        north.downsampleFromChild(0, 0, 1, fine, styles);
        assertEquals(0, BrickPos.styleId(fine.get(0, 1, 31)));
        assertEquals(stone, BrickPos.styleId(north.get(0, 0, 31)));

        var neighbors = new DistantBrick[6];
        var scratch = new DistantMesher.Scratch();
        for (int lod : List.of(0, 1)) {
            neighbors[DistantMesher.FACE_NORTH] = lod == 0 ? fine : north;
            var result = DistantMesher.mesh(BrickPos.pack(lod, 0, 0, 0), lod == 0 ? fine : coarse,
                    neighbors, styles, -64, 320, true, false, scratch);
            var buffer = ByteBuffer.wrap(result.bytes()).order(ByteOrder.nativeOrder());
            int first = buffer.getInt(16 + DistantMesher.FACE_NORTH * 4);
            int end = buffer.getInt(16 + DistantMesher.FACE_SOUTH * 4);
            assertEquals(lod == 0 ? 0 : 1, end - first);
        }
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

        int[] voxels = new int[BrickPos.VOLUME];
        for (int i = 0; i < voxels.length; ++i) {
            voxels[i] = (i % 7 == 0) ? BrickPos.packVoxel(stone, 1, 4, 15, 0) : BrickPos.packAir(0, 15);
        }
        long k1 = BrickPos.pack(0, 1, 0, 2);
        long k2 = BrickPos.pack(0, 2, 0, 2);
        var map = new Long2ObjectOpenHashMap<DistantBrick>();
        map.put(k1, DistantBrick.fromRaw(voxels));
        map.put(k2, new DistantBrick(BrickPos.packVoxel(stone, 0, 0, 0, 0)));
        storage.saveRegion(0, 0, 0, map);

        var reloaded = storage.loadRegion(0, 0, 0);
        assertEquals(2, reloaded.size());
        assertTrue(reloaded.get(k2).isUniform());
        assertEquals(BrickPos.packVoxel(stone, 0, 0, 0, 0), reloaded.get(k2).uniformVoxel());
        assertArrayEquals(voxels, reloaded.get(k1).rawOrNull());

        // A partial update must retain the older payload and keep the new payload aligned.
        long k3 = BrickPos.pack(0, 3, 0, 2);
        int[] next = voxels.clone();
        next[1] = next[0];
        map.clear();
        map.put(k3, DistantBrick.fromRaw(next));
        map.put(k2, null);
        storage.saveRegion(0, 0, 0, map);
        var merged = storage.loadRegion(0, 0, 0);
        assertFalse(merged.containsKey(k2));
        assertArrayEquals(voxels, merged.get(k1).rawOrNull());
        assertArrayEquals(next, merged.get(k3).rawOrNull());
    }

    @Test void trackerGuaranteesNoOverlapAndReadinessGating() {
        var existing = new LongOpenHashSet();
        var ready = new LongOpenHashSet();
        long root = BrickPos.pack(4, 0, 0, 0);
        existing.add(root);
        ready.add(root);
        // Populate complete subtree down to LOD 0 for octant 0 chain.
        long cur = root;
        for (int lod = 4; lod >= 1; --lod) {
            for (int oct = 0; oct < 8; ++oct) {
                long child = BrickPos.child(cur, oct);
                existing.add(child);
                ready.add(child);
            }
            cur = BrickPos.child(cur, 0);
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

        // Verify NO selected node is an ancestor of any other selected node.
        var selectedSet = new LongOpenHashSet(drawn);
        for (int i = 0; i < drawn.size(); ++i) {
            long k = drawn.getLong(i);
            long p = k;
            while (BrickPos.lod(p) < BrickPos.MAX_LOD) {
                p = BrickPos.parent(p);
                assertFalse(selectedSet.contains(p), "Overlap between descendant and ancestor");
            }
        }

        // If one LOD 0 sibling isn't ready, parent LOD 1 must remain drawn instead of leaving a hole.
        long sibling = BrickPos.child(BrickPos.parent(leafLod0), 1);
        ready.remove(sibling);
        LongArrayList gated = tracker.select(8.0, 8.0, 8.0, 2048f, DistantConfig.Detail.BALANCED, 514f, roots, res);
        assertTrue(gated.contains(BrickPos.parent(leafLod0)));
        assertFalse(gated.contains(leafLod0));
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
        assertEquals(514.13f, focalHalf, 1.0f);
        assertEquals(920.0f, focalDirect, 1.0f);
        assertTrue(DistantTracker.splitRadius(1, DistantConfig.Detail.BALANCED, focalHalf) > 175f);
        assertTrue(DistantTracker.splitRadius(1, DistantConfig.Detail.QUALITY, focalHalf)
                > DistantTracker.splitRadius(1, DistantConfig.Detail.BALANCED, focalHalf));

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

        // An interior brick is culled only when the covered sections match its height.
        var existing = new LongOpenHashSet();
        var ready = new LongOpenHashSet();
        long front = BrickPos.pack(0, 0, 0, -4);
        long behind = BrickPos.pack(0, 0, 0, 4);
        long interior = BrickPos.pack(0, 0, 0, 0);
        for (long leaf : new long[]{front, behind, interior}) {
            long cur = leaf;
            while (true) {
                existing.add(cur);
                ready.add(cur);
                if (BrickPos.lod(cur) == BrickPos.MAX_LOD) break;
                cur = BrickPos.parent(cur);
            }
        }
        var roots = new LongOpenHashSet();
        roots.add(BrickPos.pack(4, 0, 0, 0));
        roots.add(BrickPos.pack(4, 0, 0, -1));
        DistantTracker.Residency res = new DistantTracker.Residency() {
            @Override public boolean exists(long key) { return existing.contains(key); }
            @Override public boolean hasReadyMesh(long key) { return ready.contains(key); }
            @Override public boolean isEmpty(long key) { return false; }
        };
        LongArrayList culled = new DistantTracker().select(
                16.0, 16.0, 16.0, 2048f, DistantConfig.Detail.BALANCED, 514f, roots, res, frustum, wideMask);
        assertTrue(culled.contains(front));
        assertFalse(culled.contains(behind));
        assertTrue(culled.contains(interior));
        for (int z = -1; z <= 2; ++z) {
            for (int x = -1; x <= 2; ++x) {
                wide.add(SectionPos.asLong(x, 0, z));
                wide.add(SectionPos.asLong(x, 1, z));
            }
        }
        var covered = new DistantTracker().select(16, 16, 16, 2048f, DistantConfig.Detail.BALANCED, 514f,
                roots, res, frustum, DistantProjection.buildSectionMask(wide));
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
