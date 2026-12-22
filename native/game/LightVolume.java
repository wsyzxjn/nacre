package dev.nacre;

import dev.nacre.VisualProfile.Feature;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.BeaconBeamBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;

final class LightVolume {
    static final int SIDE = 48;
    static final int EMISSION = 1, GLASS = 2, WATER = 4;
    enum Content { NONE, HEIGHT, BLOCKS }
    private final ByteBuffer heights = ByteBuffer.allocateDirect(SIDE * SIDE * Float.BYTES).order(ByteOrder.nativeOrder());
    private final ByteBuffer volume = ByteBuffer.allocateDirect(SIDE * SIDE * SIDE * Integer.BYTES).order(ByteOrder.nativeOrder());
    private final IntBuffer packed = volume.asIntBuffer();
    private final long[] sections = new long[27];
    private final int[][] blocks = new int[27][4096];
    private final int[] properties = new int[27];
    private final int[] waterTop = new int[27];
    private final BlockPos.MutableBlockPos position = new BlockPos.MutableBlockPos();
    private int left, bottom, back;
    private Content content = Content.NONE;
    private boolean changed;

    static Content required(VisualProfile profile, boolean submerged, boolean localLights) {
        if (profile.uses(Feature.BLOCK_LIGHTS, Feature.MULTI_BOUNCE, Feature.PATH_LIGHT, Feature.PHOTO_ACCUMULATION)
                || localLights && profile.uses(Feature.VOLUME_LIGHT)
                || submerged && profile.uses(Feature.WATER_OPTICS)) return Content.BLOCKS;
        return profile.uses(Feature.WET_SURFACES, Feature.WATER_WAKES, Feature.VOLUME_LIGHT) ? Content.HEIGHT : Content.NONE;
    }

    static int slot(int column, int section, int row) {
        return Math.floorMod(column, 3) + 3 * (Math.floorMod(section, 3) + 3 * Math.floorMod(row, 3));
    }

    void invalidate(int column, int section, int row) {
        if (content == Content.NONE || column < left || column >= left + 3 || row < back || row >= back + 3) return;
        if (content == Content.BLOCKS && section >= bottom && section < bottom + 3)
            sections[slot(column, section, row)] = Long.MIN_VALUE;
        changed = true;
    }

    void clear() {
        content = Content.NONE;
    }

    void relocate() {
        changed = true;
    }

    static int cell(int color, int type) {
        return ((color & 255) << 16) | (color & 65280) | ((color >> 16) & 255) | (type << 24);
    }

    static int emissionColor(BlockState state, BlockGetter level, BlockPos position) {
        var block = state.getBlock();
        if (block == Blocks.SOUL_FIRE || block == Blocks.SOUL_TORCH || block == Blocks.SOUL_WALL_TORCH
                || block == Blocks.SOUL_LANTERN || block == Blocks.SOUL_CAMPFIRE) return 0x45dbff;
        if (block == Blocks.SEA_LANTERN || block == Blocks.END_ROD) return 0xc4edff;
        if (block == Blocks.LAVA || block == Blocks.MAGMA_BLOCK || block == Blocks.FIRE) return 0xff6c24;
        if (block == Blocks.REDSTONE_TORCH || block == Blocks.REDSTONE_WALL_TORCH
                || block == Blocks.REDSTONE_ORE || block == Blocks.DEEPSLATE_REDSTONE_ORE) return 0xff3530;
        if (block == Blocks.NETHER_PORTAL || block == Blocks.CRYING_OBSIDIAN) return 0xae57ff;
        if (block == Blocks.TORCH || block == Blocks.WALL_TORCH || block == Blocks.LANTERN
                || block == Blocks.CAMPFIRE || block == Blocks.GLOWSTONE || block == Blocks.JACK_O_LANTERN) return 0xffb35b;
        int color = state.getMapColor(level, position).col;
        if (color == 0) return 0xffcf90;
        // The brightest channel of a mobile light carries its level, not the map color's value.
        int r = color >> 16 & 255, g = color >> 8 & 255, b = color & 255;
        int peak = Math.max(r, Math.max(g, b));
        return (r * 255 / peak << 16) | (g * 255 / peak << 8) | (b * 255 / peak);
    }

    // Radius in 1/24-block units. The grid stores size - 1 in the three spare bits of the cell type.
    static int emitterSize(BlockState state) {
        var block = state.getBlock();
        if (block == Blocks.END_ROD) return 1;
        if (block instanceof BaseTorchBlock) return 2;
        if (block == Blocks.CAMPFIRE || block == Blocks.SOUL_CAMPFIRE) return 5;
        if (block == Blocks.LAVA || block == Blocks.FIRE || block == Blocks.SOUL_FIRE) return 8;
        if (state.isSolidRender() || block == Blocks.BEACON) return 6;
        return 3;
    }

