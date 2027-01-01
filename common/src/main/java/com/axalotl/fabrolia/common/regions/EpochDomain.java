package com.axalotl.fabrolia.common.regions;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * One color-DAG scheduling timeline: an epoch counter plus its entity-phase barrier.
 * Every {@link Region} belongs to one domain ({@link Region#domain}): {@code RegionizedServer.globalDomain}
 * in sync mode and for unpopulated gap regions, or {@link IslandRegistry.PIsland#domain} in async mode.
 *
 * <p>Reassigning {@link Region#domain} must reset all six region epoch stamps through
 * {@code RegionizedServer.rebaseDomainEpochAtSafePoint} at a safe point with no unit or dispatch in flight.
 *
 * <p>Two islands are at least two unpopulated cells apart, so no same-tick effect chain links them: ColorGate
 * ignores cross-domain neighbours.
 */
final class EpochDomain {

    private static final long TICK_TOKEN_EPOCH_MASK = (1L << 48) - 1L;
    /** Distinct prefix per domain, so tokens of two timelines never collide at equal epochs. Starts at
     *  {@code 1L << 48} so token 0 (unmarked) is never produced. */
    private static final AtomicLong NEXT_TICK_TOKEN_PREFIX = new AtomicLong(1L << 48);

    /** Bumped once per drive (level tick in sync mode, island tick unit in async mode). */
    volatile long epoch;

    /** Epoch whose entity dispatch has run. Done-publication is forbidden until this matches {@link #epoch}:
     *  before dispatch decides who owes an entity phase, "complete" is undecidable. */
    volatile long dispatchedEpoch;

    /**
     * Epoch whose region-map membership was closed for entity dispatch. Creators hold
     * {@link #regionCreationGate} READ (global domain uses the level topology WRITE lock); dispatch writes
     * this cut under WRITE. Creators before the cut start at {@code E - 1}; after it, at {@code E}.
     */
    volatile long entityDispatchCutEpoch = Long.MIN_VALUE;

    /**
     * Per-domain region-creation gate (fair so continuous creation cannot starve a cut).
     * Lock order: level topology READ, then this READ; WRITE never takes the level lock.
     */
    final ReentrantReadWriteLock regionCreationGate = new ReentrantReadWriteLock(true);

    /** Queue-only decision and join admitting an island's serial entity pass. */
    volatile long queueOnlyEntityEpoch = Long.MIN_VALUE;
    volatile long islandEntityQueueEpoch = Long.MIN_VALUE;
    volatile CompletableFuture<Void> islandEntityQueueBarrier;

    /** Immutable member list of the dispatch that armed {@link #dispatchedEpoch}; Main's heal scope. */
    volatile List<Region> healScope = List.of();

    /** Publication receipt for the current entity dispatch; consumers cannot claim until accepted. */
    volatile EntityDispatchPublication entityDispatchPublication = EntityDispatchPublication.ACCEPTED_PUBLICATION;

    static final class EntityDispatchPublication {
        private static final AtomicIntegerFieldUpdater<EntityDispatchPublication> GROUP_RECEIPTS =
                AtomicIntegerFieldUpdater.newUpdater(EntityDispatchPublication.class, "groupReceipts");
        private static final int OFFERING = 0;
        private static final int ACCEPTED = 1;
        private static final int CANCELLED = 2;
        private static final EntityDispatchPublication ACCEPTED_PUBLICATION =
                new EntityDispatchPublication(ACCEPTED);

        private final AtomicInteger state;
        /** Generation-local ready-lane receipts so late duplicate entries close safely after the next dispatch. */
        private final AtomicInteger readyReceipts = new AtomicInteger();
        /** Active legacy group roots, including queued successors. */
        private volatile int groupReceipts;
        /** Treiber stack of consumers parked in {@link #awaitAccepted}, drained on decision. */
        private final AtomicReference<Waiter> waiters = new AtomicReference<>();

        private static final class Waiter {
            final Thread thread;
            Waiter next;

            Waiter(Thread thread) {
                this.thread = thread;
            }
        }

        EntityDispatchPublication() {
            this(OFFERING);
        }

        private EntityDispatchPublication(int initial) {
            state = new AtomicInteger(initial);
        }

        void accept() {
            if (!state.compareAndSet(OFFERING, ACCEPTED)) {
                throw new IllegalStateException("entity dispatch publication was already decided");
            }
            wakeWaiters();
        }

        void cancel() {
            if (state.compareAndSet(OFFERING, CANCELLED)) wakeWaiters();
        }

        boolean isAccepted() {
            return state.get() == ACCEPTED;
        }

        /** Called after the decision write; a waiter pushed later re-reads state before parking. */
        private void wakeWaiters() {
            for (Waiter w = waiters.getAndSet(null); w != null; w = w.next) {
                LockSupport.unpark(w.thread);
            }
        }

        boolean awaitAccepted() {
            int observed;
            int spins = 64;
            Waiter self = null;
            while ((observed = state.get()) == OFFERING) {
                if (spins-- > 0) {
                    Thread.onSpinWait();
                } else if (self == null) {
                    // Register, then re-check state before parking; decision writes state before draining.
                    self = new Waiter(Thread.currentThread());
                    Waiter head;
                    do {
                        head = waiters.get();
                        self.next = head;
                    } while (!waiters.compareAndSet(head, self));
                } else {
                    // Decision unparks registered waiters; bound covers spurious or consumed permits.
                    LockSupport.parkNanos(this, 100_000L);
                }
            }
            return observed == ACCEPTED;
        }

        /** Open before linking the tagged ready node into its CLQ. */
        void openReadyReceipt() {
            int outstanding = readyReceipts.incrementAndGet();
            if (outstanding <= 0) {
                throw new IllegalStateException("entity-ready receipt counter overflow");
            }
        }

        /** Close once, after publication cancellation or the full consumer tail. */
        void closeReadyReceipt() {
            int outstanding = readyReceipts.decrementAndGet();
            if (outstanding < 0) {
                throw new IllegalStateException("entity-ready receipt counter underflow");
            }
        }

        boolean hasReadyReceipts() {
            return readyReceipts.get() > 0;
        }

        int readyReceiptCount() {
            return readyReceipts.get();
        }

        void openGroupReceipt() {
            GROUP_RECEIPTS.incrementAndGet(this);
        }

        void closeGroupReceipt() {
            GROUP_RECEIPTS.decrementAndGet(this);
        }

        boolean hasGroupReceipts() {
            return groupReceipts > 0;
        }
    }

    /**
     * Per-timeline {@code ServerLevel.handlingTick}: true during scheduled-tick and block-event phases,
     * false during entity/BE phases so {@code PistonBaseBlock.checkIfExtend} sees this island's phase.
     */
    volatile boolean handlingTickPhase;

    /** Destination halves of cross-dimension teleports staged during this domain's phases. */
    final ConcurrentLinkedQueue<CrossDimArrivals.StagedOp> crossDimStage = new ConcurrentLinkedQueue<>();

    /**
     * Cross-region effects deferred into this timeline (MPSC: workers offer, one drainer per tick).
     * Global domain drains on Main after the phase pump; island domains drain between entity barrier and BEs.
     */
    final ConcurrentLinkedQueue<Runnable> deferredOps = new ConcurrentLinkedQueue<>();

    /**
     * Island-local game time for {@code getGameTime} readers: set to {@code L + 1} at unit dispatch and
     * held between units (matching vanilla). {@code 0} (global domain) falls through to the level clock.
     */
    volatile long unitGameTime;

    /** The {@link #unitGameTime} of the entity phase represented by {@link #tickToken()}. */
    volatile long entityPhaseTime;

    /** Owning island, or {@code null} for the global domain. Volatile for lockless cross-thread readers. */
    volatile IslandRegistry.PIsland owner;

    /** Replaced at topology commit while the owner is quiescent. */
    volatile IslandChunks chunks;

    private volatile long tickTokenPrefix = NEXT_TICK_TOKEN_PREFIX.getAndAdd(1L << 48);

    /**
     * Adopts {@code pred}'s prefix, epoch and entityPhaseTime at a rebuild/split safe point so entities
     * already ticked under {@code pred} stay marked until this domain's next {@code epoch++}.
     */
    void adoptTickIdentityFrom(EpochDomain pred) {
        if (pred == null || pred == this) return;
        tickTokenPrefix = pred.tickTokenPrefix;
        epoch = pred.epoch;
        entityPhaseTime = pred.entityPhaseTime;
    }

    /** Per-entity dedup token for the current epoch. */
    long tickToken() {
        return tickTokenPrefix | (epoch & TICK_TOKEN_EPOCH_MASK);
    }

    /** At the unit head, before the epoch advances: the {@link #tickToken()} of the unit's entity phase. */
    long nextTickToken() {
        return tickTokenPrefix | (epoch + 1L & TICK_TOKEN_EPOCH_MASK);
    }

    void beginEntityPhase() {
        entityPhaseTime = unitGameTime;
        epoch++;
    }

    /** Compare the source's phase with the phase immediately before the destination's next entity pass. */
    long tickMarkLagFrom(EpochDomain from) {
        if (owner == null || from.owner == null) return 0L;
        return from.completedEntityPhaseTime() - completedEntityPhaseTime();
    }

    private long completedEntityPhaseTime() {
        long phase = entityPhaseTime;
        // A new or restarted timeline may have no phase yet, or an inherited stamp from its old clock.
        return phase > unitGameTime ? owner.logicalTick : Math.max(phase, owner.logicalTick);
    }

    /** A move does not consume an entity phase, even when it crosses a clock that already ran one. */
    static void carryTickMark(RegionKeyed entity, long from, long to, long lag) {
        if (from == to && lag == 0L) return;
        if (entity.fabrolia$carryRegionTickMark(from, markThrough(to, lag))) return;
        // A through-mark may be behind the destination epoch until the next actual entity pass.
        for (long offset = 1 - MainClock.OVERLOAD_LAG; offset < MainClock.OVERLOAD_LAG; offset++) {
            if (entity.fabrolia$carryRegionTickMark(throughToken(from, offset), markThrough(to, lag + offset))) return;
        }
    }

    private static long markThrough(long token, long remaining) {
        // An overloaded owner must not stall the arrival until it catches up.
        return remaining == 0 || remaining >= MainClock.OVERLOAD_LAG ? token : throughToken(token, remaining);
    }

    private static long throughToken(long token, long offset) {
        // A newborn can have epoch zero. A negative offset must not borrow from its prefix.
        long epochMask = RegionKeyed.UP_TO - 1L;
        return (token & ~epochMask) | RegionKeyed.UP_TO | ((token + offset) & epochMask);
    }
}
