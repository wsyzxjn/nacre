package dev.nacre;

import com.mojang.datafixers.util.Pair;
import com.mojang.logging.LogUtils;
import dev.nacre.distant.SeedGenProgram;
import dev.nacre.distant.SeedGenProgram.BiomeStyle;
import dev.nacre.distant.SeedGenProgram.NoiseStackMeta;
import dev.nacre.distant.SeedGenProgram.OctaveMeta;
import dev.nacre.distant.SeedGenProgram.RTreeNode;
import dev.nacre.distant.SeedGenProgram.SplineNode;
import dev.nacre.distant.SeedGenProgram.SplinePoint;
import dev.nacre.distant.SeedGenProgram.TreeStyle;
import dev.nacre.distant.TilePos;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.floats.FloatList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.CubicSpline;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.TheEndBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.DistanceToPointFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.EndIslandFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.ShiftNoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.SimpleDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BlendDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.DomainWarpFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.FindTopSurfaceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.IntervalSelectFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.PowFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RoundFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.upscale.UpscaleFunction;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.GradientNoise;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.slf4j.Logger;

/**
 * Compiles a Minecraft 26.4 NoiseBasedChunkGenerator into a GPU-executable SeedGenProgram
 * for Metal 4 compute evaluation. Returns null if the generator uses unsupported custom Java nodes,
 * allowing DistantSession to fall back seamlessly to SeedGenCpu.
 */
final class SeedGenCompiler {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int RTREE_BRANCH = 6;
    // The sizes of the stacks in native/distant_gen.metal.
    private static final int MAX_SPLINE_DEPTH = 10;
    private static final int MAX_COORD_DEPTH = 4;

    /** Creates the noises of a world just like the density functions of the game do. */
    private final DensityFunction.CompileContext context;
    private final VerticalAnchor.Context anchorCtx;
    private final IntArrayList instrs = new IntArrayList(512);
    private final FloatArrayList params = new FloatArrayList(256);
    private final FloatArrayList intervalThresholds = new FloatArrayList(64);
    private final IntArrayList intervalRegs = new IntArrayList(64);
    private final List<NoiseStackMeta> noiseStacks = new ArrayList<>();
    private final List<OctaveMeta> octaves = new ArrayList<>();
    private final ByteArrayOutputStream permBytes = new ByteArrayOutputStream(16384);
    private final Map<byte[], Integer> permDedup = new IdentityHashMap<>();
    private final Map<StackKey, Integer> stackDedup = new HashMap<>();
    private final List<SplineNode> splineNodes = new ArrayList<>();
    private final List<SplinePoint> splinePoints = new ArrayList<>();
    private final Map<DensityFunction, Integer> cse2d = new HashMap<>();
    private final Map<DensityFunction, Integer> cse3d = new HashMap<>();
    private final Map<Integer, int[]> wideRegs = new HashMap<>();
    private int nextReg;
    private int phase; // 0 = 2D column phase, 1 = 3D / Y-dependent phase
    private int coordDepth;
    private int splineDepth;
    private boolean inYLoop;
    // The interpolated parts of the density, each with the register that holds it, while the rest is compiled.
    private final Map<UpscaleFunction, Integer> lerps = new LinkedHashMap<>();
    private boolean splitLerps;
    private UpscaleFunction cell;
    private boolean failed;
    private String failReason;

    /** Places that are looked at to find out how a biome looks as a rule. */
    private static final int SAMPLES = 16;
    private static final int SAMPLE_X = 1021;
    private static final int SAMPLE_Z = -733;

    private record StackKey(Noise noise, long xzBits, long yBits, boolean shiftB) {}

    private SeedGenCompiler(RandomState randomState) {
        context = randomState.densityFunctionCompiler.context;
        anchorCtx = context.verticalAnchors();
    }

    static SeedGenProgram compile(ServerLevel serverLevel, DistantAppearance appearance) {
        ChunkGenerator generator = serverLevel.getChunkSource().getGenerator();
        if (!(generator instanceof NoiseBasedChunkGenerator nbcg)) return null;
        RandomState randomState = serverLevel.getChunkSource().randomState();
        NoiseGeneratorSettings settings = nbcg.generatorSettings().value();
        NoiseRouter router = settings.noiseRouter();
        BiomeSource biomeSource = nbcg.getBiomeSource();

        int minY = Math.max(serverLevel.getMinY(), settings.noiseSettings().minY());
        int maxY = Math.min(serverLevel.getMinY() + serverLevel.getHeight(),
                settings.noiseSettings().minY() + settings.noiseSettings().height());
        return compileInternal(serverLevel.dimension().identifier().toString(), settings, router, biomeSource,
                randomState, appearance, modeOf(serverLevel), minY, maxY, serverLevel.dimensionType().hasSkyLight());
    }

    static int modeOf(ServerLevel level) {
        DimensionType type = level.dimensionType();
        if (level.dimension() == Level.NETHER || !type.hasSkyLight() && type.skybox() == DimensionType.Skybox.NONE) return SeedGenProgram.MODE_NETHER;
        if (level.dimension() == Level.END || type.skybox() == DimensionType.Skybox.END) return SeedGenProgram.MODE_END;
        return SeedGenProgram.MODE_OVERWORLD;
    }

    /** What the ground is made of where the material rules do not say anything else. */
    static BlockState solidOf(int mode) {
        return (mode == SeedGenProgram.MODE_NETHER ? Blocks.NETHERRACK : mode == SeedGenProgram.MODE_END ? Blocks.END_STONE : Blocks.STONE)
                .defaultBlockState();
    }

    /**
     * Package-private test hook allowing JUnit GPU parity tests to compile real MC 26.4
     * NoiseGeneratorSettings / NoiseRouter / MultiNoiseBiomeSource without a live client window.
     */
    static SeedGenProgram compileForTesting(String label, NoiseGeneratorSettings settings,
                                            BiomeSource biomeSource, RandomState randomState,
                                            int mode, int minY, int maxY, boolean hasSky) {
        return compileInternal(label, settings, settings.noiseRouter(), biomeSource,
                randomState, null, mode, minY, maxY, hasSky);
    }

