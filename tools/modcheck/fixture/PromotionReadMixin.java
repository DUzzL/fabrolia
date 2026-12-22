package com.axalotl.fabrolia.modcheck.mixin;

import com.axalotl.fabrolia.common.regions.ChunkPromotionScope;
import com.axalotl.fabrolia.modcheck.ModCheck;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A mod reading its own chunk during post-load must not wait on its own completion. */
@Mixin(LevelChunk.class)
abstract class PromotionReadMixin {
    @Inject(method = "runPostLoad", at = @At("HEAD"), require = 1)
    private void modcheck$reentrantRead(CallbackInfo ci) {
        LevelChunk chunk = (LevelChunk) (Object) this;
        if (!(chunk.getLevel() instanceof ServerLevel level) || ModCheck.promotionObserved) return;
        var pos = chunk.getPos();
        if (ChunkPromotionScope.lookup(level, pos.pack()) != chunk) return;
        var source = level.getChunkSource();
        if (source.getChunkNow(pos.x(), pos.z()) != chunk) {
            throw new IllegalStateException("Post-load cannot see the promoting chunk");
        }
        var result = source.getChunkFuture(pos.x(), pos.z(), ChunkStatus.FULL, true).getNow(null);
        if (result == null || result.orElse(null) != chunk) {
            throw new IllegalStateException("Post-load would block on its own FULL future");
        }
        ModCheck.promotionObserved = true;
    }
}
