package dev.nacre;

import dev.nacre.distant.DistantTile;
import dev.nacre.distant.SeedGenProgram;
import dev.nacre.distant.SeedGenProgram.TreeStyle;
import dev.nacre.distant.TilePos;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;

/**
 * Generates distant tiles on the CPU where a mod brings density functions or biome sources that cannot be compiled for
 * the GPU. The terrain comes from vanilla's own samplers, and everything on it follows the rules of seedgenColumns.
 */
final class SeedGenCpu {
    private static final int SIDE = TilePos.SIDE;
    /** Vanilla's estimate of the surface lies a little below it and knows nothing about peaks. */
    private static final int BELOW_ESTIMATE = 16;
    private static final int ABOVE_ESTIMATE = 48;
    /** The blocks between the topmost one and the rock, as in the shader. */
    private static final int SOIL = 3;

    private final NoiseGeneratorSettings settings;
    private final RandomState randomState;
    private final BiomeSource biomeSource;
    private final int mode;
    private final int minWorldY;
    private final int maxWorldY;
    private final int seaLevel;
    private final int sky;
    private final ToIntFunction<BlockState> blocks;
    private final ToIntFunction<Holder<Biome>> biomes;
    private final Map<Biome, List<TreeStyle>> trees = new ConcurrentHashMap<>();

    SeedGenCpu(NoiseBasedChunkGenerator generator, RandomState randomState, int mode, int minY, int maxY, boolean hasSky,
               ToIntFunction<BlockState> blocks, ToIntFunction<Holder<Biome>> biomes) {
        this.settings = generator.generatorSettings().value();
        this.randomState = randomState;
        this.biomeSource = generator.getBiomeSource();
        this.mode = mode;
        this.minWorldY = Math.max(minY, settings.noiseSettings().minY());
        this.maxWorldY = Math.min(maxY, settings.noiseSettings().minY() + settings.noiseSettings().height());
        this.seaLevel = settings.seaLevel();
        this.sky = hasSky ? 15 : 0;
        this.blocks = blocks;
        this.biomes = biomes;
    }

    static SeedGenCpu create(ServerLevel level, DistantAppearance appearance) {
        if (!(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator generator)) return null;
        return new SeedGenCpu(generator, level.getChunkSource().randomState(), SeedGenCompiler.modeOf(level), level.getMinY(),
                level.getMinY() + level.getHeight(), level.dimensionType().hasSkyLight(), appearance::resolveBlock, appearance::resolveBiome);
    }

    DistantTile generateTile(long key) {
        int lod = TilePos.lod(key);
        int stride = TilePos.stride(lod);
        DensityVolume plane = new DensityVolume(SIDE, 1, SIDE, TilePos.x(key) * SIDE * stride, 0, TilePos.z(key) * SIDE * stride,
                stride, 1, stride);
        DistantTile tile = new DistantTile();
        DensityBufferPool pool = randomState.acquireDensityBufferPool();
        try {
            var samplers = randomState.samplersWithContext(SamplerContext.builder().enableCaches().useBufferArena(pool).build());
            var resolver = biomeSource.createResolver(settings.noiseRouter().createClimateSampler(samplers));
            if (mode == SeedGenProgram.MODE_OVERWORLD) generateSurface(tile, lod, plane, samplers, resolver);
            else generateFloors(tile, plane, samplers, resolver);
        } finally {
            randomState.releaseDensityBufferPool(pool);
        }
        for (int quadrant = 0; quadrant < 4; ++quadrant) tile.markPopulatedQuadrant(quadrant & 1, quadrant >> 1);
        tile.recomputeNonEmpty();
        return tile;
    }