    private static SeedGenProgram compileInternal(String dimLabel, NoiseGeneratorSettings settings,
                                                  NoiseRouter router, BiomeSource biomeSource,
                                                  RandomState randomState, DistantAppearance appearance,
                                                  int mode, int minY, int maxY, boolean hasSky) {
        int seaLevel = settings.seaLevel();

        SeedGenCompiler compiler = new SeedGenCompiler(randomState);
        int[] climateRegs = new int[6];
        for (int i = 0; i < 6; ++i) climateRegs[i] = SeedGenProgram.NONE_REG;

        // Phase 0: compile 2D (Y-independent) functions first.
        compiler.phase = 0;
        int surfaceReg = SeedGenProgram.NONE_REG;
        if (mode == SeedGenProgram.MODE_OVERWORLD) {
            surfaceReg = compiler.compileExpr(router.chunkSurfaceLevel());
        }
        DensityFunction[] climateFns = {
                router.temperature(),
                router.vegetation(),
                router.continents(),
                router.erosion(),
                router.depth(),
                router.ridges()
        };
        if (biomeSource instanceof MultiNoiseBiomeSource || biomeSource instanceof TheEndBiomeSource) {
            for (int i = 0; i < 6; ++i) {
                if (i == 4) continue; // depth depends on Y in Overworld; compile in phase 1 if Y-dependent
                if ((climateFns[i].domainAxes() & DensityFunction.AXIS_Y) == 0) {
                    climateRegs[i] = compiler.compileExpr(climateFns[i]);
                }
            }
        }
        compiler.precompile2dSubtree(router.finalDensity());
        int densityStartInstr = compiler.instrs.size() / 4;

        // Phase 1: compile Y-dependent climate channels and finalDensity. Each part runs at a Y of its own.
        compiler.phase = 1;
        if (biomeSource instanceof MultiNoiseBiomeSource || biomeSource instanceof TheEndBiomeSource) {
            for (int i = 0; i < 6; ++i) {
                if (climateRegs[i] == SeedGenProgram.NONE_REG) {
                    climateRegs[i] = compiler.compileExpr(climateFns[i]);
                }
            }
        }
        int blockStart = compiler.instrs.size() / 4;
        compiler.cse3d.clear();
        compiler.splitLerps = true;
        int densityReg = compiler.compileExpr(router.finalDensity());
        compiler.splitLerps = false;
        int cornerStart = compiler.instrs.size() / 4;
        compiler.cse3d.clear();
        for (var lerp : compiler.lerps.entrySet()) {
            int value = compiler.compileExpr(lerp.getKey().input());
            compiler.emit(SeedGenProgram.OP_COPY, lerp.getValue(), value, 0);
        }
        int cornerCount = compiler.instrs.size() / 4 - cornerStart;
        int blockCount = cornerStart - blockStart;
        int[] lerpRegs = compiler.lerps.values().stream().mapToInt(Integer::intValue).toArray();
        int cellWidth = 4, cellHeight = 8;
        if (compiler.cell != null) {
            cellWidth = compiler.cell.x().cellSize();
            cellHeight = compiler.cell.y().cellSize();
            // The GPU grid is aligned to a tile and every finer stride divides its cells.
            if (cellWidth != compiler.cell.z().cellSize() || cellWidth > TilePos.SIDE || Integer.bitCount(cellWidth) != 1)
                compiler.fail("unsupported_cell_width");
        } else {
            // Nothing is interpolated here, so sample all of it as coarsely as vanilla usually does.
            cornerStart = blockStart;
            cornerCount = blockCount;
            blockCount = 0;
            lerpRegs = new int[]{densityReg};
        }

        int peakPhysRegs = 0;
        if (!compiler.failed) {
            int[] pinned = Arrays.copyOf(new int[]{
                    surfaceReg, densityReg,
                    climateRegs[0], climateRegs[1], climateRegs[2],
                    climateRegs[3], climateRegs[4], climateRegs[5]
            }, 8 + lerpRegs.length);
            System.arraycopy(lerpRegs, 0, pinned, 8, lerpRegs.length);
            peakPhysRegs = compiler.allocatePhysicalRegisters(densityStartInstr, pinned);
            if (peakPhysRegs > SeedGenProgram.MAX_REGS) {
                compiler.fail("phys_reg_overflow:" + peakPhysRegs);
            } else {
                surfaceReg = pinned[0];
                densityReg = pinned[1];
                for (int i = 0; i < 6; ++i) climateRegs[i] = pinned[2 + i];
                lerpRegs = Arrays.copyOfRange(pinned, 8, pinned.length);
            }
        }

        if (compiler.failed) {
            LOGGER.info("NACRE_SEEDGEN_GPU_FALLBACK dim={} reason={} regs={}",
                    dimLabel,
                    compiler.failReason != null ? compiler.failReason : "reg_overflow",
                    peakPhysRegs > 0 ? peakPhysRegs : compiler.nextReg);
            return null;
        }

        // Build biome classifier and per-biome surface styles.
        List<BiomeStyle> biomeStyles = new ArrayList<>();
        List<TreeStyle> treeStyles = new ArrayList<>();
        List<RTreeNode> rtreeNodes = new ArrayList<>();
        int rtreeRoot = 0;
        int biomeMode;

        BlockState defaultSolid = solidOf(mode);
        BlockState defaultFluid = settings.defaultFluid();
        int defaultSolidStyle = resolveStyle(appearance, defaultSolid, 1);
        int defaultFluidStyle = defaultFluid.isAir() ? 0 : resolveStyle(appearance, defaultFluid, 2);

        Map<Biome, Integer> biomeIndexMap = new IdentityHashMap<>();
        Materials materials = new Materials(randomState, settings, biomeSource.possibleBiomes(), defaultSolid);

        if (biomeSource instanceof MultiNoiseBiomeSource multi) {
            biomeMode = SeedGenProgram.BIOME_MULTI_NOISE;
            Climate.ParameterList<Holder<Biome>> list = multi.parameters();
            List<Pair<Climate.ParameterPoint, Integer>> entries = new ArrayList<>(list.values().size());
            for (var pair : list.values()) {
                Holder<Biome> holder = pair.getSecond();
                int idx = registerBiome(holder, biomeIndexMap, biomeStyles, treeStyles, appearance,
                        materials, settings, defaultSolid, defaultFluid, mode);
                entries.add(Pair.of(pair.getFirst(), idx));
            }
            rtreeRoot = buildRTree(entries, rtreeNodes);
        } else if (biomeSource instanceof TheEndBiomeSource endSrc) {
            biomeMode = SeedGenProgram.BIOME_THE_END;
            registerBiome(endSrc.end, biomeIndexMap, biomeStyles, treeStyles, appearance, materials, settings, defaultSolid, defaultFluid, mode);
            registerBiome(endSrc.highlands, biomeIndexMap, biomeStyles, treeStyles, appearance, materials, settings, defaultSolid, defaultFluid, mode);
            registerBiome(endSrc.midlands, biomeIndexMap, biomeStyles, treeStyles, appearance, materials, settings, defaultSolid, defaultFluid, mode);
            registerBiome(endSrc.islands, biomeIndexMap, biomeStyles, treeStyles, appearance, materials, settings, defaultSolid, defaultFluid, mode);
            registerBiome(endSrc.barrens, biomeIndexMap, biomeStyles, treeStyles, appearance, materials, settings, defaultSolid, defaultFluid, mode);
        } else if (biomeSource instanceof FixedBiomeSource fixed) {
            biomeMode = SeedGenProgram.BIOME_FIXED;
            registerBiome(fixed.biome, biomeIndexMap, biomeStyles, treeStyles, appearance, materials, settings, defaultSolid, defaultFluid, mode);
        } else {
            // Fallback: register possible biomes and pick first for GPU, or fall back to CPU.
            Set<Holder<Biome>> possible = biomeSource.possibleBiomes();
            if (possible.size() == 1) {
                biomeMode = SeedGenProgram.BIOME_FIXED;
                registerBiome(possible.iterator().next(), biomeIndexMap, biomeStyles, treeStyles, appearance,
                        materials, settings, defaultSolid, defaultFluid, mode);
            } else {
                LOGGER.info("NACRE_SEEDGEN_GPU_FALLBACK dim={} reason=custom_biome_source:{}",
                        dimLabel, biomeSource.getClass().getName());
                return null;
            }
        }

        int clayNoiseStack = SeedGenProgram.NONE_REG;
        int[] clayBands = new int[0];
        if (mode == SeedGenProgram.MODE_OVERWORLD && biomeStyles.stream()
                .anyMatch(b -> (b.flags() & SeedGenProgram.BIOME_FLAG_BADLANDS) != 0)) {
            var material = randomState.materialSystem();
            clayNoiseStack = compiler.addNoiseStack(material.clayBandsOffsetNoise, 1.0, 0.0, false);
            if (compiler.failed) return null;
            clayBands = new int[material.clayBands.length];
            for (int i = 0; i < clayBands.length; ++i)
                clayBands[i] = resolveStyle(appearance, material.clayBands[i], 4 + i);
        }

        SeedGenProgram program = new SeedGenProgram(
                mode, minY, maxY, seaLevel, hasSky,
                surfaceReg, densityReg, climateRegs,
                biomeMode, defaultSolidStyle, defaultFluidStyle, clayNoiseStack,
                new SeedGenProgram.DensityPlan(densityStartInstr, blockStart - densityStartInstr,
                        cornerStart, cornerCount, blockStart, blockCount, cellWidth, cellHeight, lerpRegs),
                compiler.instrs.toIntArray(),
                compiler.params.toFloatArray(),
                compiler.intervalThresholds.toFloatArray(),
                compiler.intervalRegs.toIntArray(),
                compiler.noiseStacks.toArray(NoiseStackMeta[]::new),
                compiler.octaves.toArray(OctaveMeta[]::new),
                compiler.permBytes.toByteArray(),
                compiler.splineNodes.toArray(SplineNode[]::new),
                compiler.splinePoints.toArray(SplinePoint[]::new),
                rtreeNodes.toArray(RTreeNode[]::new),
                rtreeRoot,
                biomeStyles.toArray(BiomeStyle[]::new),
                treeStyles.toArray(TreeStyle[]::new),
                clayBands);

        LOGGER.info("NACRE_SEEDGEN_GPU_COMPILED dim={} mode={} instrs={} (2d={} corner={} block={}) regs={} octaves={} splines={} rtree={} biomes={}",
                dimLabel, mode, program.instructionCount(),
                densityStartInstr, cornerCount, blockCount, peakPhysRegs,
                program.octaves.length, program.splineNodes.length,
                program.rtreeNodes.length, program.biomeStyles.length);
        return program;
    }

