package dev.nacre.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.List;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.MovingBlockFeatureRenderer;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(MovingBlockFeatureRenderer.class)
abstract class MovingBlockMixin extends RenderTypeFeatureRenderer<MovingBlockFeatureRenderer.Submit> {
    @Unique private static boolean nacre$needsWarmup =
            Boolean.parseBoolean(System.getProperty("nacre.prewarmMovingBlocks", "true"));

    @Override
    public void beginPrepare(FeatureFrameContext context) {
        if (!nacre$needsWarmup || !RenderSystem.getDevice().getDeviceInfo().name().startsWith("Apple M")) return;
        buildGroup(context, List.of());
        nacre$needsWarmup = false;
    }
}
