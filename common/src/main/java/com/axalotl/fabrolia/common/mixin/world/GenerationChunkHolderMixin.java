package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.WorkerChunkCache;
import net.minecraft.server.level.GenerationChunkHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Checked FULL can disappear after setTicketLevel but before updateFutures. */
@Mixin(GenerationChunkHolder.class)
public abstract class GenerationChunkHolderMixin {
    @Inject(method = "updateHighestAllowedStatus", at = @At("HEAD"))
    private void fabrolia$beginAllowedChange(CallbackInfo ci) {
        WorkerChunkCache.beginTransition(((GenerationChunkHolder) (Object) this).getPos().pack());
    }

    @Inject(method = "updateHighestAllowedStatus", at = @At("RETURN"))
    private void fabrolia$endAllowedChange(CallbackInfo ci) {
        WorkerChunkCache.endTransition(((GenerationChunkHolder) (Object) this).getPos().pack());
    }
}
