package dev.nacre.distant;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Compiled, GPU-ready representation of a Minecraft 26.4 dimension's NoiseRouter,
 * BiomeSource R-Tree, and biome surface styles for Metal 4 compute evaluation.
 */
public final class SeedGenProgram {
    public static final int MODE_OVERWORLD = 0;
    public static final int MODE_NETHER = 1;
    public static final int MODE_END = 2;

    public static final int BIOME_FIXED = 0;
    public static final int BIOME_MULTI_NOISE = 1;
    public static final int BIOME_THE_END = 2;

    public static final int MAX_REGS = 128;
    public static final int NONE_REG = 0xFFFF;

    // Bytecode opcodes (must stay in sync with native/distant_gen.metal).
    public static final int OP_CONST = 0;
    public static final int OP_GRADIENT = 1;
    public static final int OP_DISTANCE = 2;
    public static final int OP_END_ISLAND = 3;
    public static final int OP_NOISE = 4;
    public static final int OP_UNARY = 5;
    public static final int OP_BINARY = 6;
    public static final int OP_CLAMP = 7;
    public static final int OP_LERP = 8;
    public static final int OP_POW = 9;
    public static final int OP_ROUND = 10;
    public static final int OP_RANGE_CHOICE = 11;
    public static final int OP_INTERVAL_SELECT = 12;
    public static final int OP_SPLINE = 13;
    public static final int OP_FIND_TOP_SURFACE = 14;
    public static final int OP_BLENDED_NOISE = 15;
    public static final int OP_PUSH_WARP = 16;
    public static final int OP_PUSH_SLICE = 17;
    public static final int OP_POP_COORD = 18;
    public static final int OP_COPY = 19;
    public static final int OP_SKIP = 20;

    // Unary ops (matching MC UnaryFunction.Type order).
    public static final int UNARY_ABS = 0;
    public static final int UNARY_SQUARE = 1;
    public static final int UNARY_CUBE = 2;
    public static final int UNARY_SQRT = 3;
    public static final int UNARY_HALF_NEGATIVE = 4;
    public static final int UNARY_QUARTER_NEGATIVE = 5;
    public static final int UNARY_RECIPROCAL = 6;
    public static final int UNARY_NEGATE = 7;
    public static final int UNARY_SQUEEZE = 8;
    public static final int UNARY_LOG = 9;
    public static final int UNARY_SIGN = 10;

    // Binary ops (matching MC BinaryFunction.Type order).
    public static final int BIN_ADD = 0;
    public static final int BIN_SUB = 1;
    public static final int BIN_MUL = 2;
    public static final int BIN_DIV = 3;
    public static final int BIN_MIN = 4;
    public static final int BIN_MAX = 5;

    // Biome surface flags.
    public static final int BIOME_FLAG_BADLANDS = 1;
    public static final int BIOME_FLAG_FREEZE_WATER = 2;

    public static final int MAX_LERPS = 8;
    public static final int FULL_HEADER_BYTES = 192;
    public static final int INSTR_BYTES = 16;
    public static final int PARAM_BYTES = 16;
    public static final int STACK_BYTES = 8;
    public static final int OCTAVE_BYTES = 32;
    public static final int SPLINE_NODE_BYTES = 16;
    public static final int SPLINE_POINT_BYTES = 16;
    public static final int RTREE_NODE_BYTES = 64;
    public static final int BIOME_STYLE_BYTES = 48;
    public static final int TREE_STYLE_BYTES = 16;
    public static final int TILE_JOB_BYTES = 32;
    public static final int TILE_OCTAVE_BYTES = 8;

    public record OctaveMeta(
            int permIndex,
            double freqXZ,
            double freqY,
            double offsetX,
            double offsetY,
            double offsetZ,
            float amplitude,
            float fudgeYScale,
            int flags) {
        public static final int FLAG_SIMPLEX = 1;
        public static final int FLAG_SMEARED = 2;
        public static final int FLAG_SHIFT_B = 4;
    }

    public record NoiseStackMeta(int firstOctave, int octaveCount) {}

    /**
     * How to run the part that depends on Y, which begins with the climate. Vanilla samples most of its density at the
     * corners of cells and interpolates it, so the corner instructions leave those values in lerpRegs, and the block
     * instructions turn the interpolated ones into the density of a single block.
     */
    public record DensityPlan(int startInstr, int climateCount, int cornerStart, int cornerCount, int blockStart, int blockCount,
                              int cellWidth, int cellHeight, int[] lerpRegs) {}

    public record SplineNode(int coordReg, int firstPoint, int pointCount, float constantValue) {}

    public record SplinePoint(float location, float derivative, int childNode, int pad) {}

    public record RTreeNode(
            float[] minP,
            float[] maxP,
            float offsetSq,
            int childStart,
            int childCount) {}

