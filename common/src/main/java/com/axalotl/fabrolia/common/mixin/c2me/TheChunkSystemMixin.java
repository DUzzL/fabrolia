package com.axalotl.fabrolia.common.mixin.c2me;

import com.axalotl.fabrolia.api.fastutil.Long2IntConcurrentHashMap;
import com.axalotl.fabrolia.common.regions.WorkerChunkCache;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import net.minecraft.server.level.ChunkHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.ishland.c2me.rewrites.chunksystem.common.TheChunkSystem", remap = false)
public class TheChunkSystemMixin {

    // chunkAbsent reads the managed ticket, not ItemHolder's effective target.
    @Inject(method = "vanillaIf$setLevel", at = @At("HEAD"), remap = false)
    private void fabrolia$beginLevel(long key, int level, CallbackInfoReturnable<ChunkHolder> cir) {
        WorkerChunkCache.beginTransition(key);
    }

    @Inject(method = "vanillaIf$setLevel", at = @At("RETURN"), remap = false)
    private void fabrolia$endLevel(long key, int level, CallbackInfoReturnable<ChunkHolder> cir) {
        WorkerChunkCache.endTransition(key);
    }

    @Mutable
    @Shadow
    private Long2IntMap managedTickets;

    @Inject(method = "<init>", at = @At("TAIL"), remap = false)
    private void fabrolia$replaceManagedTickets(CallbackInfo ci) {
        int defaultVal = this.managedTickets.defaultReturnValue();
        Long2IntConcurrentHashMap concurrent = new Long2IntConcurrentHashMap();
        concurrent.defaultReturnValue(defaultVal);
        concurrent.putAll(this.managedTickets);
        this.managedTickets = concurrent;
    }
}