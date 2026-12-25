package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.api.utils.ConcurrentCollections;
import com.axalotl.fabrolia.api.fastutil.ConcurrentLongLinkedOpenHashSet;
import com.axalotl.fabrolia.common.regions.CompletedSimulationView;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.LongConsumer;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.SimulationChunkTracker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.invoke.VarHandle;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Mixin(DistanceManager.class)
public abstract class DistanceManagerMixin {

    @Shadow @Final @Mutable
    protected Set<ChunkHolder> chunksToUpdateFutures = ConcurrentCollections.newHashSet();

    @Shadow @Final @Mutable
    private LongSet ticketsToRelease = new ConcurrentLongLinkedOpenHashSet();

    @Shadow @Final
    private SimulationChunkTracker simulationChunkTracker;

    // Read completed-wave simulation snapshots (CompletedSimulationView) so workers never
    // observe transient mid-wave levels or removals during propagation.

    @Inject(method = "inEntityTickingRange", at = @At("HEAD"), cancellable = true)
    private void fabrolia$completedEntityTicking(long key, CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(ChunkLevel.isEntityTicking(
                ((CompletedSimulationView) this.simulationChunkTracker).fabrolia$completedLevel(key)));
    }

    @Inject(method = "inBlockTickingRange", at = @At("HEAD"), cancellable = true)
    private void fabrolia$completedBlockTicking(long key, CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(ChunkLevel.isBlockTicking(
                ((CompletedSimulationView) this.simulationChunkTracker).fabrolia$completedLevel(key)));
    }

    @Inject(method = "getChunkLevel", at = @At("HEAD"), cancellable = true)
    private void fabrolia$completedChunkLevel(long key, boolean simulation, CallbackInfoReturnable<Integer> cir) {
        if (simulation) {
            cir.setReturnValue(
                    ((CompletedSimulationView) this.simulationChunkTracker).fabrolia$completedLevel(key));
        }
    }

    /** Parameter must be fastutil's {@link LongConsumer} to match vanilla's mixin descriptor. */
    @Inject(method = "forEachEntityTickingChunk", at = @At("HEAD"), cancellable = true)
    private void fabrolia$forEachCompletedEntityTicking(LongConsumer consumer, CallbackInfo ci) {
        ((CompletedSimulationView) this.simulationChunkTracker).fabrolia$completedLevels()
                .forEach(ChunkLevel::isEntityTicking, consumer);
        ci.cancel();
    }

    /**
     * Drop eager propagation waves from proximity readers so workers never drive the propagator
     * or convoy behind ChunkMap's monitor; waves run on main in {@code runAllUpdates}.
     * Uses {@code @Coerce Object} because {@code FixedPlayerDistanceChunkTracker} is private.
     */
    @WrapOperation(
            method = {"hasPlayersNearby", "getNaturalSpawnChunkCount", "getSpawnCandidateChunks"},
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/DistanceManager$FixedPlayerDistanceChunkTracker;runAllUpdates()V"))
    private void fabrolia$noEagerWaveOnReads(@Coerce Object tracker, Operation<Void> original) {
        // Deliberately no-op: readers never drive the propagator; runAllUpdates runs on main.
    }

    // Seqlock for settled proximity reads: because readers no longer drain waves, a mid-wave or
    // queued tracker can return a false negative (e.g. mid-wave removal at levelCount-1), which
    // LocalMobCapCalculator caches for the whole spawn pass. Return DEFAULT (level 8) unless no
    // writer is active, no update is queued, and the epoch is unchanged around the level read.
    // Writers are addPlayer/removePlayer update() calls and runAllUpdates(ChunkMap).

    @Unique
    private final AtomicLong fabrolia$proximityEpoch = new AtomicLong();

    @Unique
    private final AtomicInteger fabrolia$proximityWriters = new AtomicInteger();

    /** An update was enqueued that no completed wave has propagated yet. */
    @Unique
    private volatile boolean fabrolia$proximityQueued;

    /**
     * Increment writers before epoch so a reader seeing zero writers either sees the epoch move or reads pre-write
     * state.
     */
    @Unique
    private long fabrolia$beginProximityWrite() {
        this.fabrolia$proximityWriters.incrementAndGet();
        return this.fabrolia$proximityEpoch.incrementAndGet();
    }

    @Unique
    private void fabrolia$endProximityWrite() {
        this.fabrolia$proximityEpoch.incrementAndGet();
        this.fabrolia$proximityWriters.decrementAndGet();
    }

    @WrapOperation(
            method = {"addPlayer", "removePlayer"},
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/DistanceManager$FixedPlayerDistanceChunkTracker;update(JIZ)V"))
    private void fabrolia$queueProximityUpdate(@Coerce Object tracker, long chunkPos, int level,
                                               boolean onlyDecrease, Operation<Void> original) {
        this.fabrolia$beginProximityWrite();
        try {
            this.fabrolia$proximityQueued = true;
            original.call(tracker, chunkPos, level, onlyDecrease);
        } finally {
            this.fabrolia$endProximityWrite();
        }
    }

    @WrapOperation(
            method = "runAllUpdates(Lnet/minecraft/server/level/ChunkMap;)Z",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/DistanceManager$FixedPlayerDistanceChunkTracker;runAllUpdates()V"))
    private void fabrolia$propagateProximity(@Coerce Object tracker, Operation<Void> original) {
        long started = this.fabrolia$beginProximityWrite();
        try {
            original.call(tracker);
            // Clear only if no other writer overlapped this wave.
            if (this.fabrolia$proximityEpoch.get() == started
                    && this.fabrolia$proximityWriters.get() == 1) {
                this.fabrolia$proximityQueued = false;
            }
        } finally {
            this.fabrolia$endProximityWrite();
        }
    }

    @WrapOperation(
            method = "hasPlayersNearby",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/DistanceManager$FixedPlayerDistanceChunkTracker;getLevel(J)I"))
    private int fabrolia$settledProximityLevel(@Coerce Object tracker, long chunkPos,
                                               Operation<Integer> original) {
        // Level 8 maps to vanilla's DEFAULT (fall back to exact per-player check).
        long before = this.fabrolia$proximityEpoch.get();
        if (this.fabrolia$proximityWriters.get() != 0 || this.fabrolia$proximityQueued) {
            return 8;
        }
        int level = original.call(tracker, chunkPos);
        VarHandle.acquireFence();
        return this.fabrolia$proximityEpoch.get() == before ? level : 8;
    }
}
