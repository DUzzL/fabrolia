package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.fastutil.Long2ObjectConcurrentHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;

import java.util.List;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

/**
 * Partitions one {@link ServerLevel}'s chunks into lazily created {@link Region}s on a fixed {@link RegionGrid}.
 * Active lookups are lock-free CHM gets; cold creation takes {@link #creationTopologyGate} (fair READ)
 * and, when bound to a domain, {@link EpochDomain#regionCreationGate} READ. Topology rebuilds and the
 * global dispatch cut take the level WRITE; an island dispatch cut takes only its own domain WRITE.
 */
public final class ThreadedRegionizer {

    public final ServerLevel level;
    public final RegionGrid grid;
    /** Owning server, set right after construction; provides domain clocks and dispatch membership cuts. */
    RegionizedServer owner;
    private final Long2ObjectConcurrentHashMap<Region> regionsByGridKey =
            new Long2ObjectConcurrentHashMap<>(256);
    /**
     * Linearizes cold create/replace against topology-domain publication while active lookups stay lock-free.
     * Fair so continuous chunk generation cannot starve a topology writer.
     */
    private final ReentrantReadWriteLock creationTopologyGate =
            new ReentrantReadWriteLock(true);

    ThreadedRegionizer(ServerLevel level, RegionGrid grid) {
        this.level = level;
        this.grid = grid;
    }

    /** Look up or create the region for a chunk and record the chunk for debug visibility. */
    public Region regionForChunk(long packedChunkPos) {
        Region r = regionForGridKey(grid.keyFor(packedChunkPos));
        r.noteChunk(packedChunkPos);
        return r;
    }

    /** Lookup-or-create by grid key directly (entity index hot path). */
    public Region regionForGridKey(long gridKey) {
        Region r = regionsByGridKey.get(gridKey);
        if (r != null && r.state() == RegionState.ACTIVE) {
            return r;
        }
        creationTopologyGate.readLock().lock();
        try {
            // Recheck under read lock: a topology write or another creator may have published the cell.
            r = regionsByGridKey.get(gridKey);
            if (r != null && r.state() == RegionState.ACTIVE) {
                return r;
            }
            // Resolve destination domain before install; stable because cell snapshot publication takes level WRITE.
            RegionizedServer o = owner;
            EpochDomain d = o == null ? null : o.domainForCreation(gridKey);
            if (d == null) {
                return install(gridKey, null);
            }
            // Pairs with this domain's own dispatch cut.
            d.regionCreationGate.readLock().lock();
            try {
                return install(gridKey, d);
            } finally {
                d.regionCreationGate.readLock().unlock();
            }
        } finally {
            creationTopologyGate.readLock().unlock();
        }
    }

    private Region install(long gridKey, EpochDomain d) {
        // Atomically install a fresh ACTIVE region, replacing any STOPPING/STOPPED mapping so
        // compute() races cleanly with evictIdle()'s conditional remove(key, dyingRegion).
        return regionsByGridKey.compute(gridKey, (k, existing) -> {
            if (existing != null && existing.state() == RegionState.ACTIVE) {
                return existing;
            }
            Region created = new Region(level, k);
            created.compareAndSetState(RegionState.NEW, RegionState.ACTIVE);
            // Stamps must be coherent with the dispatch cut: all E-1 if admitted before WRITE, all E if after.
            if (d != null) {
                created.initializeDomainAtCreation(d);
            }
            return created;
        });
    }

    /**
     * Topology writer admission. Never hold while awaiting a claim tail or running a migrated body (either may create a
     * Region).
     */
    void lockTopologyCreationWrite() {
        creationTopologyGate.writeLock().lock();
    }

    void unlockTopologyCreationWrite() {
        creationTopologyGate.writeLock().unlock();
    }

    /** Per-island entity-dispatch membership cut; excludes only creators targeting {@code domain}.
     *  Holder may only read the region map (no creation or waits). */
    void lockDomainCreationCut(EpochDomain domain) {
        domain.regionCreationGate.writeLock().lock();
    }

    void unlockDomainCreationCut(EpochDomain domain) {
        domain.regionCreationGate.writeLock().unlock();
    }

    /** Test hook for an already-admitted creator; production uses {@link #regionForGridKey(long)}. */
    void lockRegionCreationRead() {
        creationTopologyGate.readLock().lock();
    }

    void unlockRegionCreationRead() {
        creationTopologyGate.readLock().unlock();
    }

    public Region peekByGridKey(long gridKey) {
        return regionsByGridKey.get(gridKey);
    }

    public Region regionForChunk(ChunkPos pos) {
        return regionForChunk(pos.pack());
    }

    public Region peekRegionForChunk(long packedChunkPos) {
        return regionsByGridKey.get(grid.keyFor(packedChunkPos));
    }

    public List<Region> snapshot() {
        return regionsByGridKey.valuesSnapshot();
    }