    private void generateSurface(DistantTile tile, int lod, DensityVolume plane, DensitySamplerSet samplers, NoiseBiomeResolver resolver) {
        int stride = plane.stepBlockX();
        int[] ground = findGround(plane, samplers);
        MaterialRuleContext context = materials(plane, samplers, resolver);
        RuleEvaluator rule = settings.materialRule().value().compile(context);
        for (int col = 0; col < TilePos.AREA; ++col) {
            int x = plane.blockX(col & 31), z = plane.blockZ(col >> 5), y = ground[col];
            Holder<Biome> biome = resolver.getNoiseBiome(x >> 2, y >> 2, z >> 2);
            tile.setBiome(col, biomes.applyAsInt(biome));
            int depth = Math.max(0, seaLevel - 1 - y);
            context.updateXZ(x, z, 0, 0);
            int top = material(rule, context, x, y, z, 1);
            int side = material(rule, context, x, y, z, 3);
            int rock = material(rule, context, x, y, z, 12);
            int bottom = minWorldY;
            if (rock != side && y - SOIL > minWorldY) {
                bottom = y - SOIL;
                tile.addSpan(col, minWorldY, bottom - 1, rock, rock, 0, 0);
            }
            if (depth > 0) {
                tile.addSpan(col, bottom, y, top, side, 0, Math.max(0, sky - depth));
                boolean frozen = biome.value().coldEnoughToSnow(new BlockPos(x, seaLevel - 1, z), seaLevel);
                tile.setFluid(col, seaLevel - 1, blocks.applyAsInt(frozen ? Blocks.ICE.defaultBlockState() : settings.defaultFluid()), 0, sky, 3);
                continue;
            }
            Crown crown = Crown.above(trees.computeIfAbsent(biome.value(), this::treesOf), lod, x, z, y);
            int highest = crown == null ? y : crown.top;
            boolean snowy = biome.value().hasPrecipitation() && biome.value().coldEnoughToSnow(new BlockPos(x, highest + 1, z), seaLevel);
            int snow = snowy ? blocks.applyAsInt(Blocks.SNOW.defaultBlockState()) : 0;
            int cover = snow != 0 ? 1 : 0;
            if (crown == null) {
                tile.addSpan(col, bottom, y + cover, snow != 0 ? snow : top, side, 0, sky);
                continue;
            }
            int leaves = stride >= 8 ? y + 1 : crown.bottom;
            tile.addSpan(col, bottom, y, top, side, 0, Math.max(0, sky - 3));
            if (crown.log != 0 && leaves > y + 1) tile.setGeneratedTrunk(col, crown.log);
            tile.addSpan(col, leaves, crown.top + cover, snow != 0 ? snow : crown.leaves, crown.leaves, 0, sky);
        }
    }

    /** The highest solid block of every column. */
    private int[] findGround(DensityVolume plane, DensitySamplerSet samplers) {
        var router = settings.noiseRouter();
        DensityBuffer estimate = DensityBuffer.createUnpooled(plane.size());
        samplers.get(router.chunkSurfaceLevel()).sampleVolume(estimate, plane);
        float lowest = maxWorldY, highest = minWorldY;
        for (int i = 0; i < plane.size(); ++i) {
            lowest = Math.min(lowest, estimate.get(i));
            highest = Math.max(highest, estimate.get(i));
        }
        int bottom = Math.max(minWorldY, (int) lowest - BELOW_ESTIMATE);
        int top = Math.min(maxWorldY, Math.max(bottom, (int) highest) + ABOVE_ESTIMATE);
        int[] ground = new int[TilePos.AREA];
        while (true) {
            DensityVolume volume = new DensityVolume(SIDE, top - bottom, SIDE, plane.minBlockX(), bottom, plane.minBlockZ(),
                    plane.stepBlockX(), 1, plane.stepBlockZ());
            DensityBuffer density = DensityBuffer.createUnpooled(volume.size());
            samplers.get(router.finalDensity()).sampleVolume(density, volume);
            boolean cut = false;
            for (int col = 0; col < TilePos.AREA; ++col) {
                int y = top - bottom - 1;
                while (y > 0 && density.get(volume.indexUnchecked(col & 31, y, col >> 5)) <= 0f) --y;
                ground[col] = bottom + y;
                cut |= y == top - bottom - 1;
            }
            if (!cut || top == maxWorldY) return ground;
            top = Math.min(maxWorldY, top + ABOVE_ESTIMATE);
        }
    }

    private void generateFloors(DistantTile tile, DensityVolume plane, DensitySamplerSet samplers, NoiseBiomeResolver resolver) {
        DensityVolume volume = new DensityVolume(SIDE, maxWorldY - minWorldY, SIDE, plane.minBlockX(), minWorldY, plane.minBlockZ(),
                plane.stepBlockX(), 1, plane.stepBlockZ());
        DensityBuffer density = DensityBuffer.createUnpooled(volume.size());
        samplers.get(settings.noiseRouter().finalDensity()).sampleVolume(density, volume);
        MaterialRuleContext context = materials(plane, samplers, resolver);
        RuleEvaluator rule = settings.materialRule().value().compile(context);
        int light = sky == 0 ? 4 : 0;
        int lava = sky == 0 && !settings.defaultFluid().isAir() ? seaLevel - 1 : DistantTile.NO_Y;
        for (int col = 0; col < TilePos.AREA; ++col) {
            int x = plane.blockX(col & 31), z = plane.blockZ(col >> 5);
            tile.setBiome(col, biomes.applyAsInt(resolver.getNoiseBiome(x >> 2, Math.max(minWorldY, seaLevel) >> 2, z >> 2)));
            context.updateXZ(x, z, 0, 0);
            boolean open = lava != DistantTile.NO_Y;
            int start = maxWorldY;
            for (int y = minWorldY; y <= maxWorldY; ++y) {
                boolean solid = y < maxWorldY && density.get(volume.indexUnchecked(col & 31, y - minWorldY, col >> 5)) > 0f;
                if (solid) {
                    start = Math.min(start, y);
                    if (y == lava) open = false;
                } else if (start < y) {
                    int style = material(rule, context, x, y - 1, z, 1);
                    tile.addSpan(col, start, y - 1, style, blocks.applyAsInt(SeedGenCompiler.solidOf(mode)), light, sky);
                    start = maxWorldY;
                }
            }
            if (open) tile.setFluid(col, lava, blocks.applyAsInt(settings.defaultFluid()), 15, sky, 3);
        }
    }

