package dev.nacre;

import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.sounds.BlockSoundSets;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

public final class TerrainMaterial {
    public static final int WATER = 1 << 3;
    public static final int LEAVES = 2 << 3;
    public static final int PLANT = 3 << 3;
    public static final int GRASS = 4 << 3;
    public static final int EMISSIVE = 5 << 3;
    public static final int GRASS_TOP = 6 << 3;
    public static final int WOOD = 7 << 3;
    public static final int METAL = 8 << 3;
    public static final int GLASS = 9 << 3;
    public static final int ICE = 10 << 3;
    public static final int CRYSTAL = 11 << 3;
    public static final int SNOW = 12 << 3;
    public static final int POROUS = 13 << 3;
    public static final int OBSIDIAN = 14 << 3;
    public static final int WATER_INNER = 15 << 3;
    public static final int RAIL = 16 << 3;
    public static final int GRAVEL = 17 << 3;
    public static final int MASK = 31 << 3;

    public static int block(BlockState state) {
        var block = state.getBlock();
        if (block == Blocks.SEAGRASS || block == Blocks.TALL_SEAGRASS || block == Blocks.KELP
                || block == Blocks.KELP_PLANT || block == Blocks.SUGAR_CANE || block == Blocks.LILY_PAD)
            return PLANT;
        if (state.is(BlockTags.LEAVES) || block == Blocks.VINE) return LEAVES;
        if (block == Blocks.SHORT_GRASS || block == Blocks.TALL_GRASS || block == Blocks.FERN
                || block == Blocks.LARGE_FERN || state.is(BlockTags.FLOWERS))
            return state.getValueOrElse(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER)
                    == DoubleBlockHalf.UPPER ? GRASS_TOP : GRASS;
        if (state.getLightEmission() > 0) return EMISSIVE;
        if (block == Blocks.OBSIDIAN) return OBSIDIAN;
        if (block instanceof BaseRailBlock) return RAIL;
        if (block == Blocks.GRAVEL || block == Blocks.SUSPICIOUS_GRAVEL) return GRAVEL;
        var sound = state.getSounds().orElse(null);
        if (sound == BlockSoundSets.METAL || sound == BlockSoundSets.IRON || sound == BlockSoundSets.COPPER
                || sound == BlockSoundSets.COPPER_GRATE || sound == BlockSoundSets.NETHERITE_BLOCK) return METAL;
        if (sound == BlockSoundSets.GLASS) return GLASS;
        if (sound == BlockSoundSets.ICE || sound == BlockSoundSets.PACKED_ICE || sound == BlockSoundSets.BLUE_ICE
                || sound == BlockSoundSets.FROSTED_ICE) return ICE;
        if (sound == BlockSoundSets.AMETHYST_BLOCK || sound == BlockSoundSets.AMETHYST_CLUSTER) return CRYSTAL;
        if (sound == BlockSoundSets.SNOW || sound == BlockSoundSets.POWDER_SNOW) return SNOW;
        if (sound == BlockSoundSets.SAND || sound == BlockSoundSets.WOOL) return POROUS;
        if (sound == BlockSoundSets.WOOD || state.is(BlockTags.LOGS) || state.is(BlockTags.PLANKS)) return WOOD;
        return 0;
    }

    private TerrainMaterial() {}
}
