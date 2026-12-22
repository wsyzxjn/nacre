package dev.nacre;

import java.nio.ByteBuffer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

public final class SceneLights {
    private static final int LIMIT = 8;
    private static final int STRIDE = 32;
    public static final int BYTES = 16 + LIMIT * STRIDE;
    private final double[] priority = new double[LIMIT];
    private final ByteBuffer data;
    private int count;
    private int handSlot = -1;
    private boolean enabled;

    SceneLights(ByteBuffer data) {
        this.data = data;
    }

    public void begin() {
        enabled = VisualOptions.current().advanced().contains(VisualProfile.Feature.DYNAMIC_LIGHTS);
        count = 0;
        handSlot = -1;
    }

    boolean hasSources() {
        return count > 0;
    }

    boolean castsShadows() {
        return hasSources() && VisualOptions.current().advanced().contains(VisualProfile.Feature.LOCAL_SHADOWS);
    }

    boolean reaches(Entity entity) {
        for (int slot = 0; slot < count; ++slot) {
            int offset = 16 + slot * STRIDE;
            float range = data.getFloat(offset + 12) + entity.getBbWidth();
            if (entity.distanceToSqr(data.getFloat(offset), data.getFloat(offset + 4), data.getFloat(offset + 8))
                    <= range * range) return true;
        }
        return false;
    }

    static BlockState emitter(Item item) {
        if (item instanceof BlockItem block) return block.getBlock().defaultBlockState();
        return (item == Items.LAVA_BUCKET ? Blocks.LAVA : Blocks.AIR).defaultBlockState();
    }

    public static int emission(ItemStack stack) {
        return stack.isEmpty() ? 0 : emitter(stack.getItem()).getLightEmission();
    }

    static float packExtent(float clearance, float radius) {
        int clearBits = Math.clamp(Math.round(clearance * 1000f), 0, 4095);
        int radiusBits = Math.clamp(Math.round(radius * 4000f), 0, 4095);
        return (float) ((clearBits << 12) | radiusBits);
    }

    int reserve(double score, boolean held) {
        int slot = count;
        if (count == LIMIT) {
            slot = 0;
            for (int index = 1; index < LIMIT; index++) {
                if (priority[index] < priority[slot]) slot = index;
            }
            if (priority[slot] >= score) return -1;
        } else {
            ++count;
        }
        priority[slot] = score;
        if (held) handSlot = slot;
        else if (slot == handSlot) handSlot = -1;
        return slot;
    }

    void writeHeader(boolean firstPerson) {
        // The first-person lamp sits next to the eye and would tint every fog ray.
        int fogMask = (1 << count) - 1;
        if (firstPerson && handSlot >= 0) fogMask &= ~(1 << handSlot);
        data.putInt(0, count).putInt(4, fogMask);
    }

    public void finish(LevelRenderState level) {
        writeHeader(level.cameraRenderState.isFirstPerson);
        var player = level.playerRenderState.avatarRenderState;
        if (!enabled || !level.cameraRenderState.isFirstPerson || player == null || player.isSpectator) return;
        var hands = level.playerRenderState.firstPersonHandsAndItems;
        int source = Math.max(emission(hands.mainHandItem), emission(hands.offHandItem));
        if (source > LightCoordsUtil.block(player.lightCoords))
            player.lightCoords = LightCoordsUtil.withBlock(player.lightCoords, source);
    }

    public void consider(Entity entity, double eyeX, double eyeY, double eyeZ, float partial) {
        if (!enabled || entity.isSpectator()) return;
        double distance = entity.distanceToSqr(eyeX, eyeY, eyeZ);
        if (distance > 48 * 48) return;
        ItemStack stack = ItemStack.EMPTY;
        int level = 0;
        boolean burning = entity.displayFireAnimation();
        if (burning) {
            level = Blocks.FIRE.defaultBlockState().getLightEmission();
        } else if (entity instanceof LivingEntity living) {
            stack = living.getMainHandItem();
            level = emission(stack);
            var other = living.getOffhandItem();
            int secondary = emission(other);
            if (secondary > level) {
                level = secondary;
                stack = other;
            }
        } else if (entity instanceof ItemEntity item) {
            stack = item.getItem();
            level = emission(stack);
        }
        if (level <= 0) return;
        int slot = reserve(level * level / (1 + distance), entity instanceof LocalPlayer && !burning);
        if (slot < 0) return;
        var point = entity.getPosition(partial);
        float height = entity instanceof ItemEntity ? 0.25f : 0.72f * entity.getEyeHeight();
        var state = burning ? Blocks.FIRE.defaultBlockState() : emitter(stack.getItem());
        int color = LightVolume.emissionColor(state, entity.level(), entity.blockPosition());
        int offset = 16 + slot * STRIDE;
        Sampling.vector(data, offset, MetalWorld.anchor.localX(point.x), (float) point.y + height,
                MetalWorld.anchor.localZ(point.z), level);
        Sampling.vector(data, offset + 16, (color >> 16 & 255) / 255f, (color >> 8 & 255) / 255f, (color & 255) / 255f,
                packExtent(entity instanceof ItemEntity ? 0.26f : 0.8f * entity.getBbWidth(), LightVolume.emitterSize(state) / 24f));
    }
}