    static int emitterType(BlockState state) {
        return ((emitterSize(state) - 1) << 5) | 16 | state.getLightEmission();
    }

    private int encode(BlockState state, ClientLevel level) {
        if (state.isAir()) return 0;
        var block = state.getBlock();
        if (state.getLightEmission() > 0) return cell(emissionColor(state, level, position), emitterType(state));
        if (block instanceof BeaconBeamBlock glass) return cell(glass.getColor(), 2);
        if (state.isSolidRender() || state.getLightDampening() >= 15) return cell(0, 1);
        if (state.getFluidState().is(Fluids.WATER)) return cell(0x8ecff0, 3);
        if (state.is(BlockTags.LEAVES)) return cell(0x8ab565, 4);
        return 0;
    }

    private void read(ClientLevel level, int column, int section, int row, int slot) {
        var chunk = level.getChunkSource().getChunkNow(column, row);
        int index = level.getSectionIndexFromSectionY(section);
        var data = chunk == null || index < 0 || index >= chunk.getSections().length ? null : chunk.getSection(index);
        var cells = blocks[slot];
        properties[slot] = 0;
        waterTop[slot] = Integer.MIN_VALUE;
        if (data == null || data.hasOnlyAir()) {
            Arrays.fill(cells, 0);
            return;
        }
        int cursor = 0;
        for (int depth = 0; depth < 16; depth++) {
            for (int height = 0; height < 16; height++) {
                for (int horizontal = 0; horizontal < 16; horizontal++) {
                    var state = data.getBlockState(horizontal, height, depth);
                    if (state.getLightEmission() > 0) {
                        properties[slot] |= EMISSION;
                        position.set(column * 16 + horizontal, section * 16 + height, row * 16 + depth);
                    }
                    int value = encode(state, level);
                    if (value >>> 24 == 2) properties[slot] |= GLASS;
                    if (value >>> 24 == 3) {
                        properties[slot] |= WATER;
                        waterTop[slot] = Math.max(waterTop[slot], section * 16 + height + 1);
                    }
                    cells[cursor++] = value;
                }
            }
        }
    }

    void update(long handle, ClientLevel level, Vec3 eye, Content next) {
        if (next == Content.NONE) {
            if (content != Content.NONE) {
                upload(handle, null, null, 0, 0, 0, 0, 0);
                clear();
            }
            return;
        }
        int column = SectionPos.blockToSectionCoord(eye.x) - 1;
        int section = SectionPos.blockToSectionCoord(eye.y) - 1;
        int row = SectionPos.blockToSectionCoord(eye.z) - 1;
        boolean shift = content != next || left != column || back != row || next == Content.BLOCKS && bottom != section;
        if (!shift && !changed) return;
        if (content != next && next == Content.BLOCKS) Arrays.fill(sections, Long.MIN_VALUE);
        left = column;
        bottom = section;
        back = row;
        content = next;
        changed = false;
        for (int depth = 0; depth < SIDE; depth++) {
            for (int horizontal = 0; horizontal < SIDE; horizontal++) {
                int height = level.getHeight(Heightmap.Types.MOTION_BLOCKING, left * 16 + horizontal, back * 16 + depth);
                heights.putFloat((horizontal + SIDE * depth) * Float.BYTES, height);
            }
        }
        if (content == Content.HEIGHT) {
            upload(handle, null, heights, left * 16 - MetalWorld.anchor.x(), bottom * 16, back * 16 - MetalWorld.anchor.z(), 0, 0);
            return;
        }
        int flags = 0;
        int surface = Integer.MIN_VALUE;
        for (int layer = section; layer < section + 3; layer++) {
            for (int north = row; north < row + 3; north++) {
                for (int east = column; east < column + 3; east++) {
                    int slot = slot(east, layer, north);
                    long key = SectionPos.asLong(east, layer, north);
                    boolean refresh = sections[slot] != key;
                    if (refresh) {
                        read(level, east, layer, north, slot);
                        sections[slot] = key;
                    }
                    flags |= properties[slot];
                    surface = Math.max(surface, waterTop[slot]);
                    if (!shift && !refresh) continue;
                    int origin = ((east - left) + SIDE * ((layer - bottom) + SIDE * (north - back))) * 16;
                    int source = 0;
                    for (int depth = 0; depth < 16; depth++) {
                        int slice = origin + depth * SIDE * SIDE;
                        for (int height = 0; height < 16; height++) {
                            packed.put(slice + height * SIDE, blocks[slot], source, 16);
                            source += 16;
                        }
                    }
                }
            }
        }
        upload(handle, volume, heights, left * 16 - MetalWorld.anchor.x(), bottom * 16, back * 16 - MetalWorld.anchor.z(),
                flags, surface);
    }

    private static native void upload(long handle, ByteBuffer cells, ByteBuffer heights, int column, int section,
                                      int row, int flags, int waterTop);
}