    private static int resolveStyle(DistantAppearance appearance, BlockState state, int fallbackId) {
        if (state == null || state.isAir()) return 0;
        if (appearance == null) return fallbackId;
        return appearance.resolveBlock(state);
    }

    private static int registerBiome(Holder<Biome> holder, Map<Biome, Integer> map, List<BiomeStyle> out, List<TreeStyle> trees,
                                     DistantAppearance appearance, Materials materials, NoiseGeneratorSettings settings,
                                     BlockState defaultSolid, BlockState defaultFluid, int mode) {
        Biome biome = holder.value();
        Integer existing = map.get(biome);
        if (existing != null) return existing;
        int idx = out.size();
        map.put(biome, idx);

        int biomeId = appearance == null ? idx : appearance.resolveBiome(holder);
        String keyPath = holder.unwrapKey().map(k -> k.identifier().getPath()).orElse("");
        int seaLevel = settings.seaLevel();
        BlockState topState = defaultSolid, subState = defaultSolid, underState = defaultSolid, cliffState = defaultSolid;
        if (mode == SeedGenProgram.MODE_OVERWORLD) {
            topState = materials.common(holder, seaLevel + 3, 4, 1, Integer.MIN_VALUE);
            subState = materials.common(holder, seaLevel + 3, 4, 3, Integer.MIN_VALUE);
            underState = materials.common(holder, seaLevel - 25, 1, 1, seaLevel);
            cliffState = materials.common(holder, seaLevel + 3, 4, 12, Integer.MIN_VALUE);
        } else if (mode == SeedGenProgram.MODE_NETHER) {
            topState = materials.common(holder, seaLevel + 4, 3, 1, Integer.MIN_VALUE);
            underState = materials.common(holder, seaLevel - 4, 0, 1, seaLevel);
        }

        boolean isBadlands = keyPath.contains("badlands");
        int coldPlaces = 0, snowSum = 0;
        int top = settings.noiseSettings().minY() + settings.noiseSettings().height();
        for (int i = 0; i < SAMPLES && mode == SeedGenProgram.MODE_OVERWORLD; ++i) {
            int y = seaLevel;
            while (y < top && !biome.coldEnoughToSnow(new BlockPos(i * SAMPLE_X, y, i * SAMPLE_Z), seaLevel)) y += 4;
            if (y == seaLevel) ++coldPlaces;
            snowSum += y;
        }
        boolean freezeWater = coldPlaces * 2 > SAMPLES;
        // Snow covers whatever is on top, from the height on where it is cold enough.
        float snowMinY = !biome.hasPrecipitation() || snowSum >= top * SAMPLES ? 9999f : freezeWater ? -9999f : (float) snowSum / SAMPLES;
        BlockState fluidBlock = freezeWater ? Blocks.ICE.defaultBlockState() : defaultFluid;

        int flags = 0;
        if (isBadlands) flags |= SeedGenProgram.BIOME_FLAG_BADLANDS;
        if (freezeWater) flags |= SeedGenProgram.BIOME_FLAG_FREEZE_WATER;
        int firstTree = trees.size();
        if (mode == SeedGenProgram.MODE_OVERWORLD) {
            for (var tree : SeedGenTrees.of(biome)) {
                trees.add(new TreeStyle(resolveStyle(appearance, tree.leaves(), 400 + idx), resolveStyle(appearance, tree.log(), 500 + idx),
                        tree.chance(), tree.rise(), tree.conifer()));
            }
        }

        out.add(new BiomeStyle(
                biomeId,
                resolveStyle(appearance, topState, 10 + idx),
                resolveStyle(appearance, subState, 100 + idx),
                resolveStyle(appearance, underState, 200 + idx),
                resolveStyle(appearance, cliffState, 1),
                resolveStyle(appearance, Blocks.SNOW.defaultBlockState(), 300 + idx),
                fluidBlock.isAir() ? 0 : resolveStyle(appearance, fluidBlock, 2),
                firstTree,
                trees.size() - firstTree,
                flags,
                snowMinY));
        return idx;
    }

    /** Finds out what the ground of a biome is made of as a rule, by trying it out in places that are far from each other. */
    private static final class Materials {
        private final MaterialRuleContext[] contexts = new MaterialRuleContext[SAMPLES];
        private final RuleEvaluator[] rules = new RuleEvaluator[SAMPLES];
        private final BlockState fallback;
        private Holder<Biome> biome;

        Materials(RandomState randomState, NoiseGeneratorSettings settings, Set<Holder<Biome>> biomes, BlockState fallback) {
            this.fallback = fallback;
            for (int i = 0; i < SAMPLES; ++i) {
                int x = i * SAMPLE_X, z = i * SAMPLE_Z;
                contexts[i] = new MaterialRuleContext(randomState.materialSystem(), randomState, new DensityVolume(1, 1, 1, x, 0, z),
                        randomState.samplersWithContext(SamplerContext.EMPTY_UNCACHED), (blockX, blockY, blockZ) -> biome, biomes);
                contexts[i].updateXZ(x, z, 0, 0);
                try {
                    rules[i] = settings.materialRule().value().compile(contexts[i]);
                } catch (RuntimeException needsChunk) {
                    return;
                }
            }
        }

        /** The rules of mods may only work within a chunk, and nothing is known then. */
        private BlockState at(int place, int y, int depth, int waterHeight) {
            if (rules[place] == null) return null;
            try {
                contexts[place].updateY(depth, 32, waterHeight, y);
                return rules[place].tryApply(place * SAMPLE_X, y, place * SAMPLE_Z);
            } catch (RuntimeException needsChunk) {
                return null;
            }
        }

        /** The most common block at a depth below the ground, which is somewhat higher in every place. */
        BlockState common(Holder<Biome> biome, int ground, int rise, int depth, int waterHeight) {
            this.biome = biome;
            Map<BlockState, Integer> counts = new HashMap<>();
            BlockState common = fallback;
            for (int i = 0; i < SAMPLES; ++i) {
                BlockState state = at(i, ground + i * rise - depth + 1, depth, waterHeight);
                if (state == null || state.isAir() || !state.getFluidState().isEmpty() || state.is(Blocks.BEDROCK)) state = fallback;
                if (counts.merge(state, 1, Integer::sum) > counts.getOrDefault(common, 0)) common = state;
            }
            return common;
        }
    }

    private int allocReg() {
        return nextReg++;
    }

