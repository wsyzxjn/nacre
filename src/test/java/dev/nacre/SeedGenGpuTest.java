package dev.nacre;

import dev.nacre.distant.DistantTileMesher;
import dev.nacre.distant.SeedGenProgram;
import dev.nacre.distant.TilePos;
import dev.nacre.distant.SeedGenProgram.BiomeStyle;
import dev.nacre.distant.SeedGenProgram.NoiseStackMeta;
import dev.nacre.distant.SeedGenProgram.OctaveMeta;
import dev.nacre.distant.SeedGenProgram.RTreeNode;
import dev.nacre.distant.SeedGenProgram.SplineNode;
import dev.nacre.distant.SeedGenProgram.SplinePoint;
import dev.nacre.metal.MetalTestSupport;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.util.CubicSpline;
import net.minecraft.util.BoundedFloatFunction;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Real Apple Silicon Metal 4 GPU compute validation for Nacre SeedGen:
 * verifies Perlin / SmearedPerlin / CubicSpline / 6D R-Tree parity against MC 26.4 Java
 * (including at world-border coordinates X = 29,999,000), and validates GPU mesh output
 * and throughput across Overworld, Nether, and End modes.
 */
class SeedGenGpuTest {
    private static String shaderSource;

    @BeforeAll
    static void loadNative() {
        shaderSource = MetalTestSupport.requireWorldShader();
    }