    public record BiomeStyle(
            int biomeId,
            int topStyle,
            int subStyle,
            int underwaterStyle,
            int cliffStyle,
            int snowStyle,
            int fluidStyle,
            int firstTree,
            int treeCount,
            int flags,
            float snowMinY) {}

    /** One kind of tree in a biome: how likely it stands in a square of 4x4 blocks, and how far it rises above the ground. */
    public record TreeStyle(int leafStyle, int logStyle, float chance, int rise, boolean conifer) {}

    public final int mode;
    public final int minY;
    public final int maxY;
    public final int seaLevel;
    public final boolean hasSky;
    public final int surfaceReg;
    public final int densityReg;
    public final int[] climateRegs;
    public final int biomeMode;
    public final int defaultSolidStyle;
    public final int defaultFluidStyle;
    public final int clayNoiseStack;
    public final DensityPlan density;

    public final int[] instructions;
    public final float[] params;
    public final float[] intervalThresholds;
    public final int[] intervalRegs;
    public final NoiseStackMeta[] noiseStacks;
    public final OctaveMeta[] octaves;
    public final byte[] permTables;
    public final SplineNode[] splineNodes;
    public final SplinePoint[] splinePoints;
    public final RTreeNode[] rtreeNodes;
    public final int rtreeRoot;
    public final BiomeStyle[] biomeStyles;
    public final TreeStyle[] treeStyles;
    public final int[] clayBands;

    public SeedGenProgram(
            int mode, int minY, int maxY, int seaLevel, boolean hasSky,
            int surfaceReg, int densityReg, int[] climateRegs,
            int biomeMode, int defaultSolidStyle, int defaultFluidStyle, int clayNoiseStack,
            DensityPlan density,
            int[] instructions, float[] params,
            float[] intervalThresholds, int[] intervalRegs,
            NoiseStackMeta[] noiseStacks, OctaveMeta[] octaves, byte[] permTables,
            SplineNode[] splineNodes, SplinePoint[] splinePoints,
            RTreeNode[] rtreeNodes, int rtreeRoot,
            BiomeStyle[] biomeStyles, TreeStyle[] treeStyles, int[] clayBands) {
        this.mode = mode;
        this.minY = minY;
        this.maxY = maxY;
        this.seaLevel = seaLevel;
        this.hasSky = hasSky;
        this.surfaceReg = surfaceReg;
        this.densityReg = densityReg;
        this.climateRegs = Arrays.copyOf(climateRegs, 6);
        this.biomeMode = biomeMode;
        this.defaultSolidStyle = defaultSolidStyle;
        this.defaultFluidStyle = defaultFluidStyle;
        this.clayNoiseStack = clayNoiseStack;
        this.density = density;
        this.instructions = instructions;
        this.params = params;
        this.intervalThresholds = intervalThresholds;
        this.intervalRegs = intervalRegs;
        this.noiseStacks = noiseStacks;
        this.octaves = octaves;
        this.permTables = permTables;
        this.splineNodes = splineNodes;
        this.splinePoints = splinePoints;
        this.rtreeNodes = rtreeNodes;
        this.rtreeRoot = rtreeRoot;
        this.biomeStyles = biomeStyles;
        this.treeStyles = treeStyles;
        this.clayBands = clayBands;
    }

    public int instructionCount() {
        return instructions.length / 4;
    }

    /**
     * Mirrors MC 26.4 GradientNoise.wrap(double) so octave wrapping matches Java bit-for-bit.
     */
    public static double wrapMc(double value) {
        return value - Math.floor(value / 33554432.0 + 0.5) * 33554432.0;
    }

    /**
     * Period-256 wrap in double precision for Perlin permutation table lookup (p[ix & 255]).
     */
    public static float wrap256(double value) {
        double wrapped = value - Math.floor(value * (1.0 / 256.0)) * 256.0;
        if (wrapped >= 256.0) wrapped -= 256.0;
        if (wrapped < 0.0) wrapped += 256.0;
        return (float) wrapped;
    }

