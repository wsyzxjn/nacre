package preview.mixin;

import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.entity.ItemEntityRenderer;
import net.minecraft.client.renderer.entity.state.ItemEntityRenderState;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import preview.Rig;

// Camera application at the existing RenderBench injection point.
@Mixin(Camera.class)
abstract class Track {
    @Shadow protected abstract void setPosition(double x, double y, double z);
    @Shadow protected abstract void setRotation(float yaw, float pitch);
    @Inject(method = "update(Lnet/minecraft/client/DeltaTracker;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;alignWithEntity(F)V",
                    shift = At.Shift.AFTER))
    private void preview$move(CallbackInfo ci) throws java.io.IOException {
        var p = Rig.pose();
        if (p != null) {
            setPosition(p.x(), p.y(), p.z());
            setRotation(p.yaw(), p.pitch());
        }
    }
}

@Mixin(GameRenderer.class)
abstract class Record {
    @Inject(method = "render()V", at = @At("HEAD"))
    private void preview$timing(CallbackInfo ci) {
        Rig.clock((GameRenderer) (Object) this);
    }
    @Inject(method = "render()V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V"))
    private void preview$read(CallbackInfo ci) throws java.io.IOException {
        Rig.take((GameRenderer) (Object) this);
    }
}

@Mixin(Window.class)
abstract class Screen {
    @Inject(method = "show()V", at = @At("HEAD"), cancellable = true)
    private void preview$offscreen(CallbackInfo ci) {
        if (Boolean.getBoolean("preview.hidden"))
            ci.cancel();
    }
}

// Isolated capture client only. The benchmarks never load this jar.
@org.spongepowered.asm.mixin.Pseudo
@Mixin(targets = "net.irisshaders.iris.uniforms.SystemTimeUniforms$Timer", remap = false)
abstract class FilmTimer {
    @Shadow private float frameTimeCounter;
    @Shadow private float lastFrameTime;
    @Inject(method = "beginFrame(J)V", at = @At("RETURN"), remap = false)
    private void preview$clock(long timeNanos, CallbackInfo ci) {
        double seconds = Rig.filmSeconds();
        if (seconds < 0)
            return;
        frameTimeCounter = (float) seconds;
        lastFrameTime = 1f / 60f;
        Rig.sampled(frameTimeCounter, lastFrameTime);
    }
}

// Vanilla chooses a random spin and bob for every spawn. Give only the tracked prop
// a fixed animation phase so its close-up lands at the same height on every take.
@Mixin(ItemEntityRenderer.class)
abstract class Lantern {
    @Inject(method = "extractRenderState(Lnet/minecraft/world/entity/item/ItemEntity;Lnet/minecraft/client/"
                     + "renderer/entity/state/ItemEntityRenderState;F)V",
            at = @At("RETURN"))
    private void preview$phase(ItemEntity item, ItemEntityRenderState state, float partial, CallbackInfo ci) {
        if (Rig.filmingLantern(item)) {
            state.ageInTicks = 0;
            state.bobOffset = -0.35f;
        }
    }
}

// Capture-only tap. Observe the actual dynamic sources sent to Nacre, including colour and level.
@org.spongepowered.asm.mixin.Pseudo
@Mixin(targets = "dev.nacre.SceneLights", remap = false)
abstract class LightReadback {
    @Shadow @org.spongepowered.asm.mixin.Final private java.nio.ByteBuffer data;
    @Inject(method = "writeHeader(Z)V", at = @At("RETURN"), remap = false)
    private void preview$lights(boolean firstPerson, CallbackInfo ci) {
        Rig.lights(data);
    }
}