    private MaterialRuleContext materials(DensityVolume plane, DensitySamplerSet samplers, NoiseBiomeResolver resolver) {
        return new MaterialRuleContext(randomState.materialSystem(), randomState, plane, samplers,
                (x, y, z) -> resolver.getNoiseBiome(x >> 2, y >> 2, z >> 2), biomeSource.possibleBiomes());
    }

    /** What lies at a depth below the highest block of a column. The depth of that block is 1. */
    private int material(RuleEvaluator rule, MaterialRuleContext context, int x, int ground, int z, int depth) {
        int y = Math.max(minWorldY, ground - depth + 1);
        context.updateY(depth, Math.max(1, y - minWorldY), ground < seaLevel - 1 ? seaLevel : Integer.MIN_VALUE, y);
        BlockState state = rule.tryApply(x, y, z);
        return blocks.applyAsInt(state != null && !state.isAir() && state.getFluidState().isEmpty() ? state : SeedGenCompiler.solidOf(mode));
    }

    private List<TreeStyle> treesOf(Biome biome) {
        return SeedGenTrees.of(biome).stream().map(tree -> new TreeStyle(blocks.applyAsInt(tree.leaves()), blocks.applyAsInt(tree.log()),
                tree.chance(), tree.rise(), tree.conifer())).toList();
    }

    /** The crown of a tree above a column. The log is that of the trunk below it, or 0. */
    private record Crown(int bottom, int top, int leaves, int log) {
        static Crown above(List<TreeStyle> trees, int lod, int x, int z, int ground) {
            if (trees.isEmpty()) return null;
            int reach = TilePos.stride(lod) - 1;
            if (reach >= 3) {
                float total = 0f;
                for (TreeStyle tree : trees) total += tree.chance();
                float cover = 1.5f * total / (1f + 0.6f * total);
                cover = Math.min(1f, cover * (1f + 0.45f * lod * cover));
                int hash = hash(x >> 2, z >> 2);
                float pick = (hash >>> 16) / 65536f;
                if (pick >= cover) return null;
                TreeStyle tree = pick(trees, pick * total / cover);
                if (tree == null) tree = trees.getLast();
                int rise = Math.max(1, tree.rise() + (hash >>> 5) % 3 - 1);
                return new Crown(ground + Math.min(rise, tree.conifer() ? 2 : Math.max(1, rise - 3)), ground + rise, tree.leafStyle(), tree.logStyle());
            }
            int high = ground, low = ground, leaves = 0, log = 0;
            for (int squareZ = z - 2 >> 2; squareZ <= z + reach + 2 >> 2; ++squareZ) {
                for (int squareX = x - 2 >> 2; squareX <= x + reach + 2 >> 2; ++squareX) {
                    int hash = hash(squareX, squareZ);
                    TreeStyle tree = pick(trees, (hash & 0xFFFF) / 65536f);
                    if (tree == null) continue;
                    int rootX = squareX * 4 + (hash >>> 16 & 3), rootZ = squareZ * 4 + (hash >>> 18 & 3);
                    int awayX = Math.max(0, Math.max(x - rootX, rootX - x - reach)), awayZ = Math.max(0, Math.max(z - rootZ, rootZ - z - reach));
                    int ring = Math.max(awayX, awayZ);
                    if (ring > 2 || awayX + awayZ == 4 && (reach != 0 || (hash & 1 << 20) != 0)) continue;
                    int rise = ground + tree.rise() + (hash >>> 21) % 3 - 1;
                    int top = rise - (tree.conifer() ? 2 * ring : awayX + awayZ > 1 ? ring : 0);
                    int bottom = Math.max(ground + 1, tree.conifer() ? ground + 3 - ring : rise - 3);
                    if (top < bottom) continue;
                    if (ring == 0) log = tree.logStyle();
                    if (top <= high) continue;
                    high = top;
                    low = bottom;
                    leaves = tree.leafStyle();
                }
            }
            return leaves == 0 ? null : new Crown(low, high, leaves, log);
        }

        private static TreeStyle pick(List<TreeStyle> trees, float value) {
            for (TreeStyle tree : trees) {
                if (value < tree.chance()) return tree;
                value -= tree.chance();
            }
            return null;
        }

        /** The same as seedgenHash2D. */
        private static int hash(int x, int z) {
            int hash = x * 374761393 + z * 668265263;
            hash = (hash ^ hash >>> 13) * 1274126177;
            return hash ^ hash >>> 16;
        }
    }
}