    /**
     * Packs the static dimension program into a single self-contained native-order DirectByteBuffer
     * consumed by Metal 4 (native/game/distant_gen.hpp).
     */
    public ByteBuffer packProgramBuffer() {
        int instrCount = Math.max(1, instructionCount());
        int paramCount = Math.max(1, params.length / 4);
        int intervalCount = Math.max(1, intervalThresholds.length);
        int stackCount = Math.max(1, noiseStacks.length);
        int octaveCount = Math.max(1, octaves.length);
        int permBytes = Math.max(256, ((permTables.length + 15) / 16) * 16);
        int spNodeCount = Math.max(1, splineNodes.length);
        int spPointCount = Math.max(1, splinePoints.length);
        int rtCount = Math.max(1, rtreeNodes.length);
        int bioCount = Math.max(1, biomeStyles.length);
        int treeCount = Math.max(1, treeStyles.length);

        int totalBytes = FULL_HEADER_BYTES
                + instrCount * INSTR_BYTES
                + paramCount * PARAM_BYTES
                + intervalCount * 8
                + stackCount * STACK_BYTES
                + octaveCount * OCTAVE_BYTES
                + permBytes
                + spNodeCount * SPLINE_NODE_BYTES
                + spPointCount * SPLINE_POINT_BYTES
                + rtCount * RTREE_NODE_BYTES
                + bioCount * BIOME_STYLE_BYTES
                + treeCount * TREE_STYLE_BYTES
                + clayBands.length * Integer.BYTES;

        ByteBuffer buf = ByteBuffer.allocateDirect(totalBytes).order(ByteOrder.nativeOrder());

        // 192-byte SeedGenProgramHeader (48 uint32s).
        buf.putInt(mode);
        buf.putInt(minY);
        buf.putInt(maxY);
        buf.putInt(seaLevel);

        buf.putInt(hasSky ? 1 : 0);
        buf.putInt(surfaceReg);
        buf.putInt(densityReg);
        buf.putInt(biomeMode);

        for (int i = 0; i < 6; ++i) buf.putInt(climateRegs[i]);
        buf.putInt(defaultSolidStyle);
        buf.putInt(defaultFluidStyle);

        buf.putInt(clayNoiseStack);
        buf.putInt(density.startInstr());
        buf.putInt(density.climateCount());
        buf.putInt(clayBands.length);

        buf.putInt(paramCount);
        buf.putInt(intervalCount);
        buf.putInt(stackCount);
        buf.putInt(octaves.length);

        buf.putInt(permBytes);
        buf.putInt(spNodeCount);
        buf.putInt(spPointCount);
        buf.putInt(rtCount);

        buf.putInt(rtreeRoot);
        buf.putInt(bioCount);
        buf.putInt(instrCount);
        buf.putInt(octaveCount);

        buf.putInt(density.cornerStart());
        buf.putInt(density.cornerCount());
        buf.putInt(density.blockStart());
        buf.putInt(density.blockCount());

        buf.putInt(density.cellWidth());
        buf.putInt(density.cellHeight());
        buf.putInt(density.lerpRegs().length);
        buf.putInt(treeCount);

        for (int i = 0; i < MAX_LERPS; ++i) buf.putInt(i < density.lerpRegs().length ? density.lerpRegs()[i] : 0);

        // Instructions.
        if (instructions.length == 0) {
            buf.putInt(OP_CONST).putInt(0).putInt(0).putInt(0);
        } else {
            for (int word : instructions) buf.putInt(word);
        }

        // Params (float4).
        if (params.length == 0) {
            buf.putFloat(0f).putFloat(0f).putFloat(0f).putFloat(0f);
        } else {
            for (float f : params) buf.putFloat(f);
        }

        // Interval table (threshold float, reg uint).
        if (intervalThresholds.length == 0) {
            buf.putFloat(0f).putInt(0);
        } else {
            for (int i = 0; i < intervalThresholds.length; ++i) {
                buf.putFloat(intervalThresholds[i]).putInt(intervalRegs[i]);
            }
        }

        // Noise stacks.
        if (noiseStacks.length == 0) {
            buf.putInt(0).putInt(0);
        } else {
            for (NoiseStackMeta stack : noiseStacks) {
                buf.putInt(stack.firstOctave()).putInt(stack.octaveCount());
            }
        }

        // Octaves (32 bytes each).
        if (octaves.length == 0) {
            for (int i = 0; i < 8; ++i) buf.putInt(0);
        } else {
            for (OctaveMeta oct : octaves) {
                buf.putInt(oct.permIndex() * 256);
                buf.putFloat((float) oct.freqXZ());
                buf.putFloat((float) oct.freqY());
                buf.putFloat(oct.amplitude());
                buf.putFloat(oct.fudgeYScale());
                buf.putFloat(wrap256((oct.flags() & OctaveMeta.FLAG_SHIFT_B) != 0 ? oct.offsetZ() : oct.offsetY()));
                buf.putInt(oct.flags());
                buf.putInt(0);
            }
        }

        // Permutation tables (padded to 16 bytes).
        buf.put(permTables);
        for (int pad = permTables.length; pad < permBytes; ++pad) buf.put((byte) 0);

        // Spline nodes (16 bytes each).
        if (splineNodes.length == 0) {
            buf.putInt(NONE_REG).putInt(0).putInt(0).putFloat(0f);
        } else {
            for (SplineNode node : splineNodes) {
                buf.putInt(node.coordReg())
                        .putInt(node.firstPoint())
                        .putInt(node.pointCount())
                        .putFloat(node.constantValue());
            }
        }

        // Spline points (16 bytes each).
        if (splinePoints.length == 0) {
            buf.putFloat(0f).putFloat(0f).putInt(0).putInt(0);
        } else {
            for (SplinePoint pt : splinePoints) {
                buf.putFloat(pt.location())
                        .putFloat(pt.derivative())
                        .putInt(pt.childNode())
                        .putInt(pt.pad());
            }
        }

        // Biome R-Tree nodes (64 bytes each).
        if (rtreeNodes.length == 0) {
            for (int i = 0; i < 16; ++i) buf.putInt(0);
        } else {
            for (RTreeNode node : rtreeNodes) {
                for (int c = 0; c < 6; ++c) buf.putFloat(node.minP()[c]);
                for (int c = 0; c < 6; ++c) buf.putFloat(node.maxP()[c]);
                buf.putFloat(node.offsetSq());
                buf.putInt(node.childStart());
                buf.putInt(node.childCount());
                buf.putInt(0);
            }
        }

        // Biome surface styles (48 bytes each).
        if (biomeStyles.length == 0) {
            for (int i = 0; i < 12; ++i) buf.putInt(0);
        } else {
            for (BiomeStyle style : biomeStyles) {
                buf.putInt(style.biomeId());
                buf.putInt(style.topStyle());
                buf.putInt(style.subStyle());
                buf.putInt(style.underwaterStyle());
                buf.putInt(style.cliffStyle());
                buf.putInt(style.snowStyle());
                buf.putInt(style.fluidStyle());
                buf.putInt(style.firstTree());
                buf.putInt(style.treeCount());
                buf.putInt(style.flags());
                buf.putFloat(style.snowMinY());
                buf.putInt(0);
            }
        }

        // Trees (16 bytes each).
        if (treeStyles.length == 0) {
            for (int i = 0; i < 4; ++i) buf.putInt(0);
        } else {
            for (TreeStyle tree : treeStyles) {
                buf.putInt(tree.leafStyle());
                buf.putInt(tree.logStyle());
                buf.putFloat(tree.chance());
                buf.putInt(tree.rise() | (tree.conifer() ? 1 << 8 : 0));
            }
        }

        for (int style : clayBands) buf.putInt(style);

        buf.flip();
        return buf;
    }

