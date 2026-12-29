package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

import java.util.Set;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.Comparator;

/** Fixed-grid region (one per {@code gridKey} per {@link ServerLevel}) owning a lock-free task queue. */
public final class Region {
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final AtomicLongFieldUpdater<Region> DONE_EPOCH =
            AtomicLongFieldUpdater.newUpdater(Region.class, "doneEpoch");

    public final long id = NEXT_ID.incrementAndGet();
    public final long gridKey;
    public final ServerLevel level;

    /** Checkerboard color {@code (rx&1) | ((rz&1)<<1)}; same-color cells never touch edge or corner, so effects up
     *  to one region wide cannot conflict within a color. */
    public final int color;

    /** Scheduling timeline for this region; epoch stamps below are relative to this domain. */
    volatile EpochDomain domain;

    // Heal-loop forensic counters (main-only).
    int staleClaimSightings;
    int strandedQueueSightings;
    long strandedQueueSeenNanos;

    /** Last epoch whose phase cutoff was published; work admitted later belongs to the next epoch. */
    public volatile long doneEpoch;
    public volatile long entityEpoch;
    /** Epoch whose entity dispatch included this region: it then owes an entity phase before it may complete. */
    public volatile long groupedEpoch;

    /** Count of FULL-or-better chunks in this cell (maintained on main). */
    public final AtomicInteger fullChunkCount = new AtomicInteger();

    /** Authoritative FULL-chunk membership (main-thread only). The count moves only with it, because lifecycle
     *  events can be missed or repeated. */
    public final LongOpenHashSet fullChunks = new LongOpenHashSet(64);

    enum FullChunkTransition {
        REDUNDANT,
        MEMBERSHIP_ONLY,
        POPULATION_BOUNDARY
    }

    /** Main-thread only; returns {@link FullChunkTransition#POPULATION_BOUNDARY} only on 0↔1 transitions. */
    FullChunkTransition applyFullChunkTransition(long packedChunkPos, boolean nowFull) {
        if (nowFull) {
            if (!fullChunks.add(packedChunkPos)) {
                return FullChunkTransition.REDUNDANT;
            }
            int populatedChunks = fullChunkCount.incrementAndGet();
            return populatedChunks == 1
                    ? FullChunkTransition.POPULATION_BOUNDARY
                    : FullChunkTransition.MEMBERSHIP_ONLY;
        }

        if (!fullChunks.remove(packedChunkPos)) {
            return FullChunkTransition.REDUNDANT;
        }
        int populatedChunks = fullChunkCount.decrementAndGet();
        if (populatedChunks < 0) {
            throw new IllegalStateException("negative FULL chunk population for region "
                    + gridKey);
        }
        return populatedChunks == 0
                ? FullChunkTransition.POPULATION_BOUNDARY
                : FullChunkTransition.MEMBERSHIP_ONLY;
    }

    /** Assigned island id from last rebuild, or -1 if unpopulated. */
    public volatile int islandId = -1;

    /** Per-region tick monitor used by {@link FabroliaLocks#tickLockOr(Object)}. */
    public final Object lock = new Object();

    /**
     * Region-local mirror of tickable entities, ordered by entity id (close to vanilla's insertion order,
     * which stacked TNT and precise contraptions rely on) with identity tie-break so a
     * respawned player sharing an id does not collide with the old instance.
     */
    public final Set<Entity> entities = new ConcurrentSkipListSet<>(
            Comparator.comparingInt(Entity::getId).thenComparingInt(System::identityHashCode));

    /** Exact size of {@link #entities} (skip-list {@code size()} is O(n)). */
    public final AtomicLong entityCount = new AtomicLong();

    /** EWMA (α=1/4) of measured entity-phase nanos for LPT dispatch ordering. */
    public volatile long emaPhaseNanos;

    /** Claim-private completion draft held until portal visibility closes. */
    long stagedPhaseNanos;