    /**
     * Linear-scan physical register allocator over virtual SSA-like registers.
     * Compacts 200-400+ virtual nodes (Overworld + Tectonic/Terralith) into ~20-40 physical GPU regs.
     */
    private int allocatePhysicalRegisters(int densityStartInstr, int[] pinnedOutputs) {
        int vCount = nextReg;
        if (vCount == 0) return 0;
        int instrCount = instrs.size() / 4;
        int[] firstDef = new int[vCount];
        int[] lastUse = new int[vCount];
        java.util.Arrays.fill(firstDef, instrCount);
        java.util.Arrays.fill(lastUse, -1);

        // Collect spline-referenced registers per OP_SPLINE instruction.
        @SuppressWarnings("unchecked")
        List<Integer>[] splineRefs = new List[splineNodes.size()];
        for (int s = 0; s < splineNodes.size(); ++s) {
            SplineNode sn = splineNodes.get(s);
            if (sn.coordReg() != SeedGenProgram.NONE_REG) {
                List<Integer> refs = new ArrayList<>();
                collectSplineCoordRegs(s, refs);
                splineRefs[s] = refs;
            }
        }

        // Compute def/use intervals across all instructions.
        for (int pc = 0; pc < instrCount; ++pc) {
            int base = pc * 4;
            int opDst = instrs.getInt(base);
            int op = opDst & 0xFFFF;
            int dst = opDst >>> 16;
            int a0 = instrs.getInt(base + 1);
            int a1 = instrs.getInt(base + 2);
            int a2 = instrs.getInt(base + 3);

            if (writesDst(op) && dst < vCount) {
                if (pc < firstDef[dst]) firstDef[dst] = pc;
                if (pc > lastUse[dst]) lastUse[dst] = pc;
            }
            switch (op) {
                case SeedGenProgram.OP_NOISE -> {
                    if (((a0 >>> 16) & 1) != 0) {
                        int[] w = wideRegs.get(pc);
                        if (w != null) {
                            markUse(lastUse, w[0], pc);
                            markUse(lastUse, w[1], pc);
                            markUse(lastUse, w[2], pc);
                        }
                    }
                }
                case SeedGenProgram.OP_UNARY -> markUse(lastUse, a1, pc);
                case SeedGenProgram.OP_BINARY, SeedGenProgram.OP_ROUND -> {
                    markUse(lastUse, a1 & 0xFFFF, pc);
                    markUse(lastUse, a1 >>> 16, pc);
                }
                case SeedGenProgram.OP_CLAMP, SeedGenProgram.OP_COPY, SeedGenProgram.OP_SKIP -> markUse(lastUse, a0, pc);
                case SeedGenProgram.OP_LERP -> {
                    markUse(lastUse, a0, pc);
                    markUse(lastUse, a1 & 0xFFFF, pc);
                    markUse(lastUse, a1 >>> 16, pc);
                }
                case SeedGenProgram.OP_POW -> {
                    markUse(lastUse, a0, pc);
                    markUse(lastUse, a1, pc);
                }
                case SeedGenProgram.OP_RANGE_CHOICE -> {
                    int[] w = wideRegs.get(pc);
                    if (w != null) {
                        markUse(lastUse, w[0], pc);
                        markUse(lastUse, w[1], pc);
                        markUse(lastUse, w[2], pc);
                    }
                }
                case SeedGenProgram.OP_INTERVAL_SELECT -> {
                    markUse(lastUse, a0, pc);
                    int off = a1 & 0xFFFF;
                    int cnt = a1 >>> 16;
                    for (int k = 0; k < cnt; ++k) markUse(lastUse, intervalRegs.getInt(off + k), pc);
                }
                case SeedGenProgram.OP_SPLINE -> {
                    List<Integer> refs = splineRefs[a0];
                    if (refs != null) {
                        for (int r : refs) markUse(lastUse, r, pc);
                    }
                }
                case SeedGenProgram.OP_FIND_TOP_SURFACE -> {
                    int[] w = wideRegs.get(pc);
                    if (w != null) markUse(lastUse, w[0], pc);
                    int subStart = (a0 >>> 8) & 0xFFF;
                    int subLen = (a0 >>> 20) & 0xFFF;
                    int subEnd = subStart + subLen;
                    markUse(lastUse, a2 >>> 16, subEnd);
                }
                case SeedGenProgram.OP_PUSH_WARP -> {
                    int[] w = wideRegs.get(pc);
                    if (w != null) {
                        markUse(lastUse, w[0], pc);
                        markUse(lastUse, w[1], pc);
                        markUse(lastUse, w[2], pc);
                    }
                }
            }
        }

        // Pass 2: Now that ALL def/use ranges are known, extend registers defined before an
        // OP_FIND_TOP_SURFACE loop and read inside the loop across the entire loop span so
        // repeated Y iterations never clobber loop-invariant inputs.
        for (int pc = 0; pc < instrCount; ++pc) {
            int base = pc * 4;
            int op = instrs.getInt(base) & 0xFFFF;
            if (op != SeedGenProgram.OP_FIND_TOP_SURFACE) continue;
            int a0 = instrs.getInt(base + 1);
            int subStart = (a0 >>> 8) & 0xFFF;
            int subLen = (a0 >>> 20) & 0xFFF;
            int subEnd = subStart + subLen;
            for (int r = 0; r < vCount; ++r) {
                if (firstDef[r] < subStart && lastUse[r] >= subStart && lastUse[r] < subEnd) {
                    lastUse[r] = subEnd;
                }
            }
        }

        // Keep all pinned outputs (surface, density, 6 climate channels) live through the end of the program.
        // Also keep any Phase-0 register used by Phase-1 live across repeated Phase-1 Y evaluations!
        for (int r : pinnedOutputs) {
            if (r == SeedGenProgram.NONE_REG || r >= vCount) continue;
            firstDef[r] = Math.min(firstDef[r], densityStartInstr);
            lastUse[r] = instrCount;
        }
        for (int r = 0; r < vCount; ++r) {
            if (firstDef[r] < densityStartInstr && lastUse[r] >= densityStartInstr) {
                lastUse[r] = instrCount;
            }
        }

        // Linear scan over virtual registers ordered by firstDef.
        Integer[] order = new Integer[vCount];
        for (int i = 0; i < vCount; ++i) order[i] = i;
        java.util.Arrays.sort(order, Comparator.comparingInt(r -> firstDef[r]));

        int[] v2p = new int[vCount];
        java.util.Arrays.fill(v2p, -1);
        int[] physFreeAt = new int[Math.max(SeedGenProgram.MAX_REGS, vCount)];
        java.util.Arrays.fill(physFreeAt, -1);
        int peak = 0;
        for (int v : order) {
            int def = firstDef[v];
            int end = lastUse[v];
            if (def >= instrCount) {
                v2p[v] = 0;
                continue;
            }
            int chosen = -1;
            for (int p = 0; p < peak; ++p) {
                if (physFreeAt[p] < def) {
                    chosen = p;
                    break;
                }
            }
            if (chosen < 0) chosen = peak++;
            v2p[v] = chosen;
            physFreeAt[chosen] = end;
        }
        if (peak > SeedGenProgram.MAX_REGS) return peak;

        // Rewrite instructions, spline nodes, interval table, and pinned outputs to physical registers.
        for (int pc = 0; pc < instrCount; ++pc) {
            int base = pc * 4;
            int opDst = instrs.getInt(base);
            int op = opDst & 0xFFFF;
            int dst = opDst >>> 16;
            int a0 = instrs.getInt(base + 1);
            int a1 = instrs.getInt(base + 2);
            int a2 = instrs.getInt(base + 3);
            if (writesDst(op)) {
                instrs.set(base, op | (v2p[dst] << 16));
            }
            switch (op) {
                case SeedGenProgram.OP_NOISE -> {
                    if (((a0 >>> 16) & 1) != 0) {
                        int[] w = wideRegs.get(pc);
                        int prx = w[0] < 0 ? 0xFF : v2p[w[0]];
                        int pry = w[1] < 0 ? 0xFF : v2p[w[1]];
                        int prz = w[2] < 0 ? 0xFF : v2p[w[2]];
                        instrs.set(base + 3, prx | (pry << 8) | (prz << 16));
                    }
                }
                case SeedGenProgram.OP_UNARY -> instrs.set(base + 2, v2p[a1]);
                case SeedGenProgram.OP_BINARY, SeedGenProgram.OP_ROUND ->
                        instrs.set(base + 2, v2p[a1 & 0xFFFF] | (v2p[a1 >>> 16] << 16));
                case SeedGenProgram.OP_CLAMP, SeedGenProgram.OP_COPY, SeedGenProgram.OP_SKIP -> instrs.set(base + 1, v2p[a0]);
                case SeedGenProgram.OP_LERP -> {
                    instrs.set(base + 1, v2p[a0]);
                    instrs.set(base + 2, v2p[a1 & 0xFFFF] | (v2p[a1 >>> 16] << 16));
                }
                case SeedGenProgram.OP_POW -> {
                    instrs.set(base + 1, v2p[a0]);
                    instrs.set(base + 2, v2p[a1]);
                }
                case SeedGenProgram.OP_RANGE_CHOICE -> {
                    int[] w = wideRegs.get(pc);
                    instrs.set(base + 1, v2p[w[0]] | (v2p[w[1]] << 8) | (v2p[w[2]] << 16));
                }
                case SeedGenProgram.OP_INTERVAL_SELECT -> instrs.set(base + 1, v2p[a0]);
                case SeedGenProgram.OP_FIND_TOP_SURFACE -> {
                    int[] w = wideRegs.get(pc);
                    int pu = v2p[w[0]];
                    instrs.set(base + 1, (a0 & ~0xFF) | pu);
                    int pd = v2p[a2 >>> 16];
                    instrs.set(base + 3, (a2 & 0xFFFF) | (pd << 16));
                }
                case SeedGenProgram.OP_PUSH_WARP -> {
                    int[] w = wideRegs.get(pc);
                    instrs.set(base + 1, v2p[w[0]] | (v2p[w[1]] << 8) | (v2p[w[2]] << 16));
                }
            }
        }
        for (int i = 0; i < intervalRegs.size(); ++i) {
            intervalRegs.set(i, v2p[intervalRegs.getInt(i)]);
        }
        for (int s = 0; s < splineNodes.size(); ++s) {
            SplineNode sn = splineNodes.get(s);
            if (sn.coordReg() != SeedGenProgram.NONE_REG) {
                splineNodes.set(s, new SplineNode(v2p[sn.coordReg()], sn.firstPoint(), sn.pointCount(), sn.constantValue()));
            }
        }
        for (int i = 0; i < pinnedOutputs.length; ++i) {
            if (pinnedOutputs[i] != SeedGenProgram.NONE_REG) pinnedOutputs[i] = v2p[pinnedOutputs[i]];
        }
        return peak;
    }