    @Test
    void gpuNoiseSplineRTreeParityIncludingWorldBorder() {
        // Build real MC 26.4 PerlinNoise and SmearedPerlinNoise instances.
        PerlinNoise perlin = new PerlinNoise(new LegacyRandomSource(424242L));
        SmearedPerlinNoise smeared = new SmearedPerlinNoise(new LegacyRandomSource(987654L), 0.125);
        double freqXZ = 1.0 / 64.0;
        double freqY = 1.0 / 32.0;
        float amp = 1.0f;

        byte[] perms = new byte[512];
        System.arraycopy(perlin.perms, 0, perms, 0, 256);
        System.arraycopy(smeared.perms, 0, perms, 256, 256);

        OctaveMeta[] octaves = {
                new OctaveMeta(0, freqXZ, freqY, perlin.offsetX, perlin.offsetY, perlin.offsetZ, amp, 0f, 0),
                new OctaveMeta(1, freqXZ * 2.0, freqY, smeared.offsetX, smeared.offsetY, smeared.offsetZ, 0.5f, 0.125f, OctaveMeta.FLAG_SMEARED)
        };
        NoiseStackMeta[] stacks = {
                new NoiseStackMeta(0, 1),
                new NoiseStackMeta(1, 1)
        };

        // Build a CubicSpline mapping Perlin noise [-1, 0, 1] -> [50, 72, 130] with derivatives [10, 40, 20].
        SplineNode[] spNodes = {
                new SplineNode(SeedGenProgram.NONE_REG, 0, 0, 50f),
                new SplineNode(SeedGenProgram.NONE_REG, 0, 0, 72f),
                new SplineNode(SeedGenProgram.NONE_REG, 0, 0, 130f),
                new SplineNode(0, 0, 3, 0f) // root: reads reg 0
        };
        SplinePoint[] spPoints = {
                new SplinePoint(-1.0f, 10f, 0, 0),
                new SplinePoint(0.0f, 40f, 1, 0),
                new SplinePoint(1.0f, 20f, 2, 0)
        };
        var mcSpline = CubicSpline.<BoundedFloatFunction<Float>>builder(BoundedFloatFunction.IDENTITY)
                .addPoint(-1.0f, 50f, 10f)
                .addPoint(0.0f, 72f, 40f)
                .addPoint(1.0f, 130f, 20f)
                .build();

        // Instructions:
        // Phase 0 (2D):
        //   r0 = NOISE(stack 0)          -> climate[0] (temperature) & spline input
        //   r1 = SPLINE(root 3)          -> surfaceReg
        // Phase 1 (3D):
        //   r2 = NOISE(stack 1)          -> smeared Perlin
        //   r3 = GRADIENT(Y: 0..128 -> 1..-1)
        //   r4 = ADD(r2, r3)             -> densityReg
        int[] instrs = {
                // r0 = OP_NOISE stack 0, param 0
                SeedGenProgram.OP_NOISE | (0 << 16), 0, 0, 0xFFFFFF,
                // r1 = OP_SPLINE root 3
                SeedGenProgram.OP_SPLINE | (1 << 16), 3, 0, 0,
                // r2 = OP_NOISE stack 1, param 1
                SeedGenProgram.OP_NOISE | (2 << 16), 1, 1, 0xFFFFFF,
                // r3 = OP_GRADIENT axis Y (1), clamped (0), param 2
                SeedGenProgram.OP_GRADIENT | (3 << 16), 1, 2, 0,
                // r4 = OP_BINARY ADD(r2, r3)
                SeedGenProgram.OP_BINARY | (4 << 16), SeedGenProgram.BIN_ADD, 2 | (3 << 16), 0
        };
        float[] params = {
                (float) freqXZ, (float) freqY, 1.0f, 0f,
                (float) (freqXZ * 2.0), (float) freqY, 1.0f, 0f,
                0f, 128f, 1f, -1f
        };

        // Two biomes in 6D R-Tree: biome 0 for temp < 0, biome 1 for temp >= 0.
        RTreeNode[] rtree = {
                new RTreeNode(new float[]{-1f, -1f, -1f, -1f, -1f, -1f}, new float[]{-0.001f, 1f, 1f, 1f, 1f, 1f}, 0f, 0, 0),
                new RTreeNode(new float[]{0.001f, -1f, -1f, -1f, -1f, -1f}, new float[]{1f, 1f, 1f, 1f, 1f, 1f}, 0f, 1, 0),
                new RTreeNode(new float[]{-1f, -1f, -1f, -1f, -1f, -1f}, new float[]{1f, 1f, 1f, 1f, 1f, 1f}, 0f, 0, 2)
        };
        BiomeStyle[] biomes = {
                new BiomeStyle(0, 10, 11, 12, 13, 14, 20, 0, 1, 0, 110f),
                new BiomeStyle(1, 40, 41, 42, 43, 44, 20, 0, 0, 0, 9999f)
        };
        SeedGenProgram.TreeStyle[] trees = { new SeedGenProgram.TreeStyle(30, 31, 0.45f, 6, false) };

        SeedGenProgram program = new SeedGenProgram(
                SeedGenProgram.MODE_OVERWORLD, -64, 320, 63, true,
                1, 4, new int[]{0, SeedGenProgram.NONE_REG, SeedGenProgram.NONE_REG,
                        SeedGenProgram.NONE_REG, SeedGenProgram.NONE_REG, SeedGenProgram.NONE_REG},
                SeedGenProgram.BIOME_MULTI_NOISE, 13, 20, SeedGenProgram.NONE_REG,
                new SeedGenProgram.DensityPlan(2, 0, 2, 3, 5, 0, 4, 8, new int[]{4}),
                instrs, params, new float[0], new int[0],
                stacks, octaves, perms,
                spNodes, spPoints,
                rtree, 2, biomes, trees, new int[0]);

        // Probe points from spawn all the way to the MC world border (±29,999,000)!
        int[][] points = {
                {0, 64, 0},
                {1234, 48, -5678},
                {-81920, 96, 40960},
                {29_999_000, 72, -29_998_500},
                {-29_990_123, 32, 29_991_456}
        };

        ByteBuffer progBuf = program.packProgramBuffer();
        ByteBuffer probeIn = ByteBuffer.allocateDirect(points.length * 16).order(ByteOrder.nativeOrder());
        ByteBuffer probeOct = ByteBuffer.allocateDirect(points.length * octaves.length * 8).order(ByteOrder.nativeOrder());
        ByteBuffer probeOut = ByteBuffer.allocateDirect(points.length * 48).order(ByteOrder.nativeOrder());
        for (int i = 0; i < points.length; ++i) {
            int wx = points[i][0], wy = points[i][1], wz = points[i][2];
            probeIn.putInt(wx).putInt(wy).putInt(wz).putInt(i * octaves.length);
            for (OctaveMeta oct : octaves) {
                float bx = SeedGenProgram.wrap256(SeedGenProgram.wrapMc(wx * oct.freqXZ()) + oct.offsetX());
                float bz = SeedGenProgram.wrap256(SeedGenProgram.wrapMc(wz * oct.freqXZ()) + oct.offsetZ());
                probeOct.putFloat(bx).putFloat(bz);
            }
        }
        probeIn.flip();
        probeOct.flip();

        // Also dispatch 32 full 2D column tiles (LOD 0..8) to verify GPU meshing & measure real throughput!
        int tileCount = 32;
        long[] keys = new long[tileCount];
        for (int i = 0; i < tileCount; ++i) {
            int lod = i % TilePos.LOD_COUNT;
            int bx = (i / 8) - 2;
            int bz = (i % 4) - 2;
            keys[i] = TilePos.pack(lod, bx, bz);
        }
        ByteBuffer jobsBuf = ByteBuffer.allocateDirect(tileCount * SeedGenProgram.TILE_JOB_BYTES).order(ByteOrder.nativeOrder());
        ByteBuffer tileOctBuf = ByteBuffer.allocateDirect(tileCount * octaves.length * 8).order(ByteOrder.nativeOrder());
        program.packBatch(keys, tileCount, jobsBuf, tileOctBuf);
        ByteBuffer resBuf = ByteBuffer.allocateDirect(tileCount * 24).order(ByteOrder.nativeOrder());
        int meshStride = DistantTileMesher.PREFIX_BYTES + 16384 * DistantTileMesher.QUAD_BYTES;
        ByteBuffer meshes = ByteBuffer.allocateDirect(tileCount * meshStride).order(ByteOrder.nativeOrder());

        long elapsedNs = SeedGenProgram.runStandalone(
                shaderSource,
                progBuf, progBuf.remaining(),
                probeIn, points.length,
                probeOct, probeOct.remaining(),
                probeOut,
                jobsBuf, tileCount,
                tileOctBuf, tileOctBuf.remaining(),
                resBuf,
                meshes, meshes.capacity());

        // Verify numerical parity vs MC 26.4 Java at every point including ±29,999,000 world border!
        for (int i = 0; i < points.length; ++i) {
            int wx = points[i][0], wy = points[i][1], wz = points[i][2];
            int base = i * 48;
            float gpuSurface = probeOut.getFloat(base);
            float gpuDensity = probeOut.getFloat(base + 4);
            float gpuTemp = probeOut.getFloat(base + 8);
            int gpuBiomeIdx = probeOut.getInt(base + 32);

            float expectedTemp = perlin.get(wx * freqXZ, wy * freqY, wz * freqXZ);
            float expectedSurface = CubicSpline.sample(mcSpline, expectedTemp);
            float expectedSmeared = smeared.get(wx * (freqXZ * 2.0), wy * freqY, wz * (freqXZ * 2.0)) * 0.5f;
            float expectedGrad = 1f - 2f * Math.max(0f, Math.min(1f, wy / 128f));
            float expectedDensity = expectedSmeared + expectedGrad;
            int expectedBiome = expectedTemp < 0f ? 0 : 1;

            assertEquals(expectedTemp, gpuTemp, 1e-4f, "Perlin parity failed at (" + wx + "," + wz + ")");
            assertEquals(expectedSurface, gpuSurface, 1e-2f, "CubicSpline parity failed at (" + wx + "," + wz + ")");
            assertEquals(expectedDensity, gpuDensity, 1e-4f, "SmearedPerlin+Gradient parity failed at (" + wx + "," + wy + "," + wz + ")");
            assertEquals(expectedBiome, gpuBiomeIdx, "6D R-Tree biome mismatch at (" + wx + "," + wz + ")");
        }

        // Verify GPU-generated 2D tile mesh structure across all 32 tiles.
        int totalOpaque = 0;
        int totalWater = 0;
        for (int i = 0; i < tileCount; ++i) {
            int off = i * 24;
            assertEquals(keys[i], resBuf.getLong(off));
            int opaque = resBuf.getInt(off + 8);
            int water = resBuf.getInt(off + 12);
            int totalBytes = resBuf.getInt(off + 16);
            if (opaque + water > 0) {
                assertEquals(DistantTileMesher.PREFIX_BYTES + (opaque + water) * DistantTileMesher.QUAD_BYTES, totalBytes);
            }
            totalOpaque += opaque;
            totalWater += water;
        }
        assertTrue(totalOpaque > 0, "Expected non-zero opaque terrain quads from GPU SeedGen");
        assertTrue(totalWater > 0, "Expected non-zero ocean water quads from GPU SeedGen");

        // Each SIMD group writes contiguous ranges in face order. Check the bounds against all lanes' quads.
        for (int i = 0; i < tileCount; ++i) {
            int opaque = resBuf.getInt(i * 24 + 8), water = resBuf.getInt(i * 24 + 12);
            if (opaque + water == 0) continue;
            var mesh = meshes.slice(i * meshStride, meshStride).order(ByteOrder.nativeOrder());
            int lod = TilePos.lod(keys[i]);
            assertEquals(TilePos.x(keys[i]) * TilePos.tileBlocks(lod), mesh.getInt(0));
            assertEquals(TilePos.z(keys[i]) * TilePos.tileBlocks(lod), mesh.getInt(4));
            assertEquals(TilePos.stride(lod), mesh.getFloat(8), 1e-6f);
            assertEquals(0, mesh.getInt(20));
            assertEquals(opaque, mesh.getInt(44));
            assertEquals(opaque + water, mesh.getInt(48));
            int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
            for (int f = 0; f <= 6; ++f) {
                int begin = mesh.getInt(20 + f * 4), end = mesh.getInt(24 + f * 4);
                assertTrue(begin <= end && end <= opaque + water);
                for (int j = begin; j < end; ++j) {
                    int pos = DistantTileMesher.PREFIX_BYTES + j * DistantTileMesher.QUAD_BYTES;
                    int lo = mesh.getInt(pos), hi = mesh.getInt(pos + 4);
                    int face = lo >>> 22 & 7;
                    assertEquals(f == 6 ? DistantTileMesher.FACE_UP : f, face);
                    assertNotEquals(0, hi >>> 5 & TilePos.STYLE_MASK);
                    int y = TilePos.decodeWorldY(lo >>> 10);
                    minY = Math.min(minY, y);
                    maxY = Math.max(maxY, y + (face <= 1 ? 1 : (hi & 31) + 1));
                }
            }
            assertTrue(minY >= -64 && maxY <= 320 && minY < maxY);
            assertEquals(minY, mesh.getInt(12));
            assertEquals(maxY, mesh.getInt(16));
        }

        double ms = elapsedNs / 1_000_000.0;
        System.err.printf("NACRE_SEEDGEN_GPU_TEST tiles=%d opaque=%d water=%d elapsed=%.2fms throughput=%.0f tiles/s%n",
                tileCount, totalOpaque, totalWater, ms, tileCount / (elapsedNs / 1e9));
    }