    /** Copy-free, weakly consistent traversal of the region map (read-only scans). */
    public void forEachRegion(Consumer<Region> action) {
        regionsByGridKey.forEachValue(action);
    }

    /** Capture one finite region-map generation and publish its entity-dispatch cut atomically against creators. */
    List<Region> snapshotAtEntityDispatchCut(EpochDomain domain) {
        creationTopologyGate.writeLock().lock();
        try {
            List<Region> captured = snapshot();
            domain.entityDispatchCutEpoch = domain.epoch;
            return captured;
        } finally {
            creationTopologyGate.writeLock().unlock();
        }
    }

    public int regionCount() {
        return regionsByGridKey.size();
    }

    /**
     * Insert {@code e} into {@code gridKey}'s region under {@code admissionLock} with an ACTIVE
     * re-check, serializing with {@link #evictIdle} so global-lane index entry cannot land in a
     * dying region. Retries via {@link #regionForGridKey} if retired. Leaf monitor only.
     */
    Region admitEntity(long gridKey, Entity e) {
        for (;;) {
            Region r = regionForGridKey(gridKey);
            synchronized (r.admissionLock) {
                if (r.state() == RegionState.ACTIVE) {
                    if (r.entities.add(e)) r.entityCount.incrementAndGet();
                    return r;
                }
            }
        }
    }

    /** Continuous idle game ticks (~5s) before reclamation; avoids thrashing the load frontier. */
    static final int EVICT_GRACE_TICKS = 100;

    /**
     * Reclaim regions idle (no FULL chunks, entities, queued work, claims, or open claim
     * transactions) for {@link #EVICT_GRACE_TICKS} ticks. Call on Main at sync level-tick head
     * or during async topology quiesce with {@code onlyDomain} set to the global domain
     * (global-lane entity entry still runs and serializes on {@code admissionLock}).
     * Later lookups self-heal through {@link #regionForGridKey}.
     */
    public int evictIdle(RegionizedServer rs, EpochDomain onlyDomain, long gameTime) {
        int removed = 0;
        for (Region r : regionsByGridKey.values()) {
            if (onlyDomain != null && r.domain != onlyDomain) {
                // Main-thread field: domains change only at topology safe points or before publication.
                r.idleSinceGameTime = Long.MIN_VALUE;
                continue;
            }
            synchronized (r.admissionLock) {
                if (r.state() != RegionState.ACTIVE
                        || (onlyDomain != null && r.domain != onlyDomain)) {
                    continue;
                }
                if (r.fullChunkCount.get() != 0
                        || r.entityCount.get() != 0
                        || !r.queue().isEmpty()
                        || r.hasClaimOrDoneSeal()
                        // Open claim-free main-safe body or rebase cut pins topology without a claimant.
                        || r.activeClaimTransactions() != 0
                        || r.claimRebaseClosed()) {
                    r.idleSinceGameTime = Long.MIN_VALUE;
                    continue;
                }
                if (r.idleSinceGameTime == Long.MIN_VALUE) {
                    r.idleSinceGameTime = gameTime;
                    continue;
                }
                if (gameTime - r.idleSinceGameTime < EVICT_GRACE_TICKS) {
                    continue;
                }
                // Re-arm higher-color dependents before unmapping so removing a blocker cannot strand them.
                ColorGate.markDone(r, rs);
                // CAS to STOPPING first to fence concurrent regionForGridKey reads; admission takes admissionLock.
                if (r.compareAndSetState(RegionState.ACTIVE, RegionState.STOPPING)) {
                    regionsByGridKey.remove(r.gridKey, r);
                    r.compareAndSetState(RegionState.STOPPING, RegionState.STOPPED);
                    removed++;
                }
            }
        }
        return removed;
    }

    /** Force-drop a provably idle region; pending work is never discarded. */
    public void drop(Region r) {
        synchronized (r.admissionLock) {
            if (r.state() != RegionState.ACTIVE
                    || r.fullChunkCount.get() != 0
                    || r.entityCount.get() != 0
                    || !r.queue().isEmpty()
                    || r.hasClaimOrDoneSeal()) {
                throw new IllegalStateException(
                        "cannot drop a populated/non-active region or one with accepted work");
            }
            if (!r.compareAndSetState(RegionState.ACTIVE, RegionState.STOPPING)) {
                throw new IllegalStateException("region state changed during drop admission");
            }
            regionsByGridKey.remove(r.gridKey, r);
            if (!r.compareAndSetState(RegionState.STOPPING, RegionState.STOPPED)) {
                throw new IllegalStateException("region failed to reach STOPPED after drop");
            }
        }
    }

    public void clear() {
        for (Region r : regionsByGridKey.values()) {
            r.compareAndSetState(RegionState.ACTIVE, RegionState.STOPPING);
            r.compareAndSetState(RegionState.STOPPING, RegionState.STOPPED);
        }
        regionsByGridKey.clear();
    }
}