    private void collectSplineCoordRegs(int nodeIdx, List<Integer> out) {
        SplineNode sn = splineNodes.get(nodeIdx);
        if (sn.coordReg() == SeedGenProgram.NONE_REG) return;
        out.add(sn.coordReg());
        for (int i = 0; i < sn.pointCount(); ++i) {
            collectSplineCoordRegs(splinePoints.get(sn.firstPoint() + i).childNode(), out);
        }
    }

    private static boolean writesDst(int op) {
        return op != SeedGenProgram.OP_SKIP
                && op != SeedGenProgram.OP_PUSH_WARP
                && op != SeedGenProgram.OP_PUSH_SLICE
                && op != SeedGenProgram.OP_POP_COORD;
    }

    private static void markUse(int[] lastUse, int reg, int pc) {
        if (reg >= 0 && reg < lastUse.length && pc > lastUse[reg]) lastUse[reg] = pc;
    }

    private void fail(String reason) {
        if (!failed) {
            failed = true;
            failReason = reason;
        }
    }

    private int emit(int op, int dst, int arg0, int arg1) {
        instrs.add((op & 0xFFFF) | ((dst & 0xFFFF) << 16));
        instrs.add(arg0);
        instrs.add(arg1);
        instrs.add(0);
        return dst;
    }

    private int emit4(int op, int dst, int arg0, int arg1, int arg2) {
        instrs.add((op & 0xFFFF) | ((dst & 0xFFFF) << 16));
        instrs.add(arg0);
        instrs.add(arg1);
        instrs.add(arg2);
        return dst;
    }

    private int addParam(float a, float b, float c, float d) {
        int idx = params.size() / 4;
        params.add(a);
        params.add(b);
        params.add(c);
        params.add(d);
        return idx;
    }

    private int addPerm(byte[] perms) {
        Integer existing = permDedup.get(perms);
        if (existing != null) return existing;
        int idx = permDedup.size();
        permDedup.put(perms, idx);
        permBytes.write(perms, 0, 256);
        return idx;
    }

    private int addNoiseStack(Noise noise, double xzScale, double yScale, boolean shiftB) {
        StackKey key = new StackKey(noise, Double.doubleToRawLongBits(xzScale), Double.doubleToRawLongBits(yScale), shiftB);
        Integer cached = stackDedup.get(key);
        if (cached != null) return cached;
        int first = octaves.size();
        if (noise instanceof NoiseStack stack) {
            for (NoiseStack.Layer layer : stack.layers) {
                appendNoiseLayer(layer.noise(), layer.frequency() * xzScale, layer.frequency() * yScale, layer.amplitude(), shiftB);
            }
        } else {
            appendNoiseLayer(noise, xzScale, yScale, 1.0f, shiftB);
        }
        int count = octaves.size() - first;
        int idx = noiseStacks.size();
        noiseStacks.add(new NoiseStackMeta(first, count));
        stackDedup.put(key, idx);
        return idx;
    }

    private void appendNoiseLayer(Noise noise, double freqXZ, double freqY, float amp, boolean shiftB) {
        if (noise instanceof NoiseStack nested) {
            for (NoiseStack.Layer layer : nested.layers) {
                appendNoiseLayer(layer.noise(), layer.frequency() * freqXZ, layer.frequency() * freqY, layer.amplitude() * amp, shiftB);
            }
            return;
        }
        if (noise instanceof SmearedPerlinNoise smeared) {
            int permIdx = addPerm(smeared.perms);
            int flags = OctaveMeta.FLAG_SMEARED | (shiftB ? OctaveMeta.FLAG_SHIFT_B : 0);
            octaves.add(new OctaveMeta(permIdx, freqXZ, freqY,
                    smeared.offsetX, smeared.offsetY, smeared.offsetZ,
                    amp, (float) smeared.fudgeYScale, flags));
        } else if (noise instanceof PerlinNoise perlin) {
            int permIdx = addPerm(perlin.perms);
            int flags = shiftB ? OctaveMeta.FLAG_SHIFT_B : 0;
            octaves.add(new OctaveMeta(permIdx, freqXZ, freqY,
                    perlin.offsetX, perlin.offsetY, perlin.offsetZ,
                    amp, 0f, flags));
        } else if (noise instanceof SimplexNoise simplex) {
            int permIdx = addPerm(simplex.perms);
            int flags = OctaveMeta.FLAG_SIMPLEX | (shiftB ? OctaveMeta.FLAG_SHIFT_B : 0);
            octaves.add(new OctaveMeta(permIdx, freqXZ, freqY,
                    simplex.offsetX, simplex.offsetY, simplex.offsetZ,
                    amp, 0f, flags));
        } else {
            fail("unsupported_noise:" + noise.getClass().getName());
        }
    }