    @Test
    void gpuNetherAndEnd3dModesEmitValidMeshes() {
        PerlinNoise noise = new PerlinNoise(new LegacyRandomSource(1337L));
        byte[] perms = new byte[256];
        System.arraycopy(noise.perms, 0, perms, 0, 256);
        OctaveMeta[] octaves = {
                new OctaveMeta(0, 1.0 / 32.0, 1.0 / 32.0, noise.offsetX, noise.offsetY, noise.offsetZ, 1.0f, 0f, 0)
        };
        NoiseStackMeta[] stacks = { new NoiseStackMeta(0, 1) };
        // Simple 3D density: Perlin + 0.15 so both Nether ceiling/floor and End islands appear.
        int[] instrs = {
                SeedGenProgram.OP_NOISE | (0 << 16), 0, 0, 0xFFFFFF,
                SeedGenProgram.OP_CONST | (1 << 16), Float.floatToRawIntBits(0.15f), 0, 0,
                SeedGenProgram.OP_BINARY | (2 << 16), SeedGenProgram.BIN_ADD, 0 | (1 << 16), 0
        };
        float[] params = { 1.0f / 32.0f, 1.0f / 32.0f, 1.0f, 0f };
        BiomeStyle[] biomes = { new BiomeStyle(0, 5, 5, 5, 5, 5, 6, 0, 0, 0, 9999f) };

        for (int mode : new int[]{ SeedGenProgram.MODE_NETHER, SeedGenProgram.MODE_END }) {
            SeedGenProgram prog = new SeedGenProgram(
                    mode, 0, 128, 32, mode == SeedGenProgram.MODE_END,
                    SeedGenProgram.NONE_REG, 2,
                    new int[]{ SeedGenProgram.NONE_REG, SeedGenProgram.NONE_REG, SeedGenProgram.NONE_REG,
                            SeedGenProgram.NONE_REG, SeedGenProgram.NONE_REG, SeedGenProgram.NONE_REG },
                    SeedGenProgram.BIOME_FIXED, 5, mode == SeedGenProgram.MODE_NETHER ? 6 : 0, SeedGenProgram.NONE_REG,
                    new SeedGenProgram.DensityPlan(0, 0, 0, 3, 3, 0, 4, 8, new int[]{2}),
                    instrs, params, new float[0], new int[0],
                    stacks, octaves, perms,
                    new SplineNode[0], new SplinePoint[0],
                    new RTreeNode[0], 0, biomes, new SeedGenProgram.TreeStyle[0], new int[0]);

            long[] keys = { TilePos.pack(2, 0, 0), TilePos.pack(2, 1, 0) };
            ByteBuffer progBuf = prog.packProgramBuffer();
            ByteBuffer jobsBuf = ByteBuffer.allocateDirect(keys.length * 32).order(ByteOrder.nativeOrder());
            ByteBuffer octBuf = ByteBuffer.allocateDirect(keys.length * 8).order(ByteOrder.nativeOrder());
            prog.packBatch(keys, keys.length, jobsBuf, octBuf);
            ByteBuffer resBuf = ByteBuffer.allocateDirect(keys.length * 24).order(ByteOrder.nativeOrder());

            SeedGenProgram.runStandalone(
                    shaderSource, progBuf, progBuf.remaining(),
                    null, 0, null, 0, null,
                    jobsBuf, keys.length, octBuf, octBuf.remaining(),
                    resBuf, null, 0);

            int opaque = resBuf.getInt(8) + resBuf.getInt(24 + 8);
            int water = resBuf.getInt(12) + resBuf.getInt(24 + 12);
            assertTrue(opaque > 0, "Mode " + mode + " must emit opaque 3D terrain quads");
            if (mode == SeedGenProgram.MODE_NETHER) {
                assertTrue(water > 0, "Nether mode must emit lava sea quads");
            } else {
                assertEquals(0, water, "End mode must not emit fluid quads");
            }
        }
    }

