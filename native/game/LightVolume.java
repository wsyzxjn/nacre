package dev.nacre;

import dev.nacre.VisualProfile.Feature;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;
import net.caffeinemc.mods.sodium.client.world.PalettedContainerROExtension;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.BeaconBeamBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;

final class LightVolume {
    // The volume follows the eye in whole sections and wraps around, so only the sections that come into reach are read and
    // uploaded. The eye is never more than 9 blocks from the middle. So all lamps that matter within Lamps.reach are inside, and
    // nothing changes on the screen when the volume moves on. All places count from the anchor, as in the shaders.
    static final int SPAN = 10, LAYERS = 6, SIDE = SPAN * 16;
    static final int EMISSION = 1, GLASS = 2, WATER = 4;
    enum Content { NONE, HEIGHT, BLOCKS }
    private static final int CELLS = 16 * 16 * 16;
    // The fields of LightUpdate, in ints, and what it says about a section.
    private static final int COUNT = 0, FLAGS = 1, WATER_TOP = 2, PANES = 3, SLOTS = 32, HEADER = 640;
    private static final int FILLED = 1 << 16, REPLACED = 1 << 17, LAMPS = 1 << 18;
    // As in neighborCells.
    private static final Direction[] FACES = {
            Direction.EAST, Direction.WEST, Direction.UP, Direction.DOWN, Direction.SOUTH, Direction.NORTH};
    private final ByteBuffer heights = ByteBuffer.allocateDirect(SIDE * SIDE * Float.BYTES).order(ByteOrder.nativeOrder());
    private final ByteBuffer volume = ByteBuffer.allocateDirect((HEADER + SPAN * LAYERS * SPAN * CELLS) * Integer.BYTES)
            .order(ByteOrder.nativeOrder());
    private final IntBuffer packed = volume.asIntBuffer();
    private final int[] cells = new int[CELLS];
    private final BlockState[] states = new BlockState[CELLS];
    // What the slots hold, whether that has changed since, and whether its chunk was missing. The prints tell the cells and the
    // blocks behind them apart from others. Rays also hit blocks that look like air to the light.
    private final long[] sections = new long[SPAN * LAYERS * SPAN], columns = new long[SPAN * SPAN];
    private final boolean[] stale = new boolean[sections.length], absent = new boolean[sections.length];
    private final long[] cellPrints = new long[sections.length];
    private final int[] blockPrints = new int[sections.length];
    private final int[] properties = new int[sections.length];
    private final int[] waterTop = new int[sections.length];
    private final int[] panes = new int[sections.length * 6]; // the box around stained glass
    private final int[] glass = new int[6]; // the box around all that sunlight may take on the color of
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
        return Math.floorMod(column, SPAN) + SPAN * (Math.floorMod(section, LAYERS) + LAYERS * Math.floorMod(row, SPAN));
    }

    private static int slot(int column, int row) {
        return Math.floorMod(column, SPAN) + SPAN * Math.floorMod(row, SPAN);
    }

    void invalidate(int worldColumn, int section, int worldRow) {
        int column = worldColumn - (MetalWorld.anchor.x() >> 4), row = worldRow - (MetalWorld.anchor.z() >> 4);
        if (content == Content.NONE || column < left || column >= left + SPAN || row < back || row >= back + SPAN) return;
        columns[slot(column, row)] = Long.MIN_VALUE;
        if (content == Content.BLOCKS && section >= bottom && section < bottom + LAYERS) stale[slot(column, section, row)] = true;
        changed = true;
    }

    void clear() {
        content = Content.NONE;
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

    // The full faces of slabs, stairs and the like, which hold back light in the game as well.
    static int sealedFaces(BlockState state) {
        int faces = 0;
        for (int index = 0; index < FACES.length; index++) {
            if (Shapes.faceShapeOccludes(Shapes.empty(), LightEngine.getOcclusionShape(state, FACES[index]))) faces |= 1 << index;
        }
        return faces;
    }

    private int encode(BlockState state, ClientLevel level) {
        if (state.isAir()) return 0;
        var block = state.getBlock();
        if (state.getLightEmission() > 0) return cell(emissionColor(state, level, position), emitterType(state));
        if (block instanceof BeaconBeamBlock glass) return cell(glass.getColor(), 2);
        if (state.isSolidRender() || state.getLightDampening() >= 15) return cell(0, 1);
        // Water absorption is biome driven. Use the otherwise unused red
        // channel to distinguish open water from immersed vegetation/posts.
        if (state.getFluidState().is(Fluids.WATER)) return cell(block == Blocks.WATER ? 0 : 0xff0000, 3);
        if (state.is(BlockTags.LEAVES)) return cell(0x8ab565, 4);
        return cell(sealedFaces(state) << 16, 0);
    }

    /** Returns whether the cells differ from what the slot holds. Then they follow the others that do in the upload. */
    private boolean read(ClientLevel level, int column, int section, int row, int slot, int others) {
        var chunk = level.getChunkSource().getChunkNow(column, row);
        int index = level.getSectionIndexFromSectionY(section);
        var data = chunk == null || index < 0 || index >= chunk.getSections().length ? null : chunk.getSection(index);
        absent[slot] = chunk == null;
        properties[slot] = 0;
        waterTop[slot] = Integer.MIN_VALUE;
        clearBox(panes, slot * 6);
        long print = 0;
        int blocks = 0;
        if (data == null || data.hasOnlyAir()) {
            Arrays.fill(cells, 0);
        } else {
            PalettedContainerROExtension.of(data.getStates()).sodium$unpack(states);
            // Neighbors are mostly the same block.
            BlockState last = null;
            int value = 0, id = 0;
            for (int place = 0; place < CELLS; place++) {
                int horizontal = place & 15, height = place >> 8, depth = place >> 4 & 15;
                var state = states[place];
                if (state != last) {
                    last = state;
                    id = Block.getId(state);
                    position.set(column * 16 + horizontal, section * 16 + height, row * 16 + depth);
                    value = encode(state, level);
                    if (state.getLightEmission() > 0) properties[slot] |= EMISSION;
                }
                int kind = value >>> 24;
                if (kind == 2) {
                    properties[slot] |= GLASS;
                    extend(panes, slot * 6, horizontal, height, depth, 1);
                } else if (kind == 3) {
                    properties[slot] |= WATER;
                    waterTop[slot] = Math.max(waterTop[slot], section * 16 + height + 1);
                }
                blocks = 31 * blocks + id;
                print = 0x9e3779b97f4a7c15L * (print + value);
                cells[horizontal | height << 4 | depth << 8] = value;
            }
        }
        blockPrints[slot] = blocks;
        print &= Long.MAX_VALUE;
        if (print == cellPrints[slot]) return false;
        cellPrints[slot] = print;
        packed.put(HEADER + others * CELLS, cells);
        return true;
    }

    private static void clearBox(int[] box, int offset) {
        Arrays.fill(box, offset, offset + 3, SIDE);
        Arrays.fill(box, offset + 3, offset + 6, 0);
    }

    private static void extend(int[] box, int offset, int x, int y, int z, int size) {
        box[offset] = Math.min(box[offset], x);
        box[offset + 1] = Math.min(box[offset + 1], y);
        box[offset + 2] = Math.min(box[offset + 2], z);
        box[offset + 3] = Math.max(box[offset + 3], x + size);
        box[offset + 4] = Math.max(box[offset + 4], y + size);
        box[offset + 5] = Math.max(box[offset + 5], z + size);
    }

    /** Where the volume begins, in sections. It moves on when the eye is more than 9 blocks from its middle. */
    static int follow(int low, int span, double eye, boolean fresh) {
        return !fresh && Math.abs(eye - (low * 16 + span * 8)) <= 9 ? low : (int) Math.rint(eye / 16) - span / 2;
    }

    /** How many sections lie between one of them and the middle, along one axis. */
    private static int apart(int index, int span) {
        return index < span / 2 ? span / 2 - 1 - index : index - span / 2;
    }

    void update(long handle, ClientLevel level, Vec3 eye, Content next) {
        if (next == Content.NONE) {
            if (content != Content.NONE) {
                upload(handle, null, null, 0, 0, 0, true);
                clear();
            }
            return;
        }
        boolean fresh = content != next;
        int anchorX = MetalWorld.anchor.x(), anchorZ = MetalWorld.anchor.z();
        double x = eye.x - anchorX, z = eye.z - anchorZ;
        int column = follow(left, SPAN, x, fresh), section = follow(bottom, LAYERS, eye.y, fresh), row = follow(back, SPAN, z, fresh);
        boolean shift = fresh || left != column || back != row || next == Content.BLOCKS && bottom != section;
        if (!shift && !changed) return;
        if (fresh) {
            Arrays.fill(sections, Long.MIN_VALUE);
            Arrays.fill(columns, Long.MIN_VALUE);
            Arrays.fill(cellPrints, -1);
        }
        left = column;
        bottom = section;
        back = row;
        content = next;
        boolean publish = shift, edited = fresh;
        changed = false;
        for (int north = row; north < row + SPAN; north++) {
            for (int east = column; east < column + SPAN; east++) {
                int slot = slot(east, north);
                long key = SectionPos.asLong(east, 0, north);
                if (columns[slot] == key) continue;
                columns[slot] = key;
                publish |= readHeights(level, east * 16, north * 16, anchorX, anchorZ);
            }
        }
        if (content == Content.HEIGHT) {
            if (publish) upload(handle, null, heights, left * 16, bottom * 16, back * 16, edited);
            return;
        }
        int flags = 0, surface = Integer.MIN_VALUE, count = 0, filled = 0;
        clearBox(glass, 0);
        for (int layer = section; layer < section + LAYERS; layer++) {
            for (int north = row; north < row + SPAN; north++) {
                for (int east = column; east < column + SPAN; east++) {
                    int slot = slot(east, layer, north);
                    int lowX = (east - column) * 16, lowY = (layer - section) * 16, lowZ = (north - row) * 16;
                    long key = SectionPos.asLong(east, layer, north);
                    // Next to the eye, water tells how high the surface above it is, and light has to follow any change at once.
                    // Sunlight takes on the color of glass up to 48 blocks away.
                    int apart = Math.max(apart(layer - section, LAYERS), Math.max(apart(east - column, SPAN), apart(north - row, SPAN)));
                    boolean near = apart <= 1;
                    boolean moved = sections[slot] != key;
                    if (moved || stale[slot]) {
                        // What a chunk brings along that was not there yet only comes into reach now.
                        boolean arrives = moved || absent[slot];
                        int blocks = blockPrints[slot];
                        boolean differs = read(level, east + (anchorX >> 4), layer, north + (anchorZ >> 4), slot, filled);
                        if (moved || differs) packed.put(SLOTS + count++, slot | (differs ? FILLED : 0) | (arrives ? 0 : REPLACED)
                                | ((properties[slot] & EMISSION) != 0 ? LAMPS : 0));
                        if (differs) filled++;
                        publish |= differs;
                        edited |= near && !moved && blockPrints[slot] != blocks;
                        sections[slot] = key;
                        stale[slot] = false;
                    }
                    int kinds = properties[slot] & (near ? EMISSION | GLASS | WATER : apart <= 3 ? EMISSION | GLASS : EMISSION);
                    flags |= kinds;
                    if (near) surface = Math.max(surface, waterTop[slot]);
                    if ((kinds & GLASS) != 0) {
                        int pane = slot * 6;
                        extend(glass, 0, lowX + panes[pane], lowY + panes[pane + 1], lowZ + panes[pane + 2], 0);
                        extend(glass, 0, lowX + panes[pane + 3], lowY + panes[pane + 4], lowZ + panes[pane + 5], 0);
                    }
                }
            }
        }
        if (!publish && !edited) return;
        packed.put(PANES, glass).put(COUNT, count).put(FLAGS, flags).put(WATER_TOP, surface);
        upload(handle, volume, heights, left * 16, bottom * 16, back * 16, edited);
    }

    private boolean readHeights(ClientLevel level, int lowX, int lowZ, int anchorX, int anchorZ) {
        boolean differs = false;
        for (int z = lowZ; z < lowZ + 16; z++) {
            for (int x = lowX; x < lowX + 16; x++) {
                float height = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x + anchorX, z + anchorZ);
                int offset = (Math.floorMod(x, SIDE) + SIDE * Math.floorMod(z, SIDE)) * Float.BYTES;
                if (heights.getFloat(offset) == height) continue;
                heights.putFloat(offset, height);
                differs = true;
            }
        }
        return differs;
    }

    private static native void upload(long handle, ByteBuffer volume, ByteBuffer heights, int left, int bottom, int back,
                                      boolean edited);
}
