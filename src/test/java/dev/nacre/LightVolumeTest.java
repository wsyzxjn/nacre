package dev.nacre;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LightVolumeTest {
    @Test void rainLeansButLandingPositionsLightAndSnowAreUnchanged() {
        var format = DefaultVertexFormat.PARTICLE;
        int stride = format.getVertexSize();
        int position = format.getElement("Position").offset();
        int color = format.getElement("Color").offset();
        int light = format.getElement("UV2").offset();
        var mesh = ByteBuffer.allocateDirect(16 * stride).order(ByteOrder.nativeOrder());
        for (int i = 0; i < 16; ++i) {
            int base = i * stride;
            mesh.putFloat(base + position, i / 4 == 2 ? 9f : 2f);
            mesh.putFloat(base + position + 4, i % 4 < 2 ? -2f : 5f);
            mesh.putInt(base + color, -1);
            mesh.putInt(base + light, i / 4 == 1 ? 0 : LightCoordsUtil.FULL_SKY);
        }
        SceneMotion.shapeRain(mesh, 3, 10f, 1f);
        assertEquals(2f, mesh.getFloat(position));
        assertTrue(mesh.getFloat(2 * stride + position) < 2f);
        int opacity = Byte.toUnsignedInt(mesh.get(color + 3));
        assertTrue(opacity > Byte.toUnsignedInt(mesh.get(4 * stride + color + 3)));
        assertTrue(opacity > Byte.toUnsignedInt(mesh.get(8 * stride + color + 3)));
        assertEquals(LightCoordsUtil.FULL_SKY, mesh.getInt(light));
        assertEquals(-1, mesh.getInt(14 * stride + color));
        assertEquals(2f, mesh.getFloat(14 * stride + position));
    }

    @Test void wetGroundBuildsUpThenDriesWithoutOvershoot() {
        float damp = SceneMotion.moisture(0f, 1f, 50f, 0.8f, 0.6f);
        assertEquals(0.5f, damp);
        assertEquals(1f, SceneMotion.moisture(damp, 1f, 400f, 0.8f, 0.6f));
        float humid = SceneMotion.moisture(1f, 0f, 180f, 0.4f, 0.9f);
        float arid = SceneMotion.moisture(1f, 0f, 180f, 1.7f, 0.1f);
        assertTrue(humid > arid && humid < 1f && arid > 0f);
        assertEquals(humid, SceneMotion.moisture(humid, 0f, 0f, 0.4f, 0.9f));
        assertEquals(0f, SceneMotion.moisture(humid, 0f, 2000f, 0.4f, 0.9f));
    }

    @Test void localMaterialTagsDistinguishRailAndBallast() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        assertEquals(TerrainMaterial.RAIL, TerrainMaterial.block(Blocks.RAIL.defaultBlockState()));
        assertEquals(TerrainMaterial.GRAVEL, TerrainMaterial.block(Blocks.GRAVEL.defaultBlockState()));
        assertEquals(TerrainMaterial.WOOD, TerrainMaterial.block(Blocks.OAK_PLANKS.defaultBlockState()));
    }

    @Test void portableAndPlacedEmittersShareStrengthAndColor() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var emitters = Map.of(Items.TORCH, Blocks.WALL_TORCH, Items.SOUL_TORCH, Blocks.SOUL_WALL_TORCH,
                Items.REDSTONE_TORCH, Blocks.REDSTONE_WALL_TORCH, Items.SEA_LANTERN, Blocks.SEA_LANTERN,
                Items.END_ROD, Blocks.END_ROD, Items.LAVA_BUCKET, Blocks.LAVA);
        emitters.forEach((item, block) -> {
            var held = SceneLights.emitter(item);
            var placed = block.defaultBlockState();
            assertTrue(placed.getLightEmission() > 0);
            assertEquals(placed.getLightEmission(), held.getLightEmission());
            int type = LightVolume.emitterType(placed);
            assertEquals(16 + held.getLightEmission(), type & 31);
            assertEquals(LightVolume.emitterSize(held), (type >>> 5) + 1);
            assertTrue(type <= 255);
            assertEquals(LightVolume.emissionColor(placed, EmptyBlockGetter.INSTANCE, BlockPos.ZERO),
                    LightVolume.emissionColor(held, EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
        });
        assertEquals(0, SceneLights.emission(ItemStack.EMPTY));
    }

    @Test void firstPersonHandLightsSurfacesButNotFog() {
        var data = ByteBuffer.allocateDirect(SceneLights.BYTES).order(ByteOrder.nativeOrder());
        var lights = new SceneLights(data);
        lights.reserve(8, true);
        lights.writeHeader(true);
        assertEquals(1, data.getInt(0));
        assertEquals(0, data.getInt(4));
        lights.writeHeader(false);
        assertEquals(1, data.getInt(4));
    }

    @Test void fogMaskFollowsTheHandSlotThroughLightReplacement() {
        var data = ByteBuffer.allocateDirect(SceneLights.BYTES).order(ByteOrder.nativeOrder());
        var lights = new SceneLights(data);
        lights.reserve(8, false);
        int hand = lights.reserve(2, true);
        lights.writeHeader(true);
        assertEquals(2, data.getInt(0));
        assertEquals(0b01, data.getInt(4));
        lights.writeHeader(false);
        assertEquals(0b11, data.getInt(4));

        for (int i = 2; i < 8; ++i) lights.reserve(4, false);
        assertEquals(-1, lights.reserve(1, false));
        lights.writeHeader(true);
        assertEquals(0xff & ~(1 << hand), data.getInt(4));
        assertEquals(hand, lights.reserve(3, false));
        lights.writeHeader(true);
        assertEquals(8, data.getInt(0));
        assertEquals(0xff, data.getInt(4));
    }

    @Test void heightQueriesDoNotRequireScanningSections() {
        var basic = VisualProfile.DEFAULT.selectPreset(VisualProfile.Quality.ULTRA);
        assertEquals(LightVolume.Content.NONE, LightVolume.required(basic, false, false));
        for (var feature : new VisualProfile.Feature[]{VisualProfile.Feature.WET_SURFACES,
                VisualProfile.Feature.WATER_WAKES, VisualProfile.Feature.VOLUME_LIGHT}) {
            var profile = basic.toggle(feature);
            assertEquals(LightVolume.Content.HEIGHT, LightVolume.required(profile, false, false));
            assertEquals(LightVolume.Content.HEIGHT, LightVolume.required(profile, true, false));
            var colored = profile.toggle(VisualProfile.Feature.BLOCK_LIGHTS);
            assertEquals(LightVolume.Content.BLOCKS, LightVolume.required(colored, false, false));
        }
        var water = basic.toggle(VisualProfile.Feature.WATER_OPTICS);
        var localFog = basic.toggle(VisualProfile.Feature.VOLUME_LIGHT).toggle(VisualProfile.Feature.DYNAMIC_LIGHTS);
        assertEquals(LightVolume.Content.HEIGHT, LightVolume.required(localFog, false, false));
        assertEquals(LightVolume.Content.BLOCKS, LightVolume.required(localFog, false, true));
        assertEquals(LightVolume.Content.NONE, LightVolume.required(water, false, false));
        assertEquals(LightVolume.Content.BLOCKS, LightVolume.required(water, true, false));
        for (var feature : new VisualProfile.Feature[]{VisualProfile.Feature.MULTI_BOUNCE,
                VisualProfile.Feature.PATH_LIGHT, VisualProfile.Feature.PHOTO_ACCUMULATION})
            assertEquals(LightVolume.Content.BLOCKS, LightVolume.required(basic.toggle(feature), false, false));
    }

    @Test void movingAcrossTheOriginDoesNotAliasActiveSections() {
        int span = LightVolume.SPAN, layers = LightVolume.LAYERS;
        for (int origin = -8; origin < 8; origin++) {
            var slots = new HashSet<Integer>();
            for (int column = origin; column < origin + span; column++)
                for (int layer = origin; layer < origin + layers; layer++)
                    for (int row = -origin; row < span - origin; row++) {
                        int slot = LightVolume.slot(column, layer, row);
                        assertTrue(slot >= 0 && slot < span * layers * span);
                        assertTrue(slots.add(slot));
                        assertEquals(slot, LightVolume.slot(column + span, layer - layers, row + 2 * span));
                    }
        }
    }

    @Test void theEyeStaysCloseToTheMiddle() {
        for (int span : new int[]{LightVolume.SPAN, LightVolume.LAYERS}) {
            int low = LightVolume.follow(0, span, -300.5, true), moves = 0;
            for (double eye = -300.5; eye < 300; eye += 0.25) {
                int next = LightVolume.follow(low, span, eye, false);
                if (next != low) moves++;
                low = next;
                assertTrue(Math.abs(eye - (low * 16 + span * 8)) <= 9);
                // Turning back at once does not move it again.
                assertEquals(low, LightVolume.follow(low, span, eye - 0.5, false));
            }
            assertEquals(38, moves, 1);
        }
    }

    @Test void slabsAndStairsHoldBackLightWithTheirFullFaces() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var slab = Blocks.OAK_SLAB.defaultBlockState();
        int up = 1 << 2, down = 1 << 3, south = 1 << 4, north = 1 << 5;
        assertEquals(down, LightVolume.sealedFaces(slab.setValue(BlockStateProperties.SLAB_TYPE, SlabType.BOTTOM)));
        assertEquals(up, LightVolume.sealedFaces(slab.setValue(BlockStateProperties.SLAB_TYPE, SlabType.TOP)));
        var stairs = Blocks.OAK_STAIRS.defaultBlockState();
        assertEquals(down | north, LightVolume.sealedFaces(stairs.setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH)));
        assertEquals(down | south, LightVolume.sealedFaces(stairs.setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.SOUTH)));
        for (var open : new Block[]{Blocks.AIR, Blocks.OAK_FENCE, Blocks.IRON_BARS, Blocks.SHORT_GRASS, Blocks.OAK_DOOR})
            assertEquals(0, LightVolume.sealedFaces(open.defaultBlockState()));
    }

    @Test void lampColorAndTypeHaveDistinctChannels() {
        assertEquals(0x1f0fe6b4, LightVolume.cell(0xb4e60f, 31));
        assertEquals(0x02dd1177, LightVolume.cell(0xff7711dd, 2));
    }
}
