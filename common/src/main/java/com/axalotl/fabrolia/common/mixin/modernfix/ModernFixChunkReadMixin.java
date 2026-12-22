package com.axalotl.fabrolia.common.mixin.modernfix;

import com.axalotl.fabrolia.common.regions.ChunkPromotionScope;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

/** Only requests made by the promoting thread may see its unfinished chunk. */
@Mixin(ServerChunkCache.class)
abstract class ModernFixChunkReadMixin {
    @Shadow @Final private ServerLevel level;
    @Shadow @Final private Thread mainThread;

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)"
            + "Lnet/minecraft/world/level/chunk/ChunkAccess;", at = @At("HEAD"), cancellable = true)
    private void fabrolia$readDuringPromotion(int x, int z, ChunkStatus status, boolean load,
                                              CallbackInfoReturnable<ChunkAccess> cir) {
        if (Thread.currentThread() != mainThread || status != ChunkStatus.FULL) return;
        LevelChunk chunk = ChunkPromotionScope.lookup(level, ChunkPos.pack(x, z));
        if (chunk != null) cir.setReturnValue(chunk);
    }

    // A post-load hook can also join its own public future. Give the caller a
    // private result, never the shared future or the bridge's getChunkFutureMainThread.
    @Inject(method = "getChunkFuture", at = @At("HEAD"), cancellable = true)
    private void fabrolia$futureDuringPromotion(int x, int z, ChunkStatus status, boolean load,
            CallbackInfoReturnable<CompletableFuture<ChunkResult<ChunkAccess>>> cir) {
        if (Thread.currentThread() != mainThread || status != ChunkStatus.FULL) return;
        LevelChunk chunk = ChunkPromotionScope.lookup(level, ChunkPos.pack(x, z));
        if (chunk != null) cir.setReturnValue(CompletableFuture.completedFuture(ChunkResult.of(chunk)));
    }

    @Inject(method = "getChunkNow", at = @At("HEAD"), cancellable = true)
    private void fabrolia$peekDuringPromotion(int x, int z, CallbackInfoReturnable<LevelChunk> cir) {
        if (Thread.currentThread() != mainThread) return;
        LevelChunk chunk = ChunkPromotionScope.lookup(level, ChunkPos.pack(x, z));
        if (chunk != null) cir.setReturnValue(chunk);
    }
}