    private final LongOpenHashSet observedChunks = new LongOpenHashSet();
    private final RegionizedTaskQueue queue = new RegionizedTaskQueue();
    private final AtomicReference<RegionState> state = new AtomicReference<>(RegionState.NEW);
    // Claim and seals share this CAS word: a claimant is before or after a done publication, never inside it.
    private static final Object DONE_SEAL = new Object();
    private static final Object DOMAIN_REBASE_SEAL = new Object();
    private final AtomicReference<Object> currentWorker = new AtomicReference<>();
    // Bit 0 = CLOSED_FOR_REBASE; upper bits count active claim/main-safe transactions (step = 2). A rebase waits
    // for these, not for currentWorker == null: the claim is released before its ColorGate/receipt tail ends.
    private static final long CLAIM_REBASE_CLOSED = 1L;
    private static final long CLAIM_TRANSACTION_UNIT = 2L;
    private final AtomicLong claimTransactionState = new AtomicLong();
    /** Post-rebase-cut tasks deferred under {@link #admissionLock} until the new domain publishes. */
    private final ArrayDeque<Runnable> domainRebaseDeferredTasks = new ArrayDeque<>();
    private boolean domainRebaseDeferredReady;
    volatile long sealedDoneEpoch = Long.MIN_VALUE;
    /** Serializes task admission with idle retirement. Lock order: region -> pool. */
    final Object admissionLock = new Object();

    // Claim ledger for heal forensics, written only by the claim holder. claimSeq counts every acquisition, claimGen
    // (written last) the stamped ones that entered a body; an unchanged claimSeq means one claim that persisted.
    public volatile long claimSeq;
    public volatile long stampedClaimSeq;
    public volatile long claimGen;
    public volatile long claimAcquiredNanos;
    public volatile String claimPath = "-";
    public volatile long lastReleaseGen;
    public volatile String lastReleasePath = "-";
    long staleClaimSeqSeen = -1L;
    long staleClaimGenSeen = -1L;
    long staleClaimFirstSeenNanos;

    public void stampAcquire(String path) {
        stampedClaimSeq = claimSeq;
        claimAcquiredNanos = System.nanoTime();
        claimPath = path;
        claimGen++;
    }

    /** Call immediately before {@link #release}. */
    public void stampRelease(String path) {
        lastReleasePath = path;
        lastReleaseGen = claimGen;
    }

    /** Validated claim-ledger snapshot, or {@code null} if a claim transition raced the read. */
    ClaimSnapshot snapshotClaim() {
        Thread holder = currentWorker();
        long seq = claimSeq;
        long gen = claimGen;
        long stampedSeq = stampedClaimSeq;
        long releasedGen = lastReleaseGen;
        String acquirePath = claimPath;
        long acquiredNanos = claimAcquiredNanos;
        String releasePath = lastReleasePath;
        if (holder != currentWorker() || seq != claimSeq || gen != claimGen
                || releasedGen != lastReleaseGen) {
            return null;
        }
        return new ClaimSnapshot(holder, seq, gen, stampedSeq == seq, releasedGen,
                acquirePath, acquiredNanos, releasePath);
    }

    record ClaimSnapshot(Thread holder, long seq, long gen, boolean stamped,
                         long releasedGen, String acquirePath, long acquiredNanos,
                         String releasePath) {
        boolean inBody() {
            return stamped && gen != releasedGen;
        }
    }

    /** Game time when this region was first seen idle, or {@code Long.MIN_VALUE} (main-only under admissionLock). */
    long idleSinceGameTime = Long.MIN_VALUE;

    Region(ServerLevel level, long gridKey) {
        this.level = level;
        this.gridKey = gridKey;
        int rx = (int) gridKey;
        int rz = (int) (gridKey >>> 32);
        this.color = (rx & 1) | ((rz & 1) << 1);
    }

    public RegionizedTaskQueue queue() { return queue; }
    public RegionState state() { return state.get(); }

    boolean compareAndSetState(RegionState expected, RegionState next) {
        return state.compareAndSet(expected, next);
    }

    boolean tryClaim(Thread worker, EpochDomain expectedDomain, long expectedEpoch) {
        return tryClaim(worker, expectedDomain, expectedEpoch, false);
    }

