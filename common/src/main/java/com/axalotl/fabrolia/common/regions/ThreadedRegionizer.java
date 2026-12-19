package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.fastutil.Long2ObjectConcurrentHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Partitions one {@link ServerLevel}'s chunks into {@link Region}s by fixed grid.
 *
 * <p>Phase 2+ uses {@link RegionGrid} for routing. Region creation is lazy: the
 * first lookup for a grid cell creates that cell's region. Idle regions are
 * reclaimed by {@link #evictIdle} (see there for when each domain qualifies).
 *
 * <p>Thread safety: lock-free CHM wrapper. The original single-monitor variant
 * serialized every {@link ColorGate#eligible} (8 peeks per claim attempt × 30
 * workers) against the barrier pump's heal-sweep snapshot — the monitor showed
 * up as worker-wave latency on the 2026-06-13 color-gate profile. Reads are
 * now plain CHM gets (~10ns); creation is an atomic compute behind a cold-path
 * fair READ gate. Ordinary snapshots stay weakly consistent (sweep/heal both
 * re-run continuously); a topology-domain rebuild or the global-domain
 * dispatch cut takes the matching level WRITE so creation and its final
 * successor-snapshot publication cannot straddle. An island's dispatch cut
 * takes only its own domain's {@link EpochDomain#regionCreationGate} WRITE.
 */
public final class ThreadedRegionizer {

    public final ServerLevel level;
    public final RegionGrid grid;
    /** Back-ref to the owning server, set right after construction. Source of the live
     *  domain clocks and entity-dispatch membership cut used to stamp a fresh region. */
    RegionizedServer owner;
    private final Long2ObjectConcurrentHashMap<Region> regionsByGridKey =
            new Long2ObjectConcurrentHashMap<>(256);
    // Populate only on installation. Two hot cells sharing a slot must not
    // bounce its cache line between workers on every entity or block lookup.
    private static final int HINT_SLOTS = 512;
    private final AtomicReferenceArray<Region> activeCells = new AtomicReferenceArray<>(HINT_SLOTS);

    private static int slot(long key) {
        return (int) it.unimi.dsi.fastutil.HashCommon.mix(key) & (HINT_SLOTS - 1);
    }

    /**
     * Linearizes the cold create/replace path with topology-domain publication.
     * Existing ACTIVE lookups remain lock-free.  A fair lock is intentional:
     * mass chunk generation may continuously create cells, but a topology writer
     * must eventually close a finite map generation and publish its successor.
     */
    private final ReentrantReadWriteLock creationTopologyGate =
            new ReentrantReadWriteLock(true);

    ThreadedRegionizer(ServerLevel level, RegionGrid grid) {
        this.level = level;
        this.grid = grid;
    }

    /**
     * Look up or create the region for a chunk. Also records the chunk on the
     * region's observed set for debug visibility — cheap, drops dupes via
     * underlying LongOpenHashSet.
     */
    public Region regionForChunk(long packedChunkPos) {
        Region r = regionForGridKey(grid.keyFor(packedChunkPos));
        r.noteChunk(packedChunkPos);
        return r;
    }

    /** Lookup-or-create by grid key directly (entity index hot path — no ChunkPos round-trip). */
    public Region regionForGridKey(long gridKey) {
        Region r = peekByGridKey(gridKey);
        if (r != null && r.state() == RegionState.ACTIVE) {
            return r;
        }
        creationTopologyGate.readLock().lock();
        try {
            // Recheck after admission: a topology writer may have published a
            // successor snapshot while this creator waited, or another creator
            // may already have installed the cell.
            r = regionsByGridKey.get(gridKey);
            if (r != null && r.state() == RegionState.ACTIVE) {
                return r;
            }
            // Resolve the destination cell's domain before publishing the
            // region. A cold cross-island task must not inherit the submitting
            // worker's claimed region or unit-coordinator timeline. Stable for
            // this whole admission: the cell snapshot is only republished
            // under the level WRITE this READ excludes.
            RegionizedServer o = owner;
            EpochDomain d = o == null ? null : o.domainForCreation(gridKey);
            if (d == null) {
                return install(gridKey, null);
            }
            // The domain READ pairs with that domain's own dispatch cut.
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
        // Absent, or a region the idle-evictor is retiring (STOPPING/STOPPED): atomically
        // install a fresh ACTIVE region, REPLACING any dying mapping. compute() races
        // cleanly with evictIdle()'s conditional remove(key, dyingRegion) — whichever runs
        // last, the cell ends up mapped to exactly one ACTIVE region, so a chunk/entity that
        // lands here right as its region is reclaimed is never lost (boxing on the Long key
        // is on this cold create path only, never the hot get above).
        Region installed = regionsByGridKey.compute(gridKey, (k, existing) -> {
            if (existing != null && existing.state() == RegionState.ACTIVE) {
                return existing;
            }
            Region created = new Region(level, k);
            created.compareAndSetState(RegionState.NEW, RegionState.ACTIVE);
            // A newborn region must enter one coherent point in its domain
            // timeline. The creation READ is admitted either before the
            // entity-dispatch WRITE cut (captured candidate, all stamps
            // E-1) or after it (not barrier-counted, all stamps E).
            // Publishing only doneEpoch used to strand a pre-cut island
            // region: dispatch grouped it, ColorGate refused it as already
            // done, and entityPending retained one contribution.
            if (d != null) {
                created.initializeDomainAtCreation(d);
            }
            return created;
        });
        // Only after compute has installed the initialized region in the map.
        int slot = slot(gridKey);
        activeCells.set(slot, installed);
        if (installed.state() != RegionState.ACTIVE) activeCells.compareAndSet(slot, installed, null);
        return installed;
    }

    /** Topology writer admission. Never retain this while awaiting a claim tail
     * or executing a migrated queue body: either operation may create a Region. */
    void lockTopologyCreationWrite() {
        creationTopologyGate.writeLock().lock();
    }

    void unlockTopologyCreationWrite() {
        creationTopologyGate.writeLock().unlock();
    }

    /**
     * One island domain's entity-dispatch membership cut. Excludes exactly the
     * creators whose new region takes {@code domain}; never the level gate, so
     * other islands' cuts and creators proceed. The holder may only read the
     * region map (it must not create a Region or wait on anything).
     */
    void lockDomainCreationCut(EpochDomain domain) {
        domain.regionCreationGate.writeLock().lock();
    }

    void unlockDomainCreationCut(EpochDomain domain) {
        domain.regionCreationGate.writeLock().unlock();
    }

    /** Test/model hook for an already-admitted creator. Production creators use
     * {@link #regionForGridKey(long)}, which owns this pair internally. */
    void lockRegionCreationRead() {
        creationTopologyGate.readLock().lock();
    }

    void unlockRegionCreationRead() {
        creationTopologyGate.readLock().unlock();
    }

    public Region peekByGridKey(long gridKey) {
        // A mapping can only be removed or replaced after ACTIVE -> STOPPING.
        // Never memoize its mutable domain, nor an absent cell. A miss returns
        // even a STOPPING entry if it is still present, just as a direct get does.
        Region hit = activeCells.get(slot(gridKey));
        if (hit != null && hit.gridKey == gridKey && hit.state() == RegionState.ACTIVE) return hit;
        return regionsByGridKey.get(gridKey);
    }

    public Region regionForChunk(ChunkPos pos) {
        return regionForChunk(pos.pack());
    }

    public Region peekRegionForChunk(long packedChunkPos) {
        return peekByGridKey(grid.keyFor(packedChunkPos));
    }

    public List<Region> snapshot() {
        return regionsByGridKey.valuesSnapshot();
    }

    /** Copy-free, weakly consistent traversal of the region map (read-only scans). */
    public void forEachRegion(java.util.function.Consumer<Region> action) {
        regionsByGridKey.forEachValue(action);
    }

    /**
     * Capture one finite region-map generation and publish its entity-dispatch
     * cutoff atomically with respect to cold create/replace admissions.
     */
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
     * Enter {@code e} into the entity index of {@code gridKey}'s region, mutually
     * exclusive with {@link #evictIdle}: the insertion runs under the region's
     * admissionLock with an ACTIVE re-check, the same monitor the evictor holds
     * from its {@code entityCount == 0} check through ACTIVE -> STOPPING and unmap.
     * A region retired between the lookup and the monitor is retried through
     * {@link #regionForGridKey}, which installs its fresh successor. Index entry
     * runs on any owner thread (spawn, 8x8-cell crossing) while the async
     * evictor reclaims idle GLOBAL regions under an island-only quiesce, so a
     * lock-free insertion could otherwise land in a dead region. Leaf monitor:
     * nothing else is acquired or awaited inside it.
     */
    Region admitEntity(long gridKey, net.minecraft.world.entity.Entity e) {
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

    /** Idle-region grace in game ticks of continuous full idleness (as observed by
     *  reclamation passes) before a region is reclaimed. ~5s — long enough that the
     *  moving load frontier (regions that go briefly empty between the player leaving
     *  and chunks unloading) is not thrashed, short enough that an exploring player's
     *  wake doesn't pile up. */
    static final int EVICT_GRACE_TICKS = 100;

    /**
     * Reclaim regions that have stayed completely idle — no FULL chunks, no entities,
     * empty work queues, unclaimed — for {@link #EVICT_GRACE_TICKS} game ticks. MUST be
     * called on the server thread at a point where no other thread can populate an
     * idle region without its admissionLock: the wall/sync level-tick HEAD (region
     * workers are parked between barriers there, and the only region mutators — entity
     * index via EntityTickList, FULL-count via updateChunkScheduling — are
     * server-thread too), or, in async-island mode, while Main holds every island
     * claim (topology rebuild quiesce) with {@code onlyDomain} = the level's global
     * domain: island-domain regions (core and halo) are never reclaimed, and no island
     * unit can run an index mutation meanwhile. Global-lane bodies keep running under
     * that quiesce; their entity index entry goes through {@link #admitEntity}, which
     * serializes with this pass on the region's admissionLock. A late lookup of a
     * reclaimed cell self-heals through {@link #regionForGridKey} (compute() reinstalls
     * a fresh ACTIVE region with the topology's creation domain).
     *
     * <p>Without this the map grew without bound: regions are created lazily as players
     * explore and were NEVER removed, so every O(regions) scan (island rebuild snapshot+BFS,
     * worker dispatch, the global-lane done sweep, the Main function remainder) climbed
     * and mspt rose monotonically on a long flight (live: 49 bots flying to z=56535 →
     * tens of thousands of permanent regions, 2026-06-27).
     *
     * @param onlyDomain when non-null, only regions currently on this timeline are
     *                   candidates (others restart their grace)
     * @param gameTime   the level's current game time (grace clock)
     * @return number of regions reclaimed this pass.
     */
    public int evictIdle(RegionizedServer rs, EpochDomain onlyDomain, long gameTime) {
        int removed = 0;
        for (Region r : regionsByGridKey.values()) {
            if (onlyDomain != null && r.domain != onlyDomain) {
                // Main-thread field: domains change only at Main's topology
                // safe points or before a newborn region is published.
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
                        || !r.helpQueue.isEmpty()
                        || r.hasClaimOrDoneSeal()
                        // An open claim-free main-safe body (or a rebase cut)
                        // pins this region's topology cut without a claimant.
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
                // Removing a region tears it out of the color-DAG. If it was a lower-color
                // BLOCKER for a higher-color neighbour, that neighbour was dropped from the
                // ready queue waiting for this region's done-mark to re-arm it — and a removed
                // region never marks done. So re-arm dependents NOW (mark done = re-enqueue any
                // higher-colour neighbour with pending work), exactly as a normal completion
                // would, BEFORE unmapping. Safe pre-dispatch: an idle no-work region has no
                // entity phase to race (the crossUNSAFE window markDone normally guards against).
                ColorGate.markDone(r, rs);
                // CAS to STOPPING first: fences a concurrent regionForGridKey that may have
                // just read this region as ACTIVE. Task admission takes this same monitor.
                if (r.compareAndSetState(RegionState.ACTIVE, RegionState.STOPPING)) {
                    unmap(r);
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
                    || !r.queue().isEmpty() || !r.helpQueue.isEmpty()
                    || r.hasClaimOrDoneSeal()) {
                throw new IllegalStateException(
                        "cannot drop a populated/non-active region or one with accepted work");
            }
            if (!r.compareAndSetState(RegionState.ACTIVE, RegionState.STOPPING)) {
                throw new IllegalStateException("region state changed during drop admission");
            }
            unmap(r);
            if (!r.compareAndSetState(RegionState.STOPPING, RegionState.STOPPED)) {
                throw new IllegalStateException("region failed to reach STOPPED after drop");
            }
        }
    }

    private void unmap(Region r) {
        regionsByGridKey.remove(r.gridKey, r);
        activeCells.compareAndSet(slot(r.gridKey), r, null);
    }

    public void clear() {
        creationTopologyGate.writeLock().lock();
        try {
            for (Region r : regionsByGridKey.values()) {
                r.compareAndSetState(RegionState.ACTIVE, RegionState.STOPPING);
                r.compareAndSetState(RegionState.STOPPING, RegionState.STOPPED);
            }
            regionsByGridKey.clear();
            for (int i = 0; i < HINT_SLOTS; i++) activeCells.set(i, null);
        } finally {
            creationTopologyGate.writeLock().unlock();
        }
    }
}
