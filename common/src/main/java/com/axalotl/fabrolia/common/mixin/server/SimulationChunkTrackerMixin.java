package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.api.fastutil.Long2ByteConcurrentHashMap;
import com.axalotl.fabrolia.common.regions.CompletedChunkLevels;
import com.axalotl.fabrolia.common.regions.CompletedSimulationView;
import com.axalotl.fabrolia.common.regions.EntityTickingLossTrace;
import com.axalotl.fabrolia.common.regions.LevelAccess;
import com.axalotl.fabrolia.common.regions.NewlyTickingChunks;
import com.axalotl.fabrolia.common.regions.RegionTickingTrackerBind;
import com.axalotl.fabrolia.common.utils.PearlTrace;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.SimulationChunkTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces {@code chunks} with a concurrent map, publishes completed propagation waves
 * ({@link CompletedSimulationView}), and traces chunks leaving entity-ticking with live pearls.
 */
@Mixin(SimulationChunkTracker.class)
public abstract class SimulationChunkTrackerMixin implements RegionTickingTrackerBind, CompletedSimulationView {

    @Shadow
    @Final
    @Mutable
    protected Long2ByteMap chunks;

    @Shadow
    protected abstract int getLevel(long pos);

    @Unique
    private ChunkMap fabrolia$chunkMap;

    /** Immutable snapshot published at {@code runAllUpdates} RETURN so readers see completed waves only. */
    @Unique
    private volatile CompletedChunkLevels fabrolia$completedView;

    /** Live paged mirror of {@code chunks}, mutated and published under the chunkMap monitor. */
    @Unique
    private CompletedChunkLevels.Builder fabrolia$liveLevels;

    /** {@code chunks.size() - mirror size} accepted at the last resync (entries equal to the default). */
    @Unique
    private int fabrolia$mirrorSkew;

    @Unique
    private boolean fabrolia$mirrorWarned;

    @Unique
    private EntityTickingLossTrace fabrolia$entityTickingLoss;

    @Unique
    private static final Logger FABROLIA$LOG = LoggerFactory.getLogger("Fabrolia");

    @Override
    public void fabrolia$setChunkMap(ChunkMap chunkMap) {
        this.fabrolia$chunkMap = chunkMap;
    }

    @Override
    public int fabrolia$completedLevel(long chunkPos) {
        return this.fabrolia$completedView.get(chunkPos);
    }

    @Override
    public CompletedChunkLevels fabrolia$completedLevels() {
        return this.fabrolia$completedView;
    }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$replaceConcurrentChunks(CallbackInfo ci) {
        byte defaultVal = this.chunks.defaultReturnValue();
        this.chunks = new Long2ByteConcurrentHashMap();
        this.chunks.defaultReturnValue(defaultVal);
        this.fabrolia$liveLevels = new CompletedChunkLevels.Builder(defaultVal);
        this.fabrolia$completedView = this.fabrolia$liveLevels.published();
        this.fabrolia$entityTickingLoss = new EntityTickingLossTrace();
    }

    @Inject(method = "runAllUpdates", at = @At("RETURN"))
    private void fabrolia$publishCompletedView(CallbackInfo ci) {
        CompletedChunkLevels.Builder live = this.fabrolia$liveLevels;
        int authoritative = this.chunks.size();
        if (live.size() + this.fabrolia$mirrorSkew != authoritative) {
            // Something changed chunks without setLevel: resync, and warn once.
            live.resetFrom(this.chunks);
            if (!this.fabrolia$mirrorWarned) {
                this.fabrolia$mirrorWarned = true;
                FABROLIA$LOG.warn("Simulation level map changed outside setLevel ({} live entries);"
                        + " completed view resynchronized from the live map", authoritative);
            }
            this.fabrolia$mirrorSkew = authoritative - live.size();
        }
        CompletedChunkLevels previous = this.fabrolia$completedView;
        // Stamp entering block-ticking chunks before publishing the new view to island workers.
        NewlyTickingChunks stamps = this.fabrolia$chunkMap == null ? null
                : ((NewlyTickingChunks.Access) this.fabrolia$chunkMap).fabrolia$newlyTickingChunks();
        this.fabrolia$completedView = stamps == null ? live.publish()
                : live.publish(net.minecraft.server.level.ChunkLevel::isBlockTicking, stamps::entered);
        fabrolia$traceCompletedEntityTickingLoss(previous);
    }

    /** Mirrors the authoritative post-write value (vanilla removes at >= 33). */
    @Inject(method = "setLevel(JI)V", at = @At("RETURN"))
    private void fabrolia$mirrorLevel(long pos, int newLevel, CallbackInfo ci) {
        this.fabrolia$liveLevels.set(pos, this.chunks.get(pos));
    }

    /** Records entity-ticking-loss candidates; judged after the wave settles to filter intermediate states. */
    @Inject(method = "setLevel(JI)V", at = @At("HEAD"))
    private void fabrolia$tracePearlFreeze(long pos, int newLevel, CallbackInfo ci) {
        if (ChunkLevel.isEntityTicking(newLevel)) return;
        this.fabrolia$entityTickingLoss.noteLevelChange(pos, this.getLevel(pos), newLevel);
    }

    @Unique
    private void fabrolia$traceCompletedEntityTickingLoss(CompletedChunkLevels previous) {
        var trace = this.fabrolia$entityTickingLoss;
        if (trace.isEmpty()) return;
        if (!(this.fabrolia$chunkMap instanceof LevelAccess la)) {
            trace.clear();
            return;
        }
        trace.judge(previous::get, pos -> this.getLevel(pos),
                pos -> PearlTrace.frozen(la.fabrolia$level(), pos));
    }
}
