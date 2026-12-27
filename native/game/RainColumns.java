package dev.nacre.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.nacre.SceneMotion;
import dev.nacre.VisualOptions;
import dev.nacre.VisualProfile;
import java.nio.ByteBuffer;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(WeatherEffectRenderer.class)
abstract class RainColumns {
    // 26.4 appends snow after the rain quads. Preserve the original column
    // feet, precipitation heights, animation, and per-column light levels.
    @ModifyArg(method = "prepare", index = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/WeatherEffectRenderer;uploadVertexBuffer(Ljava/nio/ByteBuffer;)V"))
    private ByteBuffer nacre$wind(ByteBuffer source, @Local(argsOnly = true) WeatherRenderState weather) {
        if (!weather.rainColumns.isEmpty() && VisualOptions.current().advanced().contains(VisualProfile.Feature.STORM_CLOUDS))
            SceneMotion.shapeRain(source, weather.rainColumns.size(), weather.radius, weather.intensity);
        return source;
    }
}
