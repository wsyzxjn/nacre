package dev.nacre;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.RandomBooleanSelectorFeature;
import net.minecraft.world.level.levelgen.feature.RandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.SimpleRandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.WeightedRandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.foliageplacers.MegaPineFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.PineFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.SpruceFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.trunkplacers.DarkOakTrunkPlacer;
import net.minecraft.world.level.levelgen.feature.trunkplacers.GiantTrunkPlacer;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.RandomChancePlacement;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import net.minecraft.world.level.levelgen.placement.RepeatingPlacement;

/** Which trees a biome has on average, read from the features that vanilla would place there. */
final class SeedGenTrees {
    /**
     * @param chance how likely one stands in a square of 4x4 blocks
     * @param rise   how far its crown reaches above the ground
     */
    record Tree(BlockState leaves, BlockState log, float chance, int rise, boolean conifer) {}

    private static final int MAX_KINDS = 4;
    private static final int SAMPLES = 32;
    private static final double SQUARES_PER_CHUNK = 16.0;
    // Some attempts fail for lack of room. With this share, forests have as many leaves above them as in generated chunks.
    private static final double PLACED = 0.85;

    private static final class Kind {
        BlockState leaves;
        BlockState log;
        double count;
        double rise;
        double conifers;
    }

    private final Map<Block, Kind> kinds = new HashMap<>();
    private final RandomSource random = RandomSource.create(0L);

    private SeedGenTrees() {}

    static List<Tree> of(Biome biome) {
        SeedGenTrees trees = new SeedGenTrees();
        for (var step : biome.getGenerationSettings().features()) {
            for (var placed : step) trees.add(placed.value(), 1.0);
        }
        List<Kind> common = new ArrayList<>(trees.kinds.values());
        common.sort((one, other) -> Double.compare(other.count, one.count));
        if (common.size() > MAX_KINDS) common = common.subList(0, MAX_KINDS);
        double total = common.stream().mapToDouble(kind -> kind.count).sum();
        double chance = 1.0 - Math.exp(-PLACED * total / SQUARES_PER_CHUNK);
        List<Tree> out = new ArrayList<>();
        for (Kind kind : common) {
            out.add(new Tree(kind.leaves, kind.log, (float) (chance * kind.count / total),
                    (int) Math.round(kind.rise / kind.count), kind.conifers * 2.0 > kind.count));
        }
        return out;
    }

    private void add(PlacedFeature placed, double count) {
        for (PlacementModifier modifier : placed.placement()) {
            if (modifier instanceof HeightRangePlacement) return; // Below the ground.
            if (modifier instanceof RarityFilter rarity) {
                count /= rarity.chance();
            } else if (modifier instanceof RandomChancePlacement chance) {
                count *= chance.chance();
            } else if (modifier instanceof RepeatingPlacement repeating) {
                int sum = 0;
                for (int i = 0; i < SAMPLES; ++i) sum += repeating.count(random, new BlockPos(i * 1021, 64, i * 397));
                count *= sum / (double) SAMPLES;
            }
        }
        if (count <= 0.0) return;
        Feature feature = placed.feature().value();
        if (feature instanceof TreeFeature tree) {
            add(tree, count);
        } else if (feature instanceof RandomSelectorFeature selector) {
            for (var option : selector.features()) {
                add(option.feature().value(), count * option.chance());
                count *= 1.0 - option.chance();
            }
            add(selector.defaultFeature().value(), count);
        } else if (feature instanceof WeightedRandomSelectorFeature selector) {
            var options = selector.features().unwrap();
            double weights = options.stream().mapToDouble(option -> option.weight()).sum();
            for (var option : options) add(option.value().value(), count * option.weight() / weights);
        } else if (feature instanceof SimpleRandomSelectorFeature selector) {
            for (var option : selector.features()) add(option.value(), count / selector.features().size());
        } else if (feature instanceof RandomBooleanSelectorFeature selector) {
            add(selector.featureTrue().value(), count / 2.0);
            add(selector.featureFalse().value(), count / 2.0);
        }
    }

    private void add(TreeFeature tree, double count) {
        BlockState leaves, log;
        try {
            leaves = tree.foliageProvider().value().getState(null, random, BlockPos.ZERO);
            log = tree.trunkProvider().value().getState(null, random, BlockPos.ZERO);
        } catch (RuntimeException needsLevel) {
            return;
        }
        if (leaves.isAir()) return;
        int height = 0;
        for (int i = 0; i < SAMPLES; ++i) height += tree.trunkPlacer().getTreeHeight(random);
        // A crown around a trunk of four logs covers about twice as much ground.
        if (tree.trunkPlacer() instanceof DarkOakTrunkPlacer || tree.trunkPlacer() instanceof GiantTrunkPlacer) count *= 2.0;
        Kind kind = kinds.computeIfAbsent(leaves.getBlock(), key -> new Kind());
        if (kind.leaves == null) {
            kind.leaves = leaves;
            kind.log = log;
        }
        kind.count += count;
        kind.rise += count * (height / (double) SAMPLES + 1.0);
        if (tree.foliagePlacer() instanceof SpruceFoliagePlacer || tree.foliagePlacer() instanceof PineFoliagePlacer
                || tree.foliagePlacer() instanceof MegaPineFoliagePlacer) {
            kind.conifers += count;
        }
    }
}
