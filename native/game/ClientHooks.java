package dev.nacre.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.platform.FramerateLimitTracker;
import com.mojang.blaze3d.platform.InputConstants;
import dev.nacre.VisualScreen;
import dev.nacre.metal.Pacing;
import dev.nacre.metal.DeviceLine;
import java.util.Map;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.client.gui.components.debug.DebugScreenEntryList;
import net.minecraft.client.gui.components.debug.DebugScreenEntryStatus;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.sounds.SoundEngineExecutor;
import net.minecraft.core.Registry;
import net.minecraft.core.WritableRegistry;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(KeyboardHandler.class)
abstract class VisualShortcut {
    @Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
    private void nacre$show(long window, int action, KeyEvent key, CallbackInfo ci) {
        if (key.key() == InputConstants.KEY_I && key.modifiers() == 0 && action == 1 && !key.repeat()) {
            var client = Minecraft.getInstance();
            if (client.level != null && client.gui.screen() == null) {
                VisualScreen.open(null);
                ci.cancel();
            }
        }
    }
}

@Mixin(DebugScreenEntries.class)
abstract class EntryRegistration {
    @Inject(method = "bootstrap", at = @At("RETURN"))
    private static void nacre$register(WritableRegistry<DebugScreenEntry> registry, CallbackInfo ci) {
        Registry.register(registry, DeviceLine.KEY, new DeviceLine());
    }
}

@Mixin(DebugScreenEntryList.class)
abstract class EntryVisibility {
    @Shadow @Final private Map<ResourceKey<DebugScreenEntry>,DebugScreenEntryStatus> allStatuses;

    @Inject(method = "resetStatuses", at = @At("RETURN"))
    private void nacre$showDevice(CallbackInfo ci) {
        allStatuses.putIfAbsent(DeviceLine.KEY, DebugScreenEntryStatus.IN_OVERLAY);
    }
}

@Mixin(FramerateLimitTracker.class)
abstract class LimitHook {
    @ModifyReturnValue(method = "getFramerateLimit", at = @At("RETURN"))
    private int nacre$limit(int limit) { return Pacing.limit(limit); }
}

@Mixin(NoiseBasedChunkGenerator.class)
abstract class ChunkLoadHook {
    @Inject(method = "buildTerrain", at = @At("HEAD"), require = 0)
    private void nacre$chunkLoad(CallbackInfoReturnable<?> ci) { Pacing.generatedTerrain(); }
}

@Mixin(SoundEngineExecutor.class)
abstract class SoundPriority {
    @Unique private boolean nacre$prioritized;
    @Inject(method = {"run", "waitForTasks"}, at = @At("HEAD"), require = 0)
    private void nacre$audio(CallbackInfo ci) {
        if (!nacre$prioritized) nacre$prioritized = Pacing.audioPriority();
    }
}
