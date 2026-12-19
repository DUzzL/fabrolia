package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

/**
 * Spatial authority of one serial island entity pass, after its region queues
 * have joined. A unit claim alone is insufficient: before that join, member
 * helpers can still run concurrently. This scope permits inline block effects
 * throughout the claimed island, including its write halo, only while that
 * exclusive phase is executing.
 *
 * <p>Keeping the complete vanilla block callback inline is essential. Deferring
 * just its setBlock while running wasExploded immediately leaves a TNT block
 * visible to a second explosion and primes it twice.
 */
public final class IslandEntityPhaseScope implements AutoCloseable {
    private final RegionWorkerThread worker;
    private final RegionizedServer runtime;
    private final IslandRegistry.PIsland island;
    private final EpochDomain domain;
    private final long epoch;
    private final IslandEntityPhaseScope previous;
    private final Region previousRegion;
    private boolean closed;
    private Region selectedRegion;
    /** The unit's mode at queue dispatch, carried over even if its tail changes workers. */
    boolean parallelCalculations;
    PushCandidates pushCandidates;

    Level pushLevel() { return runtime.level; }

    boolean canIndexPushes() {
        return liveAuthority() && !worker.islandDispatchInFlight && selectedRegion != null
                && worker.currentRegion == selectedRegion && selectedRegion.currentWorker() == worker
                && queueJoinSucceeded(domain, epoch);
    }

    boolean ownsPushMember(Entity entity) {
        if (!(entity instanceof RegionKeyed tracked)) return false;
        long key = tracked.fabrolia$getRegionKey();
        if (key == RegionKeyed.NO_REGION) return false;
        Region region = runtime.regionizer().peekByGridKey(key);
        return region != null && region.domain == domain && region.currentWorker() == worker
                && runtime.islandOwnerOfCell(key) == island;
    }

    /** A handoff can change a later AABB on Main without a section transfer.
     * An open cursor finishes its pinned suffix without using any more masks. */
    static void beforeHandoff() {
        if (Thread.currentThread() instanceof RegionWorkerThread w && w.exclusiveEntityPhase != null) {
            w.exclusiveEntityPhase.retirePushes();
        }
    }

    private void retirePushes() {
        if (pushCandidates != null) {
            pushCandidates.retire(worker);
            pushCandidates = null;
        }
    }

    private IslandEntityPhaseScope(RegionWorkerThread worker, RegionizedServer runtime,
                                   IslandRegistry.PIsland island,
                                   IslandEntityPhaseScope previous) {
        this.worker = worker;
        this.runtime = runtime;
        this.island = island;
        this.domain = island.domain;
        this.epoch = domain.epoch;
        this.previous = previous;
        this.previousRegion = worker.currentRegion;
        this.selectedRegion = previous == null ? null : previous.selectedRegion;
    }

    /** Enter only after the exact queue-only dispatch completed successfully. */
    public static IslandEntityPhaseScope enter(RegionizedServer runtime,
                                              IslandRegistry.PIsland island) {
        if (runtime == null || island == null) throw new NullPointerException();
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) {
            throw new IllegalStateException("exclusive island entity phase entered off its worker");
        }
        EpochDomain domain = island.domain;
        long epoch = domain.epoch;
        if (worker.islandDispatchInFlight || island.retired || island.domainLevel() != runtime.level || domain.owner != island
                || !island.unitClaim.get() || island.claimHolder != worker
                || worker.currentDomain != domain
                || worker.currentRegion != null && worker.currentRegion.domain != domain) {
            throw new IllegalStateException("exclusive island entity phase without its exact live unit claim");
        }
        if (!queueJoinSucceeded(domain, epoch)) {
            throw new IllegalStateException("exclusive island entity phase before its exact queue join");
        }
        IslandEntityPhaseScope previous = worker.exclusiveEntityPhase;
        if (previous != null && (previous.runtime != runtime || previous.island != island
                || previous.epoch != epoch || previous.closed)) {
            throw new IllegalStateException("exclusive island entity phase nested across owners or epochs");
        }
        if (previous != null) previous.retirePushes();
        IslandEntityPhaseScope scope = new IslandEntityPhaseScope(worker, runtime, island, previous);
        worker.exclusiveEntityPhase = scope;
        return scope;
    }

    private static boolean queueJoinSucceeded(EpochDomain domain, long epoch) {
        var barrier = domain.islandEntityQueueBarrier;
        return domain.queueOnlyEntityEpoch == epoch && domain.islandEntityQueueEpoch == epoch
                && domain.entityDispatchCutEpoch == epoch && domain.dispatchedEpoch == epoch
                && domain.entityDispatchPublication.isAccepted()
                && barrier != null && barrier.isDone()
                && !barrier.isCompletedExceptionally() && !barrier.isCancelled();
    }

    private boolean liveAuthority() {
        return !closed && Thread.currentThread() == worker && worker.exclusiveEntityPhase == this
                && !island.retired && domain.owner == island && domain.epoch == epoch
                && island.unitClaim.get() && island.claimHolder == worker
                && worker.currentDomain == domain
                && (worker.currentRegion == null || worker.currentRegion.domain == domain);
    }

    /** Authenticates the completed-queue region claim used by the serial pass. */
    static boolean owns(Region region) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return false;
        IslandEntityPhaseScope scope = worker.exclusiveEntityPhase;
        return scope != null && region != null && scope.liveAuthority()
                && queueJoinSucceeded(scope.domain, scope.epoch)
                && region.level == scope.runtime.level && region.domain == scope.domain
                && scope.runtime.islandOwnerOfCell(region.gridKey) == scope.island;
    }

    /** Set by the serial visit loop, never by nested worker helpers. */
    void selectRegion(Region region) {
        selectedRegion = region;
        worker.currentRegion = region;
    }

    /** A context stamp cannot authorize a foreign level, island, or helper body. */
    boolean ownsTarget(Level level, BlockPos position) {
        if (level != runtime.level || worker.islandDispatchInFlight || !liveAuthority()
                || worker.currentRegion != selectedRegion
                || selectedRegion != null && selectedRegion.currentWorker() != worker
                || !queueJoinSucceeded(domain, epoch)) return false;
        IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(ChunkPos.pack(position));
        return owner == island || owner != null && owner.domainLevel() == level
                && owner.domain.owner == owner && CopperIslandClaims.ownsExtra(owner, island);
    }

    @Override
    public void close() {
        if (closed || Thread.currentThread() != worker || worker.exclusiveEntityPhase != this) {
            throw new IllegalStateException("exclusive island entity scopes must close once in stack order on their worker");
        }
        retirePushes();
        worker.currentRegion = previous == null ? previousRegion : previous.selectedRegion;
        worker.exclusiveEntityPhase = previous;
        closed = true;
    }
}