    /**
     * Packs a batch of tile generation jobs along with double-precision period-256 wrapped
     * octave base coordinates for exact world-border evaluation on FP32 GPU hardware.
     */
    public void packBatch(long[] keys, int count, ByteBuffer jobsOut, ByteBuffer octavesOut) {
        jobsOut.clear();
        octavesOut.clear();
        int octaveCount = octaves.length;
        for (int i = 0; i < count; ++i) {
            long key = keys[i];
            int lod = TilePos.lod(key);
            int stride = TilePos.stride(lod);
            int originX = TilePos.x(key) * (TilePos.SIDE * stride);
            int originZ = TilePos.z(key) * (TilePos.SIDE * stride);

            // 32-byte SeedGenTileJob: key (8), originX (4), originZ (4), stride (4), lod (4), octaveBaseOffset (4), pad (4).
            jobsOut.putLong(key);
            jobsOut.putInt(originX);
            jobsOut.putInt(originZ);
            jobsOut.putInt(stride);
            jobsOut.putInt(lod);
            jobsOut.putInt(i * Math.max(1, octaveCount));
            jobsOut.putInt(0);

            if (octaveCount == 0) {
                octavesOut.putFloat(0f).putFloat(0f);
            } else {
                for (int o = 0; o < octaveCount; ++o) {
                    OctaveMeta oct = octaves[o];
                    float baseX, baseZ;
                    if ((oct.flags() & OctaveMeta.FLAG_SHIFT_B) != 0) {
                        // ShiftB evaluates noise at (z * 0.25, x * 0.25, 0)
                        baseX = wrap256(wrapMc(originZ * oct.freqXZ()) + oct.offsetX());
                        baseZ = wrap256(wrapMc(originX * oct.freqXZ()) + oct.offsetY());
                    } else {
                        baseX = wrap256(wrapMc(originX * oct.freqXZ()) + oct.offsetX());
                        baseZ = wrap256(wrapMc(originZ * oct.freqXZ()) + oct.offsetZ());
                    }
                    octavesOut.putFloat(baseX).putFloat(baseZ);
                }
            }
        }
        jobsOut.flip();
        octavesOut.flip();
    }

    public static native long runStandalone(
            String shaderPath,
            ByteBuffer program, int programBytes,
            ByteBuffer probeIn, int probeCount,
            ByteBuffer probeOct, int probeOctBytes,
            ByteBuffer probeOut,
            ByteBuffer tileJobs, int tileCount,
            ByteBuffer tileOctaves, int tileOctaveBytes,
            ByteBuffer tileResultsOut,
            ByteBuffer meshesOut, int meshesCap);
}