    /** Reopens a sealed region claim only for the authenticated serial island entity phase. */
    boolean tryClaimIslandEntityPhase(RegionWorkerThread worker,
                                     EpochDomain expectedDomain, long expectedEpoch) {
        if (worker != Thread.currentThread() || !IslandEntityPhaseScope.owns(this)) {
            throw new IllegalStateException("serial entity region claim without exclusive island authority");
        }
        return tryClaim(worker, expectedDomain, expectedEpoch, true);
    }

    private boolean tryClaim(Thread worker, EpochDomain expectedDomain, long expectedEpoch,
                             boolean islandEntityPhase) {
        if (worker == null) throw new NullPointerException("worker");
        if (expectedDomain != null && expectedDomain.epoch != expectedEpoch) {
            return false;
        }
        if (!tryOpenClaimTransaction()) return false;
        boolean retainedTransaction = false;
        try {
            if (!currentWorker.compareAndSet(null, worker)) return false;
            // Post-CAS validation against concurrent DONE_SEAL or domain rebase.
            EpochDomain observedDomain = domain;
            if (claimRebaseClosed()
                    || observedDomain != expectedDomain
                    || (observedDomain != null
                        && (observedDomain.epoch != expectedEpoch
                            || !islandEntityPhase && sealedDoneEpoch >= expectedEpoch))) {
                if (!currentWorker.compareAndSet(worker, null)) {
                    throw new IllegalStateException(
                            "region claim changed while refusing a stale/sealed/rebasing epoch");
                }
                return false;
            }
            claimSeq++;
            retainedTransaction = true;
            return true;
        } finally {
            if (!retainedTransaction) finishClaimTransaction();
        }
    }

    /** Only for a coordinator after its queue join: an empty halo can be sealing for the first time, before
     *  sealedDoneEpoch is visible. */
    boolean transientJoinedClaim(Thread coordinator, long epoch) {
        Object holder = currentWorker.get();
        return holder == null || holder == DONE_SEAL
                || holder instanceof Thread && holder != coordinator && hasSealedDone(epoch);
    }

    private boolean tryOpenClaimTransaction() {
        for (;;) {
            long state = claimTransactionState.get();
            if ((state & CLAIM_REBASE_CLOSED) != 0L) return false;
            if (state > Long.MAX_VALUE - CLAIM_TRANSACTION_UNIT) {
                throw new IllegalStateException("region claim transaction counter overflow");
            }
            if (claimTransactionState.compareAndSet(
                    state, state + CLAIM_TRANSACTION_UNIT)) return true;
        }
    }

    /** Reserves a claim-free main-safe body on the pre-rebase side of the cut; caller holds {@link #admissionLock}. */
    boolean tryOpenMainSafeBodyTransaction(
            EpochDomain expectedDomain, long expectedEpoch) {
        if (!Thread.holdsLock(admissionLock)) {
            throw new IllegalStateException(
                    "main-safe body transaction opened without admissionLock");
        }
        if (domain != expectedDomain
                || (expectedDomain != null
                    && expectedDomain.epoch != expectedEpoch)) {
            return false;
        }
        return tryOpenClaimTransaction();
    }

    void finishClaimTransaction() {
        for (;;) {
            long state = claimTransactionState.get();
            long active = state & ~CLAIM_REBASE_CLOSED;
            if (active < CLAIM_TRANSACTION_UNIT) {
                throw new IllegalStateException(
                        "region claim transaction completed without an open receipt");
            }
            if (claimTransactionState.compareAndSet(
                    state, state - CLAIM_TRANSACTION_UNIT)) return;
        }
    }

    /** Linearization point that fences fresh claims. */
    boolean tryCloseClaimTransactionsForDomainRebase() {
        if (!Thread.holdsLock(admissionLock)) {
            throw new IllegalStateException(
                    "domain rebase claim cut published without admissionLock");
        }
        for (;;) {
            long state = claimTransactionState.get();
            if ((state & CLAIM_REBASE_CLOSED) != 0L) return false;
            if (claimTransactionState.compareAndSet(
                    state, state | CLAIM_REBASE_CLOSED)) return true;
        }
    }

    boolean claimTransactionsDrainedForDomainRebase() {
        return claimTransactionState.get() == CLAIM_REBASE_CLOSED;
    }