    private int compileExpr(DensityFunction raw) {
        if (failed) return 0;
        DensityFunction fn = unwrap(raw);
        boolean yIndependent = (fn.domainAxes() & DensityFunction.AXIS_Y) == 0;

        // Reuse 2D CSE even inside Y-varying loops (FindTopSurfaceFunction) when the subgraph is Y-independent!
        if (coordDepth == 0 && (yIndependent || !inYLoop)) {
            Integer hit = cse2d.get(fn);
            if (hit != null) return hit;
            if (phase == 1 && !inYLoop) {
                hit = cse3d.get(fn);
                if (hit != null) return hit;
            }
        }

        int reg = compileExprInner(fn);
        if (!failed && coordDepth == 0 && !inYLoop) {
            if (phase == 0) cse2d.put(fn, reg);
            else cse3d.put(fn, reg);
        }
        return reg;
    }

    /**
     * Hoists all Y-independent subexpressions of a FindTopSurfaceFunction density body into Phase 0
     * BEFORE the Y-loop starts so expensive 2D noises/splines evaluate only ONCE per column.
     */
    private void precompile2dSubtree(DensityFunction raw) {
        if (failed || coordDepth != 0) return;
        DensityFunction fn = unwrap(raw);
        if (cse2d.containsKey(fn)) return;
        if ((fn.domainAxes() & DensityFunction.AXIS_Y) == 0) {
            compileExpr(fn);
            return;
        }
        if (fn instanceof UnaryFunction u) {
            precompile2dSubtree(u.input());
        } else if (fn instanceof BinaryFunction b) {
            precompile2dSubtree(b.left());
            precompile2dSubtree(b.right());
        } else if (fn instanceof ClampFunction c) {
            precompile2dSubtree(c.input());
        } else if (fn instanceof LerpFunction l) {
            precompile2dSubtree(l.alpha());
            precompile2dSubtree(l.first());
            precompile2dSubtree(l.second());
        } else if (fn instanceof PowFunction p) {
            precompile2dSubtree(p.base());
            precompile2dSubtree(p.exponent());
        } else if (fn instanceof RoundFunction r) {
            precompile2dSubtree(r.input());
            precompile2dSubtree(r.multiple());
        } else if (fn instanceof RangeChoiceFunction rc) {
            precompile2dSubtree(rc.input());
            precompile2dSubtree(rc.whenInRange());
            precompile2dSubtree(rc.whenOutOfRange());
        } else if (fn instanceof IntervalSelectFunction isf) {
            precompile2dSubtree(isf.input());
            for (DensityFunction child : isf.functions()) precompile2dSubtree(child);
        } else if (fn instanceof SplineFunction sf) {
            sf.spline().forEachCoordinate(coord -> precompile2dSubtree(coord.function()));
        }
    }

    private DensityFunction unwrap(DensityFunction fn) {
        while (true) {
            if (fn instanceof DensityFunctions.HolderHolder holder) {
                fn = holder.function().value();
            } else if (fn instanceof CacheFunction cache) {
                fn = cache.input();
            } else if (fn instanceof BlendDensityFunction blend) {
                fn = blend.input();
            } else if (fn instanceof UpscaleFunction up) {
                if (splitLerps && isLerp(up)) return fn;
                fn = up.input();
            } else {
                return fn;
            }
        }
    }

    /** Whether a part of the density is interpolated in the same cells as the others. */
    private boolean isLerp(UpscaleFunction up) {
        if (up.y().cellSize() <= 1 || !lerps.containsKey(up) && lerps.size() == SeedGenProgram.MAX_LERPS) return false;
        if (cell == null) cell = up;
        return up.x().cellSize() == cell.x().cellSize() && up.y().cellSize() == cell.y().cellSize()
                && up.z().cellSize() == cell.z().cellSize();
    }

    /** Compiles something that is only needed while the input is within a range, or outside of it, and skipped otherwise. */
    private int compileBranch(DensityFunction fn, int input, int range, boolean inside) {
        var outer2d = new HashMap<>(cse2d);
        var outer3d = new HashMap<>(cse3d);
        int skip = instrs.size();
        emit(SeedGenProgram.OP_SKIP, 0, input, range);
        int reg = compileExpr(fn);
        int count = instrs.size() / 4 - skip / 4 - 1;
        if (count == 0) instrs.size(skip);
        else instrs.set(skip + 3, count | (inside ? 1 << 16 : 0));
        if (count > 0xFFFF) fail("branch_too_long:" + count);
        // What was computed in here is missing whenever it is skipped.
        cse2d.clear();
        cse2d.putAll(outer2d);
        cse3d.clear();
        cse3d.putAll(outer3d);
        return reg;
    }

