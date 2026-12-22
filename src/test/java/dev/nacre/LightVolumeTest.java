package dev.nacre;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LightVolumeTest {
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
        for (int origin = -8; origin < 8; origin++) {
            var slots = new HashSet<Integer>();
            for (int column = origin; column < origin + 3; column++)
                for (int layer = -1; layer <= 1; layer++)
                    for (int row = -origin; row < 3 - origin; row++) {
                        int slot = LightVolume.slot(column, layer, row);
                        assertTrue(slot >= 0 && slot < 27);
                        assertTrue(slots.add(slot));
                        assertEquals(slot, LightVolume.slot(column + 3, layer - 3, row + 6));
                    }
        }
    }

    @Test void lampColorAndTypeHaveDistinctChannels() {
        assertEquals(0x1f0fe6b4, LightVolume.cell(0xb4e60f, 31));
        assertEquals(0x02dd1177, LightVolume.cell(0xff7711dd, 2));
    }
}
