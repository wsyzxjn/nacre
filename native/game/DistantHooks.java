package dev.nacre.mixin;

import dev.nacre.MetalWorld;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientChunkCache.class)
abstract class DistantChunkHook {
    @Shadow @Final private ClientLevel level;

    @Inject(method = "replaceWithPacketData", at = @At("RETURN"))
    private void nacre$onChunkLoaded(int x, int z, ClientboundLevelChunkPacketData data,
                                     CallbackInfoReturnable<LevelChunk> callback) {
        LevelChunk chunk = callback.getReturnValue();
        if (chunk != null) MetalWorld.distant.onChunkLoaded(level, chunk);
    }

    @Inject(method = "onLightUpdate", at = @At("RETURN"))
    private void nacre$onLightUpdate(LightLayer layer, SectionPos pos, CallbackInfo callback) {
        MetalWorld.distant.markChunkDirty(level, pos.x(), pos.z());
    }
}

@Mixin(ClientLevel.class)
abstract class DistantBlockHook {
    @Inject(method = "setServerVerifiedBlockState", at = @At("RETURN"))
    private void nacre$onServerBlock(BlockPos pos, BlockState state, int flags, CallbackInfo callback) {
        MetalWorld.distant.markChunkDirty((ClientLevel) (Object) this, pos.getX() >> 4, pos.getZ() >> 4);
    }

    @Inject(method = "sendBlockUpdated", at = @At("RETURN"))
    private void nacre$onBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo callback) {
        if (oldState != newState) {
            MetalWorld.distant.markChunkDirty((ClientLevel) (Object) this, pos.getX() >> 4, pos.getZ() >> 4);
        }
    }
}