    private int compileExprInner(DensityFunction fn) {
        if (fn instanceof UpscaleFunction up) return lerps.computeIfAbsent(up, key -> allocReg());
        if (fn instanceof ConstantFunction c) {
            int dst = allocReg();
            return emit(SeedGenProgram.OP_CONST, dst, Float.floatToRawIntBits(c.value()), 0);
        }
        if (fn instanceof SimpleDensityFunction simple) {
            float val = simple == SimpleDensityFunction.BLEND_ALPHA ? 1.0f : 0.0f;
            int dst = allocReg();
            return emit(SeedGenProgram.OP_CONST, dst, Float.floatToRawIntBits(val), 0);
        }
        if (fn instanceof GradientFunction g) {
            int fromCoord = resolveCoord(g.fromCoordinate());
            int toCoord = resolveCoord(g.toCoordinate());
            int axis = g.axis() == Direction.Axis.X ? 0 : g.axis() == Direction.Axis.Y ? 1 : 2;
            int tiling = g.tiling().ordinal();
            int p = addParam(fromCoord, toCoord, g.fromValue(), g.toValue());
            int dst = allocReg();
            return emit(SeedGenProgram.OP_GRADIENT, dst, axis | (tiling << 2), p);
        }
        if (fn instanceof DistanceToPointFunction d) {
            int p = addParam(d.point().getX(), d.point().getY(), d.point().getZ(), 0f);
            int dst = allocReg();
            return emit(SeedGenProgram.OP_DISTANCE, dst, d.metric().ordinal(), p);
        }
        if (fn instanceof EndIslandFunction) {
            RandomSource rng = context.createEndIslandRandom();
            rng.consumeCount(17292);
            SimplexNoise simplex = new SimplexNoise(rng, true);
            int stackIdx = addNoiseStack(simplex, 1.0, 1.0, false);
            int dst = allocReg();
            return emit(SeedGenProgram.OP_END_ISLAND, dst, noiseStacks.get(stackIdx).firstOctave(), 0);
        }
        if (fn instanceof ShiftNoiseFunction shift) {
            Noise noise = context.createNoiseSampler(shift.offsetNoise());
            boolean isShiftB = shift instanceof ShiftNoiseFunction.ShiftB;
            double yScale = shift instanceof ShiftNoiseFunction.Shift ? 0.25 : 0.0;
            int stackIdx = addNoiseStack(noise, 0.25, yScale, isShiftB);
            int p = addParam(0.25f, (float) yScale, 4.0f, 0f);
            int flags = isShiftB ? 2 : 0;
            int dst = allocReg();
            return emit4(SeedGenProgram.OP_NOISE, dst, stackIdx | (flags << 16), p, 0xFFFFFF);
        }
        if (fn instanceof NoiseFunction nf) {
            Noise noise = context.createNoiseSampler(nf.noise());
            DensityFunction sx = unwrap(nf.shiftX());
            DensityFunction sy = unwrap(nf.shiftY());
            DensityFunction sz = unwrap(nf.shiftZ());
            boolean hasShift = !(isZeroConst(sx) && isZeroConst(sy) && isZeroConst(sz));
            int rx = -1, ry = -1, rz = -1;
            if (hasShift) {
                rx = isZeroConst(sx) ? -1 : compileExpr(sx);
                ry = isZeroConst(sy) ? -1 : compileExpr(sy);
                rz = isZeroConst(sz) ? -1 : compileExpr(sz);
            }
            if (hasShift && nf.xzScale() == 0.0 || ry >= 0 && nf.yScale() == 0.0) fail("shift_without_scale");
            int stackIdx = addNoiseStack(noise, nf.xzScale(), nf.yScale(), false);
            // Shifts are added to the scaled position.
            int p = addParam((float) (1.0 / nf.xzScale()), ry >= 0 ? (float) (1.0 / nf.yScale()) : 0f, 1.0f, 0f);
            int flags = hasShift ? 1 : 0;
            int dst = allocReg();
            int pc = instrs.size() / 4;
            if (hasShift) wideRegs.put(pc, new int[]{rx, ry, rz});
            return emit4(SeedGenProgram.OP_NOISE, dst, stackIdx | (flags << 16), p, 0xFFFFFF);
        }
        if (fn instanceof BlendedNoise bn) {
            BlendedNoise.FbmSet set = bn.createFbmSet(context.createRandom(BlendedNoise.NOISE_SEED));
            double xzMul = 684.412 * bn.xzScale();
            double yMul = 684.412 * bn.yScale();
            int s0 = addNoiseStack(set.minLimitNoise(), xzMul, yMul, false);
            addNoiseStack(set.maxLimitNoise(), xzMul, yMul, false);
            addNoiseStack(set.mainNoise(), xzMul / bn.xzFactor(), yMul / bn.yFactor(), false);
            int p = addParam((float) xzMul, (float) yMul, (float) (xzMul / bn.xzFactor()), (float) (yMul / bn.yFactor()));
            int dst = allocReg();
            return emit(SeedGenProgram.OP_BLENDED_NOISE, dst, s0, p);
        }
        if (fn instanceof UnaryFunction u) {
            int src = compileExpr(u.input());
            int dst = allocReg();
            return emit(SeedGenProgram.OP_UNARY, dst, u.type().ordinal(), src);
        }
        if (fn instanceof BinaryFunction b) {
            int l = compileExpr(b.left());
            int r = compileExpr(b.right());
            int dst = allocReg();
            return emit(SeedGenProgram.OP_BINARY, dst, b.type().ordinal(), (l & 0xFFFF) | ((r & 0xFFFF) << 16));
        }
        if (fn instanceof ClampFunction c) {
            int src = compileExpr(c.input());
            int p = addParam(c.min(), c.max(), 0f, 0f);
            int dst = allocReg();
            return emit(SeedGenProgram.OP_CLAMP, dst, src, p);
        }
        if (fn instanceof LerpFunction l) {
            int a = compileExpr(l.alpha());
            int f = compileExpr(l.first());
            int s = compileExpr(l.second());
            int dst = allocReg();
            return emit(SeedGenProgram.OP_LERP, dst, a, (f & 0xFFFF) | ((s & 0xFFFF) << 16));
        }
        if (fn instanceof PowFunction p) {
            int base = compileExpr(p.base());
            int exp = compileExpr(p.exponent());
            int dst = allocReg();
            return emit(SeedGenProgram.OP_POW, dst, base, exp);
        }
        if (fn instanceof RoundFunction r) {
            int in = compileExpr(r.input());
            int m = compileExpr(r.multiple());
            int dst = allocReg();
            return emit(SeedGenProgram.OP_ROUND, dst, r.type().ordinal(), (in & 0xFFFF) | ((m & 0xFFFF) << 16));
        }
        if (fn instanceof RangeChoiceFunction rc) {
            int in = compileExpr(rc.input());
            int p = addParam(rc.minInclusive(), rc.maxExclusive(), 0f, 0f);
            int inR = compileBranch(rc.whenInRange(), in, p, true);
            int outR = compileBranch(rc.whenOutOfRange(), in, p, false);
            int dst = allocReg();
            int pc = instrs.size() / 4;
            wideRegs.put(pc, new int[]{in, inR, outR});
            return emit(SeedGenProgram.OP_RANGE_CHOICE, dst, 0, p);
        }
        if (fn instanceof IntervalSelectFunction isf) {
            int in = compileExpr(isf.input());
            FloatList thresholds = isf.thresholds();
            List<DensityFunction> funcs = isf.functions();
            int[] regs = new int[funcs.size()];
            for (int i = 0; i < funcs.size(); ++i) {
                int range = addParam(i == 0 ? Float.NEGATIVE_INFINITY : thresholds.getFloat(i - 1),
                        i < thresholds.size() ? thresholds.getFloat(i) : Float.POSITIVE_INFINITY, 0f, 0f);
                regs[i] = compileBranch(funcs.get(i), in, range, true);
            }
            int offset = intervalThresholds.size();
            for (int i = 0; i < thresholds.size(); ++i) {
                intervalThresholds.add(thresholds.getFloat(i));
                intervalRegs.add(regs[i]);
            }
            intervalThresholds.add(Float.POSITIVE_INFINITY);
            intervalRegs.add(regs[regs.length - 1]);
            int dst = allocReg();
            return emit(SeedGenProgram.OP_INTERVAL_SELECT, dst, in, (offset & 0xFFFF) | ((regs.length & 0xFFFF) << 16));
        }
        if (fn instanceof SplineFunction sf) {
            int rootNode = compileSpline(sf.spline());
            int dst = allocReg();
            return emit(SeedGenProgram.OP_SPLINE, dst, rootNode, 0);
        }
        if (fn instanceof SliceFunction slice) {
            int axis = slice.axis() == Direction.Axis.X ? 0 : slice.axis() == Direction.Axis.Y ? 1 : 2;
            emit(SeedGenProgram.OP_PUSH_SLICE, 0, axis, slice.coordinate());
            if (++coordDepth > MAX_COORD_DEPTH) fail("coordinates_too_deep");
            int inner = compileExpr(slice.input());
            --coordDepth;
            emit(SeedGenProgram.OP_POP_COORD, 0, 0, 0);
            return inner;
        }
        if (fn instanceof DomainWarpFunction warp) {
            int ox = compileExpr(warp.offsetX());
            int oy = compileExpr(warp.offsetY());
            int oz = compileExpr(warp.offsetZ());
            int pc = instrs.size() / 4;
            wideRegs.put(pc, new int[]{ox, oy, oz});
            emit(SeedGenProgram.OP_PUSH_WARP, 0, 0, 0);
            if (++coordDepth > MAX_COORD_DEPTH) fail("coordinates_too_deep");
            int inner = compileExpr(warp.input());
            --coordDepth;
            emit(SeedGenProgram.OP_POP_COORD, 0, 0, 0);
            return inner;
        }
        if (fn instanceof FindTopSurfaceFunction fts) {
            if (coordDepth > 0 || inYLoop) {
                fail("nested_find_top_surface");
                return 0;
            }
            int upperReg = compileExpr(fts.upperBound());
            precompile2dSubtree(fts.density());
            // Emit a placeholder OP_FIND_TOP_SURFACE that jumps over its inline Y-dependent density subgraph.
            int placeholderWordIdx = instrs.size();
            int pc = placeholderWordIdx / 4;
            wideRegs.put(pc, new int[]{upperReg});
            int dst = allocReg();
            emit4(SeedGenProgram.OP_FIND_TOP_SURFACE, dst, 0, fts.lowerBound(), 0);
            int subStart = instrs.size() / 4;
            boolean prevYLoop = inYLoop;
            inYLoop = true;
            int densOut = compileExpr(fts.density());
            inYLoop = prevYLoop;
            int subLen = instrs.size() / 4 - subStart;
            if (subStart > 0xFFF || subLen > 0xFFF) fail("find_top_surface_too_long:" + subStart + "+" + subLen);
            instrs.set(placeholderWordIdx + 1, ((subStart & 0xFFF) << 8) | ((subLen & 0xFFF) << 20));
            instrs.set(placeholderWordIdx + 3, (fts.cellHeight() & 0xFFFF) | ((densOut & 0xFFFF) << 16));
            return dst;
        }

        fail("unsupported_df:" + fn.getClass().getName());
        return 0;
    }