    int activeClaimTransactions() {
        long active = claimTransactionState.get() >>> 1;
        return active > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) active;
    }

    boolean claimRebaseClosed() {
        return (claimTransactionState.get() & CLAIM_REBASE_CLOSED) != 0L;
    }

    /** Only after the new domain is published and the seal released. */
    void reopenClaimTransactionsAfterDomainRebase() {
        if (!Thread.holdsLock(admissionLock)) {
            throw new IllegalStateException(
                    "domain rebase claim cut reopened without admissionLock");
        }
        if (!claimTransactionState.compareAndSet(CLAIM_REBASE_CLOSED, 0L)) {
            throw new IllegalStateException(
                    "domain rebase claim cut reopened with live transactions");
        }
    }

    /** Rebase-owner claim used after all pre-cut transactions have drained. */
    boolean tryClaimForDomainRebase(
            Thread worker, EpochDomain expectedDomain, long expectedEpoch) {
        if (worker == null) throw new NullPointerException("worker");
        if (!Thread.holdsLock(admissionLock)
                || !claimTransactionsDrainedForDomainRebase()) {
            throw new IllegalStateException(
                    "domain rebase queue claim without a closed, drained claim cut");
        }
        if (expectedDomain != null && expectedDomain.epoch != expectedEpoch) {
            return false;
        }
        if (!currentWorker.compareAndSet(null, worker)) return false;
        EpochDomain observedDomain = domain;
        if (observedDomain != expectedDomain
                || (observedDomain != null
                    && (observedDomain.epoch != expectedEpoch
                        || sealedDoneEpoch >= expectedEpoch))) {
            if (!currentWorker.compareAndSet(worker, null)) {
                throw new IllegalStateException(
                        "domain rebase queue claim changed while self-refusing");
            }
            return false;
        }
        claimSeq++;
        return true;
    }

    boolean deferTaskForDomainRebase(Runnable task) {
        if (!Thread.holdsLock(admissionLock)) {
            throw new IllegalStateException(
                    "domain rebase task deferral without admissionLock");
        }
        if (!claimRebaseClosed()) return false;
        domainRebaseDeferredTasks.addLast(task);
        return true;
    }

    Runnable pollDomainRebaseDeferredTaskForCancellation() {
        if (!Thread.holdsLock(admissionLock)) {
            throw new IllegalStateException(
                    "domain rebase deferred cancellation without admissionLock");
        }
        return domainRebaseDeferredTasks.pollFirst();
    }

    void clearDomainRebaseDeferredReadyForCancellation() {
        if (!Thread.holdsLock(admissionLock)) {
            throw new IllegalStateException(
                    "domain rebase deferred-ready cancellation without admissionLock");
        }
        domainRebaseDeferredReady = false;
    }

    boolean domainRebaseDeferredAdmissionsEmpty() {
        if (!Thread.holdsLock(admissionLock)) {
            throw new IllegalStateException(
                    "domain rebase deferred inspection without admissionLock");
        }
        return domainRebaseDeferredTasks.isEmpty() && !domainRebaseDeferredReady;
    }

    boolean deferReadyForDomainRebase() {
        if (!Thread.holdsLock(admissionLock)) {
            throw new IllegalStateException(
                    "domain rebase ready deferral without admissionLock");
        }
        if (!claimRebaseClosed()) return false;
        domainRebaseDeferredReady = true;
        return true;
    }

    /** Moves post-cut tasks into the FIFO under {@link #admissionLock}; returns whether ready publication is needed. */
    boolean flushDomainRebaseDeferredAdmissions() {
        if (!Thread.holdsLock(admissionLock)) {
            throw new IllegalStateException(
                    "domain rebase admission flush without admissionLock");
        }
        boolean moved = false;
        Runnable task;
        // Submit before removing so a failed queue submit retains the task for cancellation.
        while ((task = domainRebaseDeferredTasks.peekFirst()) != null) {
            queue.submit(task);
            domainRebaseDeferredTasks.removeFirst();
            moved = true;
        }
        boolean ready = moved || domainRebaseDeferredReady
                || !queue.isEmpty();
        domainRebaseDeferredReady = false;
        return ready;
    }

    /** A stopped turn lends the existing claim without opening a window for another task. */
    void handOffMobClaim(Thread from, Thread to) {
        if (!currentWorker.compareAndSet(from, to)) throw new IllegalStateException("Lost mob turn region claim");
    }

    void release(Thread worker) {
        currentWorker.compareAndSet(worker, null);
    }

    public Thread currentWorker() {
        Object holder = currentWorker.get();
        return holder instanceof Thread thread ? thread : null;
    }

    /** Unlike {@link #currentWorker()}, includes the internal seals. */
    boolean hasClaimOrDoneSeal() {
        return currentWorker.get() != null;
    }

    boolean tryBeginDoneSeal(long epoch) {
        EpochDomain observedDomain = domain;
        return observedDomain != null && observedDomain.epoch == epoch
                && currentWorker.compareAndSet(null, DONE_SEAL);
    }

    /** The domain may advance its epoch meanwhile: the held seal still stamps its old epoch, and the monotonic CAS
     *  keeps that from regressing a writer of the next epoch. */
    void commitDoneSeal(EpochDomain expectedDomain, long epoch) {
        if (expectedDomain == null || currentWorker.get() != DONE_SEAL
                || domain != expectedDomain) {
            throw new IllegalStateException(
                    "region done seal lost its exact claim/domain ownership");
        }
        long observedDone = doneEpoch;
        while (observedDone < epoch
                && !DONE_EPOCH.compareAndSet(this, observedDone, epoch)) {
            observedDone = doneEpoch;
        }
        // Published last so readers observing sealedDoneEpoch also observe doneEpoch and completed work.
        sealedDoneEpoch = Math.max(sealedDoneEpoch, epoch);
    }

    void releaseDoneSeal() {
        if (!currentWorker.compareAndSet(DONE_SEAL, null)) {
            throw new IllegalStateException("region done seal was not held");
        }
    }

    boolean hasSealedDone(long epoch) {
        return sealedDoneEpoch >= epoch && doneEpoch >= epoch;
    }

    /** Initializes epoch stamps before publication in the regionizer map: {@code E - 1} before the dispatch cut,
     *  {@code E} after it, so that an uncounted region cannot contribute to the armed barrier. */
    void initializeDomainAtCreation(EpochDomain target) {
        if (target == null) {
            throw new NullPointerException("target");
        }
        if (domain != null) {
            throw new IllegalStateException("region creation domain already initialized");
        }
        long epoch = target.epoch;
        long baselineEpoch =
                target.entityDispatchCutEpoch == epoch ? epoch : epoch - 1L;
        sealedDoneEpoch = baselineEpoch;
        doneEpoch = baselineEpoch;
        groupedEpoch = baselineEpoch;
        entityEpoch = baselineEpoch;
        // Publish domain last so map readers see one coherent baseline.
        domain = target;
    }

    boolean tryBeginDomainRebaseSeal() {
        return currentWorker.compareAndSet(null, DOMAIN_REBASE_SEAL);
    }

    void commitDomainRebaseSeal(EpochDomain target, long baselineEpoch) {
        if (target == null || currentWorker.get() != DOMAIN_REBASE_SEAL) {
            throw new IllegalStateException(
                    "region domain rebase lost its exclusive seal");
        }
        sealedDoneEpoch = baselineEpoch;
        doneEpoch = baselineEpoch;
        groupedEpoch = baselineEpoch;
        entityEpoch = baselineEpoch;
        // Publish domain last so post-seal claimants see the full new baseline.
        domain = target;
    }

    void releaseDomainRebaseSeal() {
        if (!currentWorker.compareAndSet(DOMAIN_REBASE_SEAL, null)) {
            throw new IllegalStateException("region domain rebase seal was not held");
        }
    }

    public synchronized void noteChunk(long packedChunkPos) {
        observedChunks.add(packedChunkPos);
    }

    public synchronized int observedChunkCount() {
        return observedChunks.size();
    }

    @Override
    public String toString() {
        return "Region#" + id + "[key=" + Long.toHexString(gridKey) + ", "
                + level.dimension().identifier() + ", observed=" + observedChunkCount() + "]";
    }
}
