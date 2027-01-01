package com.axalotl.fabrolia.common.mixin.c2me;

import com.axalotl.fabrolia.common.regions.WorkerChunkCache;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Revoke cached status and future answers before the change, including a cancelled downgrade. */
@Pseudo
@Mixin(targets = "com.ishland.flowsched.scheduler.ItemHolder", remap = false)
public abstract class FabroliaC2meHolderStatusTransitionMixin {

    @Shadow
    @Final
    private Object key;

    @Inject(method = "setStatus", at = @At("HEAD"), require = 1, allow = 1, remap = false)
    private void fabrolia$beginStatusTransition(CallbackInfoReturnable<Boolean> cir) {
        if (this.key instanceof ChunkPos pos) WorkerChunkCache.beginTransition(pos.pack());
    }

    @Inject(method = "setStatus", at = @At("RETURN"), require = 1, remap = false)
    private void fabrolia$endStatusTransition(CallbackInfoReturnable<Boolean> cir) {
        if (this.key instanceof ChunkPos pos) WorkerChunkCache.endTransition(pos.pack());
    }
}