    private int compileSpline(CubicSpline<SplineFunction.Coordinate> spline) {
        if (spline instanceof CubicSpline.Constant<SplineFunction.Coordinate> c) {
            int idx = splineNodes.size();
            splineNodes.add(new SplineNode(SeedGenProgram.NONE_REG, 0, 0, c.value()));
            return idx;
        }
        if (spline instanceof CubicSpline.Multipoint<SplineFunction.Coordinate> mp) {
            if (++splineDepth >= MAX_SPLINE_DEPTH) fail("spline_too_deep");
            int coordReg = compileExpr(mp.coordinate().function());
            float[] locs = mp.locations();
            float[] derivs = mp.derivatives();
            List<CubicSpline<SplineFunction.Coordinate>> vals = mp.values();
            int[] childNodes = new int[vals.size()];
            for (int i = 0; i < vals.size(); ++i) {
                childNodes[i] = compileSpline(vals.get(i));
            }
            --splineDepth;
            int firstPoint = splinePoints.size();
            for (int i = 0; i < locs.length; ++i) {
                splinePoints.add(new SplinePoint(locs[i], derivs[i], childNodes[i], 0));
            }
            int idx = splineNodes.size();
            splineNodes.add(new SplineNode(coordReg, firstPoint, locs.length, 0f));
            return idx;
        }
        fail("unsupported_spline:" + spline.getClass().getName());
        return 0;
    }

    private int resolveCoord(GradientFunction.Coordinate coord) {
        if (coord instanceof GradientFunction.Coordinate.Absolute abs) return abs.coordinate();
        if (coord instanceof GradientFunction.Coordinate.YAnchor ya) return ya.anchor().resolveY(anchorCtx);
        fail("unsupported_gradient_coord:" + coord.getClass().getName());
        return 0;
    }

    private static boolean isZeroConst(DensityFunction fn) {
        return fn instanceof ConstantFunction c && c.value() == 0f;
    }

    private static int buildRTree(List<Pair<Climate.ParameterPoint, Integer>> entries, List<RTreeNode> out) {
        List<RTreeBuildNode> leaves = new ArrayList<>(entries.size());
        for (var e : entries) {
            Climate.ParameterPoint pt = e.getFirst();
            float[] mn = {
                    Climate.unquantizeCoord(pt.temperature().min()),
                    Climate.unquantizeCoord(pt.humidity().min()),
                    Climate.unquantizeCoord(pt.continentalness().min()),
                    Climate.unquantizeCoord(pt.erosion().min()),
                    Climate.unquantizeCoord(pt.depth().min()),
                    Climate.unquantizeCoord(pt.weirdness().min())
            };
            float[] mx = {
                    Climate.unquantizeCoord(pt.temperature().max()),
                    Climate.unquantizeCoord(pt.humidity().max()),
                    Climate.unquantizeCoord(pt.continentalness().max()),
                    Climate.unquantizeCoord(pt.erosion().max()),
                    Climate.unquantizeCoord(pt.depth().max()),
                    Climate.unquantizeCoord(pt.weirdness().max())
            };
            float off = Climate.unquantizeCoord(pt.offset());
            leaves.add(new RTreeBuildNode(mn, mx, off * off, e.getSecond(), null));
        }
        RTreeBuildNode root = buildRTreeRecursive(leaves);
        return flattenRTree(root, out);
    }

    private record RTreeBuildNode(float[] minP, float[] maxP, float offsetSq, int leafValue, List<RTreeBuildNode> children) {}

    private static RTreeBuildNode buildRTreeRecursive(List<RTreeBuildNode> nodes) {
        if (nodes.size() == 1) return nodes.getFirst();
        if (nodes.size() <= RTREE_BRANCH) return mergeRTreeNodes(nodes);

        int bestAxis = 0;
        float bestSpread = -1f;
        for (int axis = 0; axis < 6; ++axis) {
            float lo = Float.POSITIVE_INFINITY, hi = Float.NEGATIVE_INFINITY;
            for (RTreeBuildNode n : nodes) {
                float mid = 0.5f * (n.minP[axis] + n.maxP[axis]);
                if (mid < lo) lo = mid;
                if (mid > hi) hi = mid;
            }
            if (hi - lo > bestSpread) {
                bestSpread = hi - lo;
                bestAxis = axis;
            }
        }
        int sortAxis = bestAxis;
        nodes.sort(Comparator.comparingDouble(n -> 0.5 * (n.minP[sortAxis] + n.maxP[sortAxis])));

        int bucketSize = (nodes.size() + RTREE_BRANCH - 1) / RTREE_BRANCH;
        List<RTreeBuildNode> children = new ArrayList<>(RTREE_BRANCH);
        for (int i = 0; i < nodes.size(); i += bucketSize) {
            children.add(buildRTreeRecursive(new ArrayList<>(nodes.subList(i, Math.min(nodes.size(), i + bucketSize)))));
        }
        return mergeRTreeNodes(children);
    }

    private static RTreeBuildNode mergeRTreeNodes(List<RTreeBuildNode> children) {
        float[] mn = new float[6];
        float[] mx = new float[6];
        for (int c = 0; c < 6; ++c) {
            mn[c] = Float.POSITIVE_INFINITY;
            mx[c] = Float.NEGATIVE_INFINITY;
        }
        for (RTreeBuildNode child : children) {
            for (int c = 0; c < 6; ++c) {
                if (child.minP[c] < mn[c]) mn[c] = child.minP[c];
                if (child.maxP[c] > mx[c]) mx[c] = child.maxP[c];
            }
        }
        return new RTreeBuildNode(mn, mx, 0f, -1, children);
    }

    private static int flattenRTree(RTreeBuildNode node, List<RTreeNode> out) {
        if (node.children == null) {
            int idx = out.size();
            out.add(new RTreeNode(node.minP, node.maxP, node.offsetSq, node.leafValue, 0));
            return idx;
        }
        // Reserve contiguous range for direct children.
        int childStart = out.size();
        for (int i = 0; i < node.children.size(); ++i) out.add(null);
        for (int i = 0; i < node.children.size(); ++i) {
            RTreeBuildNode child = node.children.get(i);
            if (child.children == null) {
                out.set(childStart + i, new RTreeNode(child.minP, child.maxP, child.offsetSq, child.leafValue, 0));
            } else {
                int grandStart = flattenChildren(child.children, out);
                out.set(childStart + i, new RTreeNode(child.minP, child.maxP, 0f, grandStart, child.children.size()));
            }
        }
        int rootIdx = out.size();
        out.add(new RTreeNode(node.minP, node.maxP, 0f, childStart, node.children.size()));
        return rootIdx;
    }

    private static int flattenChildren(List<RTreeBuildNode> children, List<RTreeNode> out) {
        int start = out.size();
        for (int i = 0; i < children.size(); ++i) out.add(null);
        for (int i = 0; i < children.size(); ++i) {
            RTreeBuildNode child = children.get(i);
            if (child.children == null) {
                out.set(start + i, new RTreeNode(child.minP, child.maxP, child.offsetSq, child.leafValue, 0));
            } else {
                int grandStart = flattenChildren(child.children, out);
                out.set(start + i, new RTreeNode(child.minP, child.maxP, 0f, grandStart, child.children.size()));
            }
        }
        return start;
    }
}