    @Test
    void realMc264OverworldRouterAndRTreeGpuParity() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var lookup = VanillaRegistries.createWorldLookup();
        var noises = lookup.lookupOrThrow(Registries.NOISE);
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var biomeParamHolder = lookup.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD);
        MultiNoiseBiomeSource biomeSource = MultiNoiseBiomeSource.createFromPreset(biomeParamHolder);
        long seed = 123456789L;
        RandomState randomState = RandomState.createForTesting(noises, seed, settings);

        SeedGenProgram program = SeedGenCompiler.compileForTesting(
                "minecraft:overworld", settings, biomeSource, randomState,
                SeedGenProgram.MODE_OVERWORLD, -64, 320, true);
        assertNotNull(program, "Real MC 26.4 Overworld NoiseRouter must compile to Metal 4 GPU IR");
        assertTrue(program.octaves.length < 400,
                "Deduplicated Overworld octaves should be compact, got " + program.octaves.length);

        int[][] coords = {
                {0, 64, 0},
                {128, 72, -256},
                {-512, 80, 1024},
                {2048, 64, 2048},
                {-4096, 96, -3072},
                {10000, 64, -10000},
                {50000, 70, 50000},
                {1000000, 64, -1000000}
        };

        ByteBuffer progBuf = program.packProgramBuffer();
        ByteBuffer probeIn = ByteBuffer.allocateDirect(coords.length * 16).order(ByteOrder.nativeOrder());
        ByteBuffer probeOct = ByteBuffer.allocateDirect(coords.length * program.octaves.length * 8).order(ByteOrder.nativeOrder());
        ByteBuffer probeOut = ByteBuffer.allocateDirect(coords.length * 48).order(ByteOrder.nativeOrder());
        for (int i = 0; i < coords.length; ++i) {
            int wx = coords[i][0], wy = coords[i][1], wz = coords[i][2];
            probeIn.putInt(wx).putInt(wy).putInt(wz).putInt(i * program.octaves.length);
            for (OctaveMeta oct : program.octaves) {
                float bx, bz;
                if ((oct.flags() & OctaveMeta.FLAG_SHIFT_B) != 0) {
                    bx = SeedGenProgram.wrap256(SeedGenProgram.wrapMc(wz * oct.freqXZ()) + oct.offsetX());
                    bz = SeedGenProgram.wrap256(SeedGenProgram.wrapMc(wx * oct.freqXZ()) + oct.offsetY());
                } else {
                    bx = SeedGenProgram.wrap256(SeedGenProgram.wrapMc(wx * oct.freqXZ()) + oct.offsetX());
                    bz = SeedGenProgram.wrap256(SeedGenProgram.wrapMc(wz * oct.freqXZ()) + oct.offsetZ());
                }
                probeOct.putFloat(bx).putFloat(bz);
            }
        }
        probeIn.flip();
        probeOct.flip();

        // Benchmark 16 real Overworld 2D column tiles (LOD 0..7) on Metal 4 GPU!
        int tileCount = 16;
        long[] keys = new long[tileCount];
        for (int i = 0; i < 16; ++i) {
            keys[i] = TilePos.pack(i & 7, (i / 4) - 2, (i % 4) - 2);
        }
        ByteBuffer jobsBuf = ByteBuffer.allocateDirect(tileCount * SeedGenProgram.TILE_JOB_BYTES).order(ByteOrder.nativeOrder());
        ByteBuffer tileOctBuf = ByteBuffer.allocateDirect(tileCount * program.octaves.length * 8).order(ByteOrder.nativeOrder());
        program.packBatch(keys, tileCount, jobsBuf, tileOctBuf);
        ByteBuffer resBuf = ByteBuffer.allocateDirect(tileCount * 24).order(ByteOrder.nativeOrder());

        long elapsedNs = SeedGenProgram.runStandalone(
                shaderSource,
                progBuf, progBuf.remaining(),
                probeIn, coords.length,
                probeOct, probeOct.remaining(),
                probeOut,
                jobsBuf, tileCount,
                tileOctBuf, tileOctBuf.remaining(),
                resBuf, null, 0);

        NoiseRouter router = settings.noiseRouter();
        var samplers = randomState.samplersWithContext(SamplerContext.EMPTY_UNCACHED);
        var climateSampler = router.createClimateSampler(samplers);
        var surfSampler = samplers.get(router.chunkSurfaceLevel());

        for (int i = 0; i < coords.length; ++i) {
            int wx = coords[i][0], wy = coords[i][1], wz = coords[i][2];
            int base = i * 48;
            float gpuSurface = probeOut.getFloat(base);
            float gpuDensity = probeOut.getFloat(base + 4);
            float gpuTemp = probeOut.getFloat(base + 8);
            float gpuVeg = probeOut.getFloat(base + 12);
            float gpuCont = probeOut.getFloat(base + 16);
            float gpuEros = probeOut.getFloat(base + 20);
            float gpuDepth = probeOut.getFloat(base + 24);
            float gpuRidge = probeOut.getFloat(base + 28);

            float mcSurface = surfSampler.sampleValue(wx, 0, wz);
            float mcDensity = samplers.sampleValue(router.finalDensity(), wx, wy, wz);
            float mcTemp = samplers.sampleValue(router.temperature(), wx, wy, wz);
            float mcVeg = samplers.sampleValue(router.vegetation(), wx, wy, wz);
            float mcCont = samplers.sampleValue(router.continents(), wx, wy, wz);
            float mcEros = samplers.sampleValue(router.erosion(), wx, wy, wz);
            float mcDepth = samplers.sampleValue(router.depth(), wx, wy, wz);
            float mcRidge = samplers.sampleValue(router.ridges(), wx, wy, wz);

            System.err.printf("OVERWORLD_PARITY (%d,%d,%d): surf gpu=%.1f mc=%.1f density gpu=%.4f mc=%.4f | T=%.3f/%.3f V=%.3f/%.3f C=%.3f/%.3f E=%.3f/%.3f D=%.3f/%.3f R=%.3f/%.3f%n",
                    wx, wy, wz, gpuSurface, mcSurface, gpuDensity, mcDensity,
                    gpuTemp, mcTemp, gpuVeg, mcVeg, gpuCont, mcCont, gpuEros, mcEros, gpuDepth, mcDepth, gpuRidge, mcRidge);

            assertEquals(mcTemp, gpuTemp, 0.001f, "Temperature mismatch at " + wx + "," + wz);
            assertEquals(mcVeg, gpuVeg, 0.001f, "Vegetation mismatch at " + wx + "," + wz);
            assertEquals(mcCont, gpuCont, 0.001f, "Continents mismatch at " + wx + "," + wz);
            assertEquals(mcEros, gpuEros, 0.001f, "Erosion mismatch at " + wx + "," + wz);
            assertEquals(mcRidge, gpuRidge, 0.001f, "Ridges mismatch at " + wx + "," + wz);
            assertEquals(mcDepth, gpuDepth, 0.002f, "Depth mismatch at " + wx + "," + wy + "," + wz);
            assertEquals(mcSurface, gpuSurface, 0.01f, "Surface height mismatch at " + wx + "," + wz);
            assertEquals(mcDensity, gpuDensity, 0.002f, "Density mismatch at " + wx + "," + wy + "," + wz);
        }

        int totalQuads = 0;
        for (int i = 0; i < tileCount; ++i) {
            totalQuads += resBuf.getInt(i * 24 + 8) + resBuf.getInt(i * 24 + 12);
        }
        assertTrue(totalQuads > 0, "Real Overworld tiles must emit terrain geometry");

        System.err.printf("NACRE_REAL_OVERWORLD_GPU instrs=%d octaves=%d tiles=%d quads=%d elapsed=%.2fms (%.0f tiles/s)%n",
                program.instructionCount(), program.octaves.length, tileCount, totalQuads,
                elapsedNs / 1_000_000.0, tileCount / (elapsedNs / 1e9));
    }
}
