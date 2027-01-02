package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import it.unimi.dsi.fastutil.longs.LongIterator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * One independent island tick executed on {@link RegionWorkerThread} under the island's claim and
 * {@link EpochDomain} timeline. A pending member barrier retains the island claim without pinning
 * the coordinator worker; the resumed tail rebinds the domain before entering remaining phases.
 *
 * <p>Phase order matches vanilla: unit-head tasks/arrivals/packets/functions -> scheduled ticks ->
 * raids -> chunk pass & block updates -> block events -> entity barrier & entity phase -> deferred
 * cross-region replay -> block entities -> tracking/player late -> chunk snapshots -> commit & L++.
 */
public final class IslandTickUnit {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-A2");
    static final long TICK_NANOS = 50_000_000L;
    private static final AtomicLong STALE_FOLLOWERS = new AtomicLong();
    private static final AtomicLong STALE_FOLLOWERS_REPORTED = new AtomicLong();
    private static final AtomicLong STALE_FOLLOWER_LAST_LOG_NANOS = new AtomicLong();
    private static final long STALE_FOLLOWER_LOG_INTERVAL_NANOS = 10_000_000_000L;

    private IslandTickUnit() {}

    /** Result of one publication attempt; {@link #ADVANCED} commits in the same scheduler cut as L++. */
    enum AttemptOutcome {
        NO_BODY,
        HOLD,
        ADVANCED,
        RETIRED
    }

    /**
     * Poll-only unit receipt (deliberately not a CompletableFuture so terminal publication invokes
     * no arbitrary callbacks that could race a later failure W; only unparks the registered pacer).
     */
    public static final class AttemptReceipt {
        static final long NO_FRONTIER_HOLD = Long.MIN_VALUE;

        private final AtomicBoolean terminal = new AtomicBoolean();
        private volatile AttemptOutcome outcome;
        private volatile long fromLogicalTick = Long.MIN_VALUE;
        private volatile long toLogicalTick = Long.MIN_VALUE;
        private volatile long frontierHoldRebuild = NO_FRONTIER_HOLD;
        private volatile Throwable failure;
        private volatile TemporalControl.Pacer watcher;

        AttemptReceipt() {}

        public boolean isDone() {
            return terminal.get();
        }

        /** Register before the next {@link #isDone} read so the terminal edge either precedes it or wakes
         *  {@code pacer}. */
        void wakeOnTerminal(TemporalControl.Pacer pacer) {
            watcher = pacer;
        }

        AttemptOutcome outcome() {
            return outcome;
        }

        long fromLogicalTick() {
            return fromLogicalTick;
        }

        long toLogicalTick() {
            return toLogicalTick;
        }

        /** Rebuild count seen before a frontier HOLD (published by {@link #outcome}), or {@link #NO_FRONTIER_HOLD} */
        long frontierHoldRebuild() {
            return frontierHoldRebuild;
        }

        void noteFrontierHold(long rebuildsSeen) {
            frontierHoldRebuild = rebuildsSeen;
        }

        Throwable failureOrNull() {
            return failure;
        }

        void requireUncommitted() {
            if (outcome != null || terminal.get()) {
                throw new IllegalStateException("island unit receipt was already committed");
            }
        }

        void commitOutcome(AttemptOutcome committed, long fromL, long toL) {
            fromLogicalTick = fromL;
            toLogicalTick = toL;
            outcome = committed; // publishes result fields
        }

        void finishSuccessfully() {
            if (!terminal.compareAndSet(false, true)) {
                throw new IllegalStateException("island unit receipt finished twice");
            }
            wakeWatcher();
        }

        void finishAfterFailure(Throwable selected) {
            if (selected == null) throw new NullPointerException("selected");
            failure = selected;
            if (terminal.compareAndSet(false, true)) wakeWatcher();
        }

        private void wakeWatcher() {
            TemporalControl.Pacer waiting = watcher;
            if (waiting != null) waiting.wake();
        }

        public void throwIfFailed() {
            Throwable selected = failure;
            if (selected != null) FailStops.<RuntimeException>rethrow(selected);
            RegionScheduler.throwWorkerFailureIfAny();
        }
    }

    /** Exact global-sprint request prepared while Main holds the island claim after older ordinary units drained. */
    static final class GlobalSprintRequest {
        final RegionizedServer runtime;
        final IslandRegistry.PIsland island;
        final long fromLogicalTick;
        final long toLogicalTick;
        final AttemptReceipt receipt;
        final UnitPublication publication;
        final Runnable queuedUnit;

        private GlobalSprintRequest(RegionizedServer runtime,
                                    IslandRegistry.PIsland island,
                                    long fromLogicalTick) {
            this.runtime = runtime;
            this.island = island;
            this.fromLogicalTick = fromLogicalTick;
            this.toLogicalTick = Math.addExact(fromLogicalTick, 1L);
            this.receipt = new AttemptReceipt();
            this.publication = new UnitPublication(runtime, island, receipt,
                    fromLogicalTick, false, Long.MIN_VALUE, 0L, this);
            this.queuedUnit = RegionScheduler.cancellableRoot(
                    publication, publication::cancelBeforeStart);
        }

        boolean tryClaim() {
            synchronized (island.unitAdmissionLock) {
                if (!runtime.asyncActive || island.retired
                        || island.globalSprintRequest != this || !island.globalSprintFenced) {
                    throw new IllegalStateException("global sprint unit lost its exact claim reservation");
                }
                // Sprint fence already suspends transfers; do not wait on a transfer prelude waiting on the fence.
                return island.unitClaim.compareAndSet(false, true);
            }
        }

        CopperIslandClaims.Window awaitClaims() {
            long lastReport = System.nanoTime();
            while (true) {
                receipt.throwIfFailed();
                receipt.requireUncommitted();
                CopperIslandClaims.Window window = runtime.copperContainers.tryUnit(runtime, island, this);
                if (window != CopperIslandClaims.Window.BUSY) return window;
                if (!RegionScheduler.poolRunning()) {
                    throw new IllegalStateException("global sprint unit lost its worker pool before claim");
                }
                long now = System.nanoTime();
                if (now - lastReport > 5_000_000_000L) {
                    lastReport = now;
                    LOGGER.warn("[async-islands] global sprint waiting for source or container claim: {}",
                            IslandCommands.claimForensics(island));
                }
                LockSupport.parkNanos(this, 20_000L);
            }
        }

        void start() {
            try {
                if (!RegionScheduler.enqueueUnit(runtime, queuedUnit)) {
                    throw new IllegalStateException(
                            "global sprint unit publication was refused by its live generation");
                }
                publication.accept();
            } catch (Throwable publicationFailure) {
                Throwable failure = RegionScheduler.publishFatalAndSelectWinner(
                        runtime, publicationFailure);
                try {
                    publication.cancelBeforeStart(failure);
                } catch (Throwable cleanupFailure) {
                    failure = FailStops.publishMergedFailure(failure, cleanupFailure);
                }
                if (queuedUnit instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
                    try {
                        cancellable.cancelQueuedBeforeStartWithFailure(failure);
                    } catch (Throwable cleanupFailure) {
                        failure = FailStops.publishMergedFailure(failure, cleanupFailure);
                    }
                }
                FailStops.<RuntimeException>rethrow(failure);
            }
        }
    }

    static void installGlobalSprintFence(RegionizedServer runtime, IslandRegistry.PIsland island) {
        synchronized (island.unitAdmissionLock) {
            if (!runtime.asyncActive || island.retired
                    || island.globalSprintFenced
                    || island.globalSprintRequest != null) {
                throw new IllegalStateException(
                        "cannot install a fresh global sprint fence for island#" + island.id);
            }
            island.globalSprintFenced = true;
        }
    }

    static GlobalSprintRequest prepareGlobalSprintRequest(
            RegionizedServer runtime, IslandRegistry.PIsland island) {
        long fromLogicalTick;
        synchronized (island.unitAdmissionLock) {
            if (!runtime.currentThreadHoldsAllClaims() || !island.unitClaim.get()
                    || !island.globalSprintFenced
                    || island.globalSprintRequest != null
                    || island.submitQueued.get()
                    || !runtime.asyncActive || island.retired) {
                throw new IllegalStateException(
                        "global sprint request was not prepared at an exact quiescent boundary"
                                + " for island#" + island.id);
            }
            fromLogicalTick = island.logicalTick;
        }
        // Allocate outside unitAdmissionLock; Main holds unitClaim and the fence blocks ordinary submissions.
        GlobalSprintRequest request = new GlobalSprintRequest(runtime, island, fromLogicalTick);
        synchronized (island.unitAdmissionLock) {
            if (!runtime.currentThreadHoldsAllClaims() || !island.unitClaim.get()
                    || !island.globalSprintFenced
                    || island.globalSprintRequest != null
                    || island.submitQueued.get()
                    || island.logicalTick != fromLogicalTick
                    || !runtime.asyncActive || island.retired) {
                throw new IllegalStateException(
                        "global sprint boundary changed while preparing island#" + island.id);
            }
            if (!island.submitQueued.compareAndSet(false, true)) {
                throw new IllegalStateException(
                        "global sprint lost its reserved unit publication for island#" + island.id);
            }
            island.globalSprintRequest = request;
            return request;
        }
    }

    static void closeGlobalSprintRequest(GlobalSprintRequest request) {
        AttemptReceipt receipt = request.receipt;
        receipt.throwIfFailed();
        synchronized (request.island.unitAdmissionLock) {
            IslandRegistry.PIsland island = request.island;
            if (island.globalSprintRequest != request
                    || !island.globalSprintFenced
                    || island.submitQueued.get()
                    || !receipt.isDone()
                    || receipt.outcome() != AttemptOutcome.ADVANCED
                    || receipt.fromLogicalTick() != request.fromLogicalTick
                    || receipt.toLogicalTick() != request.toLogicalTick
                    || island.logicalTick != request.toLogicalTick) {
                throw new IllegalStateException(
                        "global sprint receipt did not prove exactly one L advance"
                                + " for island#" + island.id);
            }
            island.globalSprintRequest = null;
            island.globalSprintFenced = false;
        }
    }

    static Throwable cancelGlobalSprintRequest(GlobalSprintRequest request, Throwable primary) {
        Throwable failure = primary;
        try {
            request.publication.cancelBeforeStart(failure);
        } catch (Throwable cleanupFailure) {
            failure = FailStops.publishMergedFailure(failure, cleanupFailure);
        }
        if (request.queuedUnit instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
            try {
                cancellable.cancelQueuedBeforeStartWithFailure(failure);
            } catch (Throwable cleanupFailure) {
                failure = FailStops.publishMergedFailure(failure, cleanupFailure);
            }
        }
        // If already RUNNING, wait for natural worker cleanup and TERMINAL instead of forging a receipt.
        while (!request.publication.isTerminalDisposition()) {
            Thread.onSpinWait();
            LockSupport.parkNanos(20_000L);
        }
        if (!request.receipt.isDone()) {
            failure = FailStops.publishMergedFailure(failure, new IllegalStateException(
                    "terminal global sprint publication retained a live receipt"
                            + " for island#" + request.island.id));
            request.receipt.finishAfterFailure(failure);
        }
        int ownershipFault = 0;
        try {
            synchronized (request.island.unitAdmissionLock) {
                if (request.island.globalSprintRequest == request) {
                    if (!request.island.globalSprintFenced) {
                        ownershipFault = 1;
                    }
                    request.island.submitQueued.set(false);
                    request.island.globalSprintRequest = null;
                    request.island.globalSprintFenced = false;
                } else if (request.island.globalSprintRequest != null
                        || request.island.globalSprintFenced) {
                    ownershipFault = 2;
                }
            }
        } catch (Throwable cleanupFailure) {
            failure = FailStops.publishMergedFailure(failure, cleanupFailure);
        }
        if (ownershipFault != 0) {
            failure = FailStops.publishMergedFailure(failure, new IllegalStateException(
                    (ownershipFault == 1
                            ? "global sprint request lost its owned fence"
                            : "global sprint cleanup refused a foreign fence owner")
                            + " for island#" + request.island.id));
        }
        return failure;
    }

    static Throwable clearGlobalSprintFence(IslandRegistry.PIsland island, Throwable primary) {
        Throwable failure = primary;
        try {
            synchronized (island.unitAdmissionLock) {
                if (island.globalSprintRequest == null) {
                    island.globalSprintFenced = false;
                }
            }
        } catch (Throwable cleanupFailure) {
            failure = FailStops.publishMergedFailure(failure, cleanupFailure);
        }
        return failure;
    }

    /** Submits one tick unit to the pool's unit lane; failures propagate to Main rather than skipping a tick. */
    public static AttemptReceipt submitUnit(RegionizedServer rs, IslandRegistry.PIsland island) {
        AttemptReceipt receipt = new AttemptReceipt();
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() ->
                    submitStampedEntered(rs, island, receipt, island.logicalTick,
                            false, Long.MIN_VALUE, 0L));
        } catch (Throwable submissionFailure) {
            Throwable failure = RegionScheduler.publishFatalAndSelectWinner(rs, submissionFailure);
            receipt.finishAfterFailure(failure);
            FailStops.<RuntimeException>rethrow(failure);
        }
        return receipt;
    }

    /** Deadline-drive/pacer submission stamped with current L and deadline to reject stale followers after claim. */
    public static AttemptReceipt submitDeadlineUnit(RegionizedServer rs,
                                                     IslandRegistry.PIsland island,
                                                     long nowNanos, long slackNanos) {
        AttemptReceipt receipt = new AttemptReceipt();
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                var srv = RegionScheduler.getServer();
                if (TemporalControl.manuallyDriven(srv) || srv != null && !srv.tickRateManager().runsNormally()) {
                    commitAndFinishReceipt(receipt, AttemptOutcome.NO_BODY,
                            island.logicalTick, island.logicalTick);
                    return;
                }
                // Capture L before deadline so an intervening completion invalidates either L or the deadline stamp.
                long submittedAtL = island.logicalTick;
                long deadline = island.nextDeadlineNanos;
                if (deadline != 0 && deadline > nowNanos + slackNanos) {
                    commitAndFinishReceipt(receipt, AttemptOutcome.NO_BODY, submittedAtL, submittedAtL);
                    return;
                }
                submitStampedEntered(rs, island, receipt, submittedAtL, true, deadline, slackNanos);
            });
        } catch (Throwable submissionFailure) {
            Throwable failure = RegionScheduler.publishFatalAndSelectWinner(rs, submissionFailure);
            receipt.finishAfterFailure(failure);
            FailStops.<RuntimeException>rethrow(failure);
        }
        return receipt;
    }

    private static void submitStampedEntered(RegionizedServer rs,
                                             IslandRegistry.PIsland island,
                                             AttemptReceipt receipt,
                                             long submittedAtL,
                                             boolean frontierBound,
                                             long submittedDeadlineNanos,
                                             long deadlineSlackNanos) {
        // Vanilla's frozen tick runs no simulation, and a frozen /tick step admits one unit at the server's frame:
        // wall deadlines must not add more while frozen or manually driven.
        var srv = RegionScheduler.getServer();
        if (TemporalControl.manuallyDriven(srv) || srv != null && !srv.tickRateManager().runsNormally()) {
            commitAndFinishReceipt(receipt, AttemptOutcome.NO_BODY, island.logicalTick, island.logicalTick);
            return;
        }
        if (RegionScheduler.ownsExactExecutionTurn()) {
            // An ordinary unit requires a region worker; do not reserve a root the paused turn could wait on.
            long currentL = island.logicalTick;
            commitAndFinishReceipt(receipt, AttemptOutcome.NO_BODY, currentL, currentL);
            return;
        }
        boolean refused;
        synchronized (island.unitAdmissionLock) {
            if (island.globalSprintFenced
                    || (rs != null && rs.globalSprintAdmissionFenced)
                    || (srv != null && srv.tickRateManager().isSprinting())) {
                refused = true;
            } else {
                refused = !island.submitQueued.compareAndSet(false, true);
            }
        }
        if (refused) {
            commitAndFinishReceipt(receipt, AttemptOutcome.NO_BODY, island.logicalTick, island.logicalTick);
            return;
        }
        UnitPublication publication = new UnitPublication(rs, island, receipt,
                submittedAtL, frontierBound, submittedDeadlineNanos, deadlineSlackNanos, null);
        Runnable queuedUnit = null;
        try {
            queuedUnit = RegionScheduler.cancellableRoot(publication, publication::cancelBeforeStart);
            if (!RegionScheduler.enqueueUnit(rs, queuedUnit)) {
                publication.retireBeforeStart();
                return;
            }
            publication.accept();
            return;
        } catch (Throwable publicationFailure) {
            Throwable failure = RegionScheduler.publishFatalAndSelectWinner(rs, publicationFailure);
            try {
                publication.cancelBeforeStart(failure);
            } catch (Throwable cleanupFailure) {
                failure = FailStops.publishMergedFailure(failure, cleanupFailure);
            }
            if (queuedUnit instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
                try {
                    cancellable.cancelQueuedBeforeStartWithFailure(failure);
                } catch (Throwable cleanupFailure) {
                    failure = FailStops.publishMergedFailure(failure, cleanupFailure);
                }
            }
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    private static void commitAndFinishReceipt(AttemptReceipt receipt,
                                               AttemptOutcome outcome,
                                               long fromL,
                                               long toL) {
        receipt.requireUncommitted();
        RegionScheduler.commitSuccessIfHealthy(() -> {
            receipt.commitOutcome(outcome, fromL, toL);
            receipt.finishSuccessfully();
        });
    }

    /**
     * Publication receipt for one unit root. Workers spin on OFFERING until accepted or cancelled,
     * so an offer-then-throw cancels the unentered root instead of running a ghost tick.
     */
    static final class UnitPublication implements Runnable {
        private static final int OFFERING = 0;
        private static final int ACCEPTED = 1;
        private static final int RUNNING = 2;
        private static final int TERMINAL = 3;
        private static final int CANCELLING = 4;
        private static final int CANCELLED = 5;

        private final RegionizedServer rs;
        private final IslandRegistry.PIsland island;
        private final AttemptReceipt receipt;
        private final long submittedAtL;
        private final boolean frontierBound;
        private final long submittedDeadlineNanos;
        private final long deadlineSlackNanos;
        private final GlobalSprintRequest globalSprintRequest;
        private final AtomicInteger state = new AtomicInteger(OFFERING);

        private AttemptOutcome terminalOutcome = AttemptOutcome.NO_BODY;
        private boolean claimAcquired;
        private CopperIslandClaims.Window containerClaims;
        private boolean bodyStarted;
        private boolean captureOpen;
        private boolean scheduledHold;
        /** Frontier hold for Main's pending rebuild, at this rebuild count. */
        private boolean frontierHeld;
        private long frontierHeldRebuild;
        private boolean bodyCompleted;
        private long start;
        private long lAtStart;
        private boolean contextOwned;
        private RegionWorkerThread contextWorker;
        private RegionWorkerPool.RetainedUnit retained;
        private BarrierJoin retainedBarrier;

        UnitPublication(RegionizedServer rs, IslandRegistry.PIsland island,
                        AttemptReceipt receipt, long submittedAtL,
                        boolean frontierBound, long submittedDeadlineNanos,
                        long deadlineSlackNanos,
                        GlobalSprintRequest globalSprintRequest) {
            this.rs = rs;
            this.island = island;
            this.receipt = receipt;
            this.submittedAtL = submittedAtL;
            this.frontierBound = frontierBound;
            this.submittedDeadlineNanos = submittedDeadlineNanos;
            this.deadlineSlackNanos = deadlineSlackNanos;
            this.globalSprintRequest = globalSprintRequest;
        }

        void accept() {
            if (!state.compareAndSet(OFFERING, ACCEPTED)) {
                throw new IllegalStateException("island unit publication was already decided");
            }
        }

        void cancelBeforeStart(Throwable failure) {
            while (true) {
                int observed = state.get();
                if (observed == RUNNING || observed == TERMINAL || observed == CANCELLED) {
                    return;
                }
                if (observed == CANCELLING) {
                    Thread.onSpinWait();
                    LockSupport.parkNanos(20_000L);
                    continue;
                }
                if (state.compareAndSet(observed, CANCELLING)) {
                    try {
                        synchronized (island.unitAdmissionLock) {
                            island.submitQueued.set(false);
                        }
                        receipt.finishAfterFailure(failure);
                    } finally {
                        // Post-cleanup terminal marker so strict failure waiters can trust it like TERMINAL.
                        state.set(CANCELLED);
                    }
                    return;
                }
            }
        }

        boolean isTerminalDisposition() {
            int observed = state.get();
            return observed == TERMINAL || observed == CANCELLED;
        }

        void retireBeforeStart() {
            if (!state.compareAndSet(OFFERING, CANCELLING)) {
                throw new IllegalStateException(
                        "entered island unit was retired as an unaccepted publication");
            }
            try {
                synchronized (island.unitAdmissionLock) {
                    island.submitQueued.set(false);
                }
                receipt.requireUncommitted();
                receipt.commitOutcome(AttemptOutcome.RETIRED, island.logicalTick, island.logicalTick);
                receipt.finishSuccessfully();
            } finally {
                state.set(CANCELLED);
            }
        }

        @Override
        public void run() {
            int observed;
            while ((observed = state.get()) == OFFERING || observed == CANCELLING) {
                Thread.onSpinWait();
            }
            if (observed == CANCELLED) return;
            if (!state.compareAndSet(ACCEPTED, RUNNING)) {
                if (state.get() == CANCELLED) return;
                throw new IllegalStateException("island unit publication executed twice");
            }
            runCoordinated();
        }

        private void runCoordinated() {
            Throwable failure = null;
            boolean suspended = false;
            try {
                try {
                    NetherPortalTransfers.beforeUnitAdmission();
                    if (!rs.asyncActive || island.retired) {
                        if (globalSprintRequest != null) {
                            throw new IllegalStateException(
                                    "global sprint unit lost its live island before claim");
                        }
                        terminalOutcome = AttemptOutcome.RETIRED;
                        return;
                    }
                    if (globalSprintRequest != null) {
                        containerClaims = globalSprintRequest.awaitClaims();
                        claimAcquired = true;
                    } else if (island.mainInterest() || rs.mainClaimsFenceActive()) {
                        // Yield to Main claim/fence/service interest; wake an idle Main for service requests.
                        if (island.mainServiceWanted()) RegionScheduler.requestMainSyncService();
                        return;
                    } else {
                        containerClaims = rs.copperContainers.tryUnit(rs, island, null);
                        if (containerClaims == CopperIslandClaims.Window.BUSY) {
                            long spinUntil = System.nanoTime() + 200_000L;
                            while (System.nanoTime() < spinUntil && !island.mainInterest() && !rs.mainClaimsFenceActive()) {
                                if ((containerClaims = rs.copperContainers.tryUnit(rs, island, null))
                                        != CopperIslandClaims.Window.BUSY) break;
                                Thread.onSpinWait();
                            }
                            if (containerClaims == CopperIslandClaims.Window.BUSY) {
                                if (island.mainServiceWanted()) RegionScheduler.requestMainSyncService();
                                return; // no body, no logical tick, and no claim retained on a miss
                            }
                        }
                        claimAcquired = true;
                    }
                } finally {
                    // Hold submitQueued across the claim attempt so idle saves cannot slip in and drop the unit.
                    synchronized (island.unitAdmissionLock) {
                        island.submitQueued.set(false);
                    }
                }
                // A rebuild may have taken and released this claim since the check above.
                if (island.retired) {
                    if (globalSprintRequest != null) {
                        throw new IllegalStateException(
                                "global sprint island retired after exact claim");
                    }
                    terminalOutcome = AttemptOutcome.RETIRED;
                    return;
                }
                // Main takes all island claims before writing asyncActive=false, so a post-release claim sees false
                // here.
                if (globalSprintRequest == null && !rs.asyncActive) {
                    terminalOutcome = AttemptOutcome.RETIRED;
                    return;
                }
                if (globalSprintRequest == null && TemporalControl.manuallyDriven(RegionScheduler.getServer())) return;
                if (globalSprintRequest != null
                        && (island.globalSprintRequest != globalSprintRequest
                            || !island.globalSprintFenced)) {
                    throw new IllegalStateException(
                            "global sprint request identity changed after exact claim");
                }
                // submitQueued reopens while the predecessor still runs, so its due deadline can queue a follower:
                // drop that one once L has advanced or the deadline moved.
                if (!IslandUnitAdmission.isFresh(submittedAtL, island.logicalTick)
                        || (frontierBound
                            && (!IslandUnitAdmission.isSameDeadline(submittedDeadlineNanos,
                                        island.nextDeadlineNanos)
                                || !IslandUnitAdmission.isDeadlineDue(island.nextDeadlineNanos,
                                        System.nanoTime(), deadlineSlackNanos)))) {
                    reportStaleFollower(island, submittedAtL);
                    if (globalSprintRequest != null) {
                        throw new IllegalStateException(
                                "global sprint unit did not start at its exact fromL="
                                        + globalSprintRequest.fromLogicalTick
                                        + " currentL=" + island.logicalTick);
                    }
                    return;
                }
                island.noteClaim("unit");
                start = System.nanoTime();
                lAtStart = island.logicalTick;
                bodyStarted = true;
                RegionScheduler.throwWorkerFailureIfAny();
                EpochDomain d = island.domain;
                // Candidate L shared across phases; committed only by the completion transaction.
                d.unitGameTime = lAtStart + 1;
                RegionWorkerThread me = (RegionWorkerThread) Thread.currentThread();
                // Extra copper claims are authenticated by the source's physical holder, so they pin the worker.
                boolean movable = globalSprintRequest == null
                        && (containerClaims == null || !containerClaims.requiresPhysicalOwner());
                if (movable) {
                    island.executionContext.enter(me);
                    contextOwned = true;
                    contextWorker = me;
                }
                EpochDomain previous = me.currentDomain;
                RegionizedServer previousRuntime = me.unitRuntime;
                me.unitRuntime = rs;
                me.currentDomain = d;
                try {
                    suspended = runHead(me, d, movable);
                } finally {
                    me.currentDomain = previous;
                    me.unitRuntime = previousRuntime;
                }
            } catch (Throwable thrown) {
                failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            } finally {
                if (!suspended) {
                    failure = finishAndRetire(failure);
                    if (failure != null) FailStops.<RuntimeException>rethrow(failure);
                }
            }
        }

        /** Runs scheduled work and events and publishes one finite member cut. */
        private boolean runHead(RegionWorkerThread me, EpochDomain d, boolean movable) {
            // Admit the due scheduled ticks before any command, task or arrival can meet vanilla's unique
            // (pos, type) entry. An open halo frontier holds the whole unit at this L until Main's rebuild; no
            // rebuild runs under this claim, so rebuildsSeen names the one the hold waits for.
            long rebuildsSeen = rs.topologyRebuilds;
            boolean frontierHold = globalSprintRequest == null
                    && rs.topologyRebuildPending()
                    && IslandScheduledTicks.hasOpenPopulatedFrontier(rs, d);
            frontierHeld = frontierHold;
            frontierHeldRebuild = rebuildsSeen;
            // A sprint or step frame must end in L+1 and cannot hold: a pulse in a chunk that is still loading
            // waits there alone, as in vanilla's sprint.
            boolean mayHold = globalSprintRequest == null;
            boolean scheduledHeadAdmitted = !frontierHold
                    && (!mayHold || IslandScheduledTicks.preflightIslandScheduled(
                            rs, d, d.unitGameTime));
            RegionScheduler.throwWorkerFailureIfAny();
            if (!scheduledHeadAdmitted) {
                scheduledHold = true;
                return false;
            }
            d.handlingTickPhase = true;
            captureOpen = true;
            IslandBlockEvents.beginUnitCapture(island);
            RegionScheduler.throwWorkerFailureIfAny();
            if (ScheduledTickIslandAdmission.shouldApplyUnitHead(
                    island.unitHeadAppliedL, d.unitGameTime)) {
                island.unitHeadAppliedL = d.unitGameTime;
                RegionScheduler.throwWorkerFailureIfAny();
                CommandShards.serviceIslandTasks(island);
                RegionScheduler.throwWorkerFailureIfAny();
            }
            RegionScheduler.throwWorkerFailureIfAny();
            // Whole cohorts before anything ticks: in vanilla arrivals precede the destination's entire tick.
            CrossDimArrivals.publishIsland(island);
            RegionScheduler.throwWorkerFailureIfAny();
            // Player packets, then functions, both outside handlingTick as in vanilla (a piston asks for it).
            d.handlingTickPhase = false;
            try {
                AsyncIslandPlayerTicks.replayHeadPackets(rs, island);
            } finally {
                d.handlingTickPhase = true;
            }
            RegionScheduler.throwWorkerFailureIfAny();
            if (ScheduledTickIslandAdmission.shouldApplyUnitHead(
                    island.functionHeadAppliedL, d.unitGameTime)) {
                island.functionHeadAppliedL = d.unitGameTime;
                d.handlingTickPhase = false;
                try {
                    IslandFunctionHead.runIslandHead(rs, island);
                } finally {
                    d.handlingTickPhase = true;
                }
                RegionScheduler.throwWorkerFailureIfAny();
            }
            boolean scheduledAdmitted = IslandScheduledTicks.runIslandScheduled(
                    rs, d, d.unitGameTime, mayHold);
            RegionScheduler.throwWorkerFailureIfAny();
            if (!scheduledAdmitted) {
                scheduledHold = true;
                if (!mayHold) {
                    throw new IllegalStateException(
                            "global sprint unit reached scheduled-tick HOLD at L="
                                    + d.unitGameTime);
                }
                return false;
            }
            RegionScheduler.throwWorkerFailureIfAny();
            RaidIslandDispatch.service(rs, island, rs.level);
            RegionScheduler.throwWorkerFailureIfAny();
            // Main arms only regions without an island owner.
            ((IslandChunkPassAccess) rs.level.getChunkSource())
                    .fabrolia$tickIslandChunks(rs, island, d.unitGameTime);
            RegionScheduler.throwWorkerFailureIfAny();
            // Vanilla's broadcast slot, before runBlockEvents: carries the previous unit's event/entity/BE changes and
            // this unit's changes so far. Clients simulate pistons themselves; a broadcast at the unit's tail would
            // give them a piston's final block before their own second push.
            // Deliberate deviation: a block changed by a packet that had to wait for the player's entity
            // turn reaches other watchers at most one island tick later than in vanilla; the actor is
            // corrected directly before its ACK.
            ((IslandBlockUpdateAccess) rs.level.getChunkSource())
                    .fabrolia$flushIslandBlockUpdates(rs, island);
            island.blockUpdateSlotNanos = System.nanoTime();
            RegionScheduler.throwWorkerFailureIfAny();
            // Vanilla's ChunkMap.tick() slot follows broadcastChangedChunks and precedes block events.
            AsyncIslandPlayerTicks.updateIslandChunkTracking(rs, island);
            RegionScheduler.throwWorkerFailureIfAny();
            IslandBlockEvents.runIslandEvents(rs, island, d);
            RegionScheduler.throwWorkerFailureIfAny();
            IslandBlockEvents.endUnitCapture(rs.level);
            captureOpen = false;
            RegionScheduler.throwWorkerFailureIfAny();
            PlayerTickOrder.beforeEntityPhase(rs, island);
            RegionScheduler.throwWorkerFailureIfAny();

            d.handlingTickPhase = false; // vanilla flips before entities
            d.beginEntityPhase();

            // Linearize core+halo membership against cold Region creation/replacement for this domain.
            ThreadedRegionizer regionizer = rs.regionizer();
            ArrayList<Region> coreAtCut =
                    new ArrayList<>(island.cells.size());
            ArrayList<Region> haloAtCut =
                    new ArrayList<>(island.haloCells.size());
            regionizer.lockDomainCreationCut(d);
            try {
                LongIterator it = island.cells.iterator();
                while (it.hasNext()) {
                    RegionScheduler.throwWorkerFailureIfAny();
                    Region r = regionizer.peekByGridKey(it.nextLong());
                    if (r != null) coreAtCut.add(r);
                }
                LongIterator hstamp = island.haloCells.iterator();
                while (hstamp.hasNext()) {
                    RegionScheduler.throwWorkerFailureIfAny();
                    Region r = regionizer.peekByGridKey(hstamp.nextLong());
                    if (r != null) haloAtCut.add(r);
                }
                d.entityDispatchCutEpoch = d.epoch;
            } finally {
                regionizer.unlockDomainCreationCut(d);
            }

            // Rebase only after releasing the cut write lock, as drained callbacks may create regions.
            ArrayList<Region> members =
                    new ArrayList<>(coreAtCut.size() + haloAtCut.size());
            for (int ri = 0, rn = coreAtCut.size(); ri < rn; ri++) {
                RegionScheduler.throwWorkerFailureIfAny();
                Region r = coreAtCut.get(ri);
                if (r.state() == RegionState.ACTIVE && r.domain == d) {
                    members.add(r);
                } else if (r.domain == d) {
                    // Stamp done so same-domain neighbors' ColorGate does not wait on an inactive core cell.
                    r.doneEpoch = d.epoch;
                } else if (r.state() == RegionState.ACTIVE) {
                    // A rebuild race left a stale domain on our own core cell. Main's lane skips it too, so without
                    // this heal nobody would tick it.
                    RegionizedServer.rebaseDomainEpochAtSafePoint(r, d);
                    members.add(r);
                }
            }
            // Active halo cells with entity/queue work join the phase (Main's lane skips them, so nobody else would
            // tick them); others are stamped done, or they would block the core's ColorGate.
            for (int ri = 0, rn = haloAtCut.size(); ri < rn; ri++) {
                RegionScheduler.throwWorkerFailureIfAny();
                Region hr = haloAtCut.get(ri);
                if (hr.domain != d) continue;
                if (hr.state() == RegionState.ACTIVE
                        && RegionizedServer.hasEntityDispatchWork(hr, true)) {
                    members.add(hr);
                } else {
                    hr.doneEpoch = d.epoch;
                }
            }
            RegionScheduler.throwWorkerFailureIfAny();
            // A queue callback can still spawn or move an entity: never pick racing bodies from pre-drain membership.
            boolean parallelCalculations = FabroliaConfig.islandEntityParallel;
            boolean previousDispatch = me.islandDispatchInFlight;
            me.islandDispatchInFlight = true;
            try {
                CompletableFuture<Void> barrier = rs.dispatchEntityPhase(d, members);
                if (movable && !barrier.isDone()) {
                    suspendAtBarrier(me, new BarrierJoin(rs, island, d, members, barrier), parallelCalculations);
                    return true;
                }
                awaitEntityBarrier(rs, island, d, members, barrier);
            } finally {
                me.islandDispatchInFlight = previousDispatch;
            }
            runAfterBarrier(me, d, parallelCalculations);
            return false;
        }

        private void suspendAtBarrier(RegionWorkerThread worker, BarrierJoin join, boolean parallelCalculations) {
            retainedBarrier = join;
            Runnable tail = () -> resumeAfterBarrier(join, parallelCalculations);
            var handle = RegionScheduler.retainUnit(rs, join::poll, this::abortRetained);
            retained = handle;
            island.executionContext.detach(worker);
            contextWorker = null;
            island.suspendClaimHolder();
            // May fire on the last region group's stack, so it only enqueues the tail. The pool shows the queued
            // slice to no worker before the current physical step has exited.
            join.barrier.whenComplete((ignored, dependencyFailure) -> {
                try {
                    handle.enqueue(tail);
                } catch (Throwable publicationFailure) {
                    RegionScheduler.publishFatalAndSelectWinner(rs, publicationFailure);
                }
            });
        }

        private void resumeAfterBarrier(BarrierJoin join, boolean parallelCalculations) {
            if (!join.stopPolling()) return;
            Throwable failure = null;
            RegionWorkerThread me = (RegionWorkerThread) Thread.currentThread();
            EpochDomain previous = me.currentDomain;
            RegionizedServer previousRuntime = me.unitRuntime;
            try {
                joinOriginal(join.barrier);
                RegionScheduler.throwWorkerFailureIfAny();
                island.resumeClaimHolder();
                island.executionContext.resume(me);
                contextWorker = me;
                me.unitRuntime = rs;
                me.currentDomain = join.domain;
                runAfterBarrier(me, join.domain, parallelCalculations);
            } catch (Throwable thrown) {
                failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            } finally {
                me.currentDomain = previous;
                me.unitRuntime = previousRuntime;
                failure = finishAndRetire(failure);
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }

        private void abortRetained(Throwable failure) {
            if (retainedBarrier.stopPolling()) finishAndRetire(failure);
        }

        /** Continues one joined member cut, with the claim physically bound here. */
        private void runAfterBarrier(RegionWorkerThread me, EpochDomain d, boolean parallelCalculations) {
            rs.tickIslandEntitiesInVanillaOrder(island, parallelCalculations);
            // Halo work admitted after the cutoff stays for the next unit (here it would run after the entities);
            // drain only a pre-entity participant's current-E leftovers.
            LongIterator hit = island.haloCells.iterator();
            while (hit.hasNext()) {
                RegionScheduler.throwWorkerFailureIfAny();
                Region hr = rs.regionizer().peekByGridKey(hit.nextLong());
                if (hr == null || hr.state() != RegionState.ACTIVE || hr.domain != d) {
                    continue;
                }
                if (hr.queue().isEmpty()) {
                    continue;
                }
                EpochDomain haloDomain = hr.domain;
                long haloEpoch = haloDomain != null
                        ? haloDomain.epoch : Long.MIN_VALUE;
                if (haloDomain != null
                        && haloDomain.dispatchedEpoch == haloEpoch
                        && (hr.groupedEpoch != haloEpoch
                            || hr.entityEpoch >= haloEpoch)) {
                    continue;
                }
                if (!hr.tryClaim(Thread.currentThread(), haloDomain, haloEpoch)) {
                    continue;
                }
                Region prevR = me.currentRegion;
                me.currentRegion = hr;
                Throwable haloFailure = null;
                try {
                    while (runOneHaloTask(hr.queue())) {
                    }
                } catch (Throwable thrown) {
                    haloFailure = RegionScheduler.publishFatalAndSelectWinner(thrown);
                }
                try {
                    me.currentRegion = prevR;
                    hr.release(Thread.currentThread());
                } catch (Throwable cleanupFailure) {
                    haloFailure = FailStops.publishMergedFailure(haloFailure, cleanupFailure);
                }
                try {
                    hr.finishClaimTransaction();
                } catch (Throwable cleanupFailure) {
                    haloFailure = FailStops.publishMergedFailure(haloFailure, cleanupFailure);
                }
                if (haloFailure != null) {
                    FailStops.<RuntimeException>rethrow(haloFailure);
                }
            }
            RegionScheduler.throwWorkerFailureIfAny();
            // Single-threaded: every member region is quiescent and no other island is reachable.
            RegionizedServer.drainDeferredOps(d);
            RegionScheduler.throwWorkerFailureIfAny();
            IslandBlockEntityTicks.tickIslandCells(rs.level, rs, island);
            RegionScheduler.throwWorkerFailureIfAny();
            // No block-update broadcast here: this unit's event, entity and BE changes go out in the next unit's
            // chunk slot, as in vanilla. Trackers of players with a pending late half wait for runLate.
            IslandEntityTracking.flush(rs, island);
            RegionScheduler.throwWorkerFailureIfAny();
            // Real players' listener tick, once, under this claim. Transport, disconnect and flush stay on Main;
            // Carpet's fake players have a combined early body and never enter this queue.
            AsyncIslandPlayerTicks.runLate(island);
            RegionScheduler.throwWorkerFailureIfAny();
            PlayerTickOrder.afterPlayersLate(island);
            ChunkDelivery.sealPending(rs, island);
            RegionScheduler.throwWorkerFailureIfAny();
            bodyCompleted = true;
        }

        private Throwable completePhases(Throwable unitFailure) {
            try {
                // Once per logical unit, never when the carrier suspends.
                IslandCommands.endLeaseAtUnitEnd(rs, island);
            } catch (Throwable leaseFailure) {
                unitFailure = FailStops.publishMergedFailure(unitFailure, leaseFailure);
            }
            try {
                if (island.logicalTick != lAtStart) {
                    throw new IllegalStateException("island logical clock changed mid-unit: "
                            + lAtStart + " -> " + island.logicalTick);
                }
            } catch (Throwable tailFailure) {
                unitFailure = FailStops.publishMergedFailure(unitFailure, tailFailure);
            }

            try {
                island.domain.handlingTickPhase = false;
                if (captureOpen) IslandBlockEvents.endUnitCapture(rs.level);
            } catch (Throwable cleanupFailure) {
                unitFailure = FailStops.publishMergedFailure(unitFailure, cleanupFailure);
            }

            if (unitFailure == null) {
                unitFailure = RegionScheduler.workerFailureOrNull();
            }
            // Flush the unit's outbox before the clock cut, not in the host worker's later cleanup.
            if (contextOwned) {
                try {
                    if (unitFailure == null) island.executionContext.finish(contextWorker);
                    else island.executionContext.finishAfter(contextWorker, unitFailure);
                } catch (Throwable contextFailure) {
                    unitFailure = FailStops.publishMergedFailure(unitFailure, contextFailure);
                }
                contextOwned = false;
                contextWorker = null;
            }
            if (unitFailure == null) {
                CrossDimArrivals.PreparedSeal preparedSeal = null;
                PreparedSuccessor preparedSuccessor = null;
                try {
                    if (scheduledHold) {
                        // Same L goes back to the pacer: no metrics, deadline or L write and no successor on this path.
                        preparedSeal = CrossDimArrivals.prepareSeal(island.domain);
                        RegionScheduler.throwWorkerFailureIfAny();
                        CrossDimArrivals.PreparedSeal sealCommit = preparedSeal;
                        if (ClockTrace.ENABLED) ClockTrace.held(island, lAtStart + 1, frontierHeld);
                        receipt.requireUncommitted();
                        RegionScheduler.commitSuccessIfHealthy(() -> {
                            sealCommit.commit();
                            island.domain.unitGameTime = island.logicalTick;
                            if (frontierHeld) {
                                // Publish rebuild count before the held L (read by MainClock.heldForRebuild).
                                island.frontierHeldRebuild = frontierHeldRebuild;
                                island.frontierHeldTick = lAtStart;
                                receipt.noteFrontierHold(frontierHeldRebuild);
                            }
                            receipt.commitOutcome(AttemptOutcome.HOLD,
                                    lAtStart, lAtStart);
                        });
                    } else {
                        if (!bodyCompleted) {
                            throw new IllegalStateException(
                                    "island unit reached completion without its full body");
                        }
                        // Vanilla works out light between two ticks; the next one starts at this commit.
                        island.light.handOver(rs);
                        // Order: prepare all that can fail, offer arrivals and the successor behind receipts under this
                        // claim, then publish the completion fields and receipts together.
                        CompletionPlan completion = prepareCompletion(island, start);
                        RegionScheduler.throwWorkerFailureIfAny();
                        preparedSeal = CrossDimArrivals.prepareSeal(island.domain);
                        RegionScheduler.throwWorkerFailureIfAny();
                        preparedSuccessor = globalSprintRequest == null
                                ? completion.prepareSuccessor()
                                : PreparedSuccessor.NONE;
                        RegionScheduler.throwWorkerFailureIfAny();
                        CrossDimArrivals.PreparedSeal sealCommit = preparedSeal;
                        PreparedSuccessor successorCommit = preparedSuccessor;
                        if (globalSprintRequest != null
                                && (island.globalSprintRequest
                                        != globalSprintRequest
                                    || completion.nextLogicalTick()
                                        != globalSprintRequest.toLogicalTick
                                    || lAtStart
                                        != globalSprintRequest.fromLogicalTick)) {
                            throw new IllegalStateException(
                                    "global sprint completion lost its exact L receipt");
                        }
                        receipt.requireUncommitted();
                        RegionScheduler.commitSuccessIfHealthy(() -> {
                            // The unit's only success point: clock, metrics, arrivals
                            // and successor all win before a failure, or none.
                            completion.commit();
                            sealCommit.commit();
                            successorCommit.commit();
                            receipt.commitOutcome(AttemptOutcome.ADVANCED,
                                    lAtStart, completion.nextLogicalTick());
                        });
                    }
                } catch (Throwable completionFailure) {
                    unitFailure = FailStops.publishMergedFailure(unitFailure, completionFailure);
                    if (preparedSuccessor != null) {
                        unitFailure = preparedSuccessor.cancel(unitFailure);
                    }
                    if (preparedSeal != null) {
                        unitFailure = preparedSeal.cancel(unitFailure);
                    }
                }
            }
            if (unitFailure != null) {
                try {
                    NetherPortalTransfers.abortDomain(island.domain, unitFailure);
                } catch (Throwable cleanupFailure) {
                    unitFailure = FailStops.publishMergedFailure(unitFailure, cleanupFailure);
                }
                island.domain.unitGameTime = island.logicalTick;
            }
            return unitFailure;
        }

        private Throwable finishAndRetire(Throwable failure) {
            try {
                if (retainedBarrier != null) retainedBarrier.stopPolling();
                return finishAttempt(failure);
            } finally {
                state.set(TERMINAL);
                if (retained != null) retained.close();
            }
        }

        private Throwable finishAttempt(Throwable failure) {
            if (bodyStarted) {
                try {
                    failure = completePhases(failure);
                } catch (Throwable tailFailure) {
                    failure = FailStops.publishMergedFailure(failure, tailFailure);
                }
            }
            // claimAcquired was set right after the CAS, so it decides the release even if noteClaim failed.
            if (claimAcquired && containerClaims != null) {
                try {
                    containerClaims.close();
                } catch (Throwable releaseFailure) {
                    failure = FailStops.publishMergedFailure(failure, releaseFailure);
                }
            }
            if (claimAcquired) {
                try {
                    island.clearClaim();
                } catch (Throwable releaseFailure) {
                    failure = FailStops.publishMergedFailure(failure, releaseFailure);
                }
                // Main's tick pass can miss a busy island every tick and serve two turns only once overdue.
                boolean wakeMain = island.queuedMainSync;
                if (wakeMain) island.queuedMainSync = false;
                try {
                    RemoteLinks.releaseUnit(island, receipt.outcome() == AttemptOutcome.ADVANCED);
                } catch (Throwable releaseFailure) {
                    failure = FailStops.publishMergedFailure(failure, releaseFailure);
                }
                claimAcquired = false;
                if (failure == null && (wakeMain || island.mainServiceWanted())) {
                    try {
                        RegionScheduler.requestMainSyncService();
                    } catch (Throwable wakeFailure) {
                        failure = FailStops.publishMergedFailure(failure, wakeFailure);
                    }
                }
            }
            if (failure == null) failure = RegionScheduler.workerFailureOrNull();
            if (failure == null) {
                try {
                    if (receipt.outcome() == null) {
                        AttemptOutcome completionOutcome = terminalOutcome;
                        RegionScheduler.commitSuccessIfHealthy(() -> {
                            receipt.commitOutcome(completionOutcome,
                                    submittedAtL, island.logicalTick);
                            receipt.finishSuccessfully();
                        });
                    } else {
                        RegionScheduler.commitSuccessIfHealthy(
                                // Wake only after claim and capture cleanup, which are part of the result.
                                receipt::finishSuccessfully);
                    }
                } catch (Throwable completionFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(
                            completionFailure);
                }
            }
            if (failure != null) {
                // Select the winning failure first; the receipt only notifies its waiter.
                failure = RegionScheduler.publishFatalAndSelectWinner(failure);
                receipt.finishAfterFailure(failure);
            }
            return failure;
        }
    }

    /** Successor prepared behind an OFFERING receipt before the unit success cut. */
    private static final class PreparedSuccessor {
        private static final PreparedSuccessor NONE =
                new PreparedSuccessor(null, null, null);

        private final UnitPublication unit;
        private final Runnable queuedUnit;
        private TemporalControl.Pacer.PreparedArm paced;

        private PreparedSuccessor(UnitPublication unit,
                                  Runnable queuedUnit,
                                  TemporalControl.Pacer.PreparedArm paced) {
            this.unit = unit;
            this.queuedUnit = queuedUnit;
            this.paced = paced;
        }

        static PreparedSuccessor unit(UnitPublication publication, Runnable queuedUnit) {
            return new PreparedSuccessor(publication, queuedUnit, null);
        }

        static PreparedSuccessor preparePaced(RegionizedServer runtime,
                                              IslandRegistry.PIsland island,
                                              long deadlineNanos) {
            // Allocate before prepareArmAfterUnit exposes an OFFERING node so only a field write remains.
            PreparedSuccessor prepared = new PreparedSuccessor(null, null, null);
            prepared.paced = TemporalControl.prepareArmAfterUnit(
                    runtime, island, deadlineNanos);
            return prepared;
        }

        void commit() {
            if (unit != null) unit.accept();
            if (paced != null) paced.commit();
        }

        Throwable cancel(Throwable primary) {
            Throwable failure = primary;
            if (unit != null) {
                try {
                    unit.cancelBeforeStart(failure);
                } catch (Throwable cleanupFailure) {
                    failure = FailStops.publishMergedFailure(failure, cleanupFailure);
                }
            }
            if (queuedUnit instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
                try {
                    cancellable.cancelQueuedBeforeStartWithFailure(failure);
                } catch (Throwable cleanupFailure) {
                    failure = FailStops.publishMergedFailure(failure, cleanupFailure);
                }
            }
            if (paced != null) {
                try {
                    failure = paced.cancel(failure);
                } catch (Throwable cleanupFailure) {
                    failure = FailStops.publishMergedFailure(failure, cleanupFailure);
                }
            }
            return failure;
        }
    }

    private static PreparedSuccessor prepareChainedSuccessor(
            RegionizedServer rs, IslandRegistry.PIsland island, long submittedAtL) {
        RegionScheduler.throwWorkerFailureIfAny();
        var server = RegionScheduler.getServer();
        if (TemporalControl.manuallyDriven(server) || server != null && !server.tickRateManager().runsNormally()) {
            return PreparedSuccessor.NONE;
        }
        synchronized (island.unitAdmissionLock) {
            if (island.globalSprintFenced
                    || (rs != null && rs.globalSprintAdmissionFenced)
                    || (server != null && server.tickRateManager().isSprinting())) {
                return PreparedSuccessor.NONE;
            }
            if (!island.submitQueued.compareAndSet(false, true)) {
                return PreparedSuccessor.NONE;
            }
        }
        AttemptReceipt receipt;
        UnitPublication publication = null;
        Runnable queuedUnit = null;
        try {
            receipt = new AttemptReceipt();
            publication = new UnitPublication(rs, island, receipt, submittedAtL,
                    false, Long.MIN_VALUE, 0L, null);
            queuedUnit = RegionScheduler.cancellableRoot(publication, publication::cancelBeforeStart);
            if (RegionScheduler.ownsExactExecutionTurn()) {
                throw new IllegalStateException(
                        "a chained island successor cannot publish inline in an exact turn");
            }
            if (!RegionScheduler.enqueueUnit(rs, queuedUnit)) {
                publication.retireBeforeStart();
                return PreparedSuccessor.NONE;
            }
            return PreparedSuccessor.unit(publication, queuedUnit);
        } catch (Throwable publicationFailure) {
            Throwable failure = RegionScheduler.publishFatalAndSelectWinner(rs,
                    publicationFailure);
            if (publication != null) {
                try {
                    publication.cancelBeforeStart(failure);
                } catch (Throwable cleanupFailure) {
                    failure = FailStops.publishMergedFailure(failure, cleanupFailure);
                }
            } else {
                synchronized (island.unitAdmissionLock) {
                    island.submitQueued.set(false);
                }
            }
            if (queuedUnit instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
                try {
                    cancellable.cancelQueuedBeforeStartWithFailure(failure);
                } catch (Throwable cleanupFailure) {
                    failure = FailStops.publishMergedFailure(failure, cleanupFailure);
                }
            }
            FailStops.<RuntimeException>rethrow(failure);
            return PreparedSuccessor.NONE;
        }
    }

    private static void joinOriginal(CompletableFuture<?> future) {
        try {
            future.join();
        } catch (CompletionException wrapped) {
            Throwable original = wrapped.getCause();
            FailStops.<RuntimeException>rethrow(
                    original == null ? wrapped : original);
        }
    }

    static void awaitEntityBarrier(
            RegionizedServer rs,
            IslandRegistry.PIsland island,
            EpochDomain d,
            ArrayList<Region> members,
            CompletableFuture<Void> barrier) {
        if (barrier.isDone()) {
            joinOriginal(barrier);
            RegionScheduler.throwWorkerFailureIfAny();
            return;
        }
        BarrierJoin join = new BarrierJoin(rs, island, d, members, barrier);
        OwnBarrierCursor ownHelpCursor = new OwnBarrierCursor();
        Thread coordinator = Thread.currentThread();
        barrier.whenComplete((ignored, failure) -> LockSupport.unpark(coordinator));
        // Bounded by pool liveness, so a barrier stranded by shutdown cannot spin this coordinator forever.
        while (!barrier.isDone() && RegionScheduler.poolRunning()) {
            RegionScheduler.throwWorkerFailureIfAny();
            // Help only this island's frontier and dependency lanes: the barrier may finish long before another
            // island's unbounded body returned. The lanes matter when every worker is a coordinator.
            boolean helped = helpOwnBarrierOnce(
                    rs, d, members, join.receiptPublication, ownHelpCursor);
            if (!helped && !barrier.isDone()) {
                helped = RegionScheduler.workerHelpBarrierDependenciesOnce();
            }
            join.poll();
            if (!helped) LockSupport.parkNanos(20_000L);
        }
        if (!barrier.isDone()) {
            RegionScheduler.throwWorkerFailureIfAny();
            throw new IllegalStateException(
                    "entity barrier remained incomplete after region pool stop");
        }
        joinOriginal(barrier);
        RegionScheduler.throwWorkerFailureIfAny();
    }

    /** One world/epoch cut shared by the retained and physical wait paths. */
    private static final class BarrierJoin {
        private final RegionizedServer rs;
        private final IslandRegistry.PIsland island;
        private final EpochDomain domain;
        private final ArrayList<Region> members;
        private final CompletableFuture<Void> barrier;
        private final EpochDomain.EntityDispatchPublication receiptPublication;
        private final EntityBarrierWatchdog barrierWatchdog;
        private boolean stopped;

        BarrierJoin(RegionizedServer rs, IslandRegistry.PIsland island, EpochDomain domain,
                    ArrayList<Region> members, CompletableFuture<Void> barrier) {
            this.rs = rs;
            this.island = island;
            this.domain = domain;
            this.members = members;
            this.barrier = barrier;
            receiptPublication = domain.entityDispatchPublication;
            barrierWatchdog = new EntityBarrierWatchdog(0, System.nanoTime());
        }

        /** Arbitrates resume/abort against recovery polling. */
        synchronized boolean stopPolling() {
            if (stopped) return false;
            stopped = true;
            return true;
        }

        synchronized void poll() {
            if (stopped || barrier.isDone()) return;
            EpochDomain d = domain;
            long observedNow = System.nanoTime();
            EntityBarrierWatchdog.Action watchdogAction =
                    barrierWatchdog.observe(
                            0,
                            observedNow,
                            receiptPublication.hasReadyReceipts());
            if (watchdogAction != EntityBarrierWatchdog.Action.WAIT
                    && anyMemberClaimHeld(island, d, members)) {
                watchdogAction = barrierWatchdog.observe(
                        0, observedNow, true);
            }
            if (watchdogAction == EntityBarrierWatchdog.Action.HEAL) {
                // Counts only accepted receipts, so a long wait before publication uses up no observation window.
                int acceptedRecoveries = rs.healIslandBarrier(members, d);
                observedNow = System.nanoTime();
                boolean exactWitness =
                        receiptPublication.hasReadyReceipts();
                watchdogAction = barrierWatchdog.afterHeal(
                        0, acceptedRecoveries,
                        observedNow, exactWitness);
            }
            // A live group receipt suppresses the leak verdict, not healing (it may wait on ColorGate).
            if (watchdogAction == EntityBarrierWatchdog.Action.FAIL
                    && !receiptPublication.hasGroupReceipts() && !barrier.isDone()) {
                // The contribution exists nowhere any more. Completing the barrier would skip a vanilla entity phase on
                // partial state, so report the member state and fail.
                StringBuilder fb = new StringBuilder(256);
                fb.append("BARRIER-LEAK island#").append(island.id)
                  .append(" L=").append(island.logicalTick)
                  .append(" receipts=")
                  .append(receiptPublication.readyReceiptCount())
                  .append(" epoch=").append(d.epoch).append(" members:");
                for (int mi = 0; mi < members.size(); mi++) {
                    Region m = members.get(mi);
                    Thread holder = m.currentWorker();
                    fb.append(" [").append(Long.toHexString(m.gridKey))
                      .append(" state=").append(m.state())
                      .append(" grouped=").append(m.groupedEpoch)
                      .append(" done=").append(m.doneEpoch)
                      .append(" sealed=").append(m.sealedDoneEpoch)
                      .append(" entity=").append(m.entityEpoch)
                      .append(" q=").append(m.queue().isEmpty() ? 0 : 1)
                      .append(holder == null ? "" : " holder=" + holder.getName())
                      .append(']');
                }
                throw new IllegalStateException(
                        "entity barrier lost a contribution: " + fb);
            }
        }
    }

    private static final class OwnBarrierCursor {
        int next;
    }

    /** Runs one local obligation in round-robin member order. A member past its entity phase counts too: a
     *  late queue item can make it the lower-color blocker. */
    private static boolean helpOwnBarrierOnce(
            RegionizedServer rs,
            EpochDomain domain,
            ArrayList<Region> members,
            EpochDomain.EntityDispatchPublication publication,
            OwnBarrierCursor ownerCursor) {
        int size = members.size();
        if (size == 0) {
            ownerCursor.next = 0;
            return false;
        }
        int startCursor = ownerCursor.next;
        int cursor = startCursor >= 0 && startCursor < size ? startCursor : 0;
        long epoch = domain.epoch;
        for (int scanned = 0; scanned < size; scanned++) {
            Region region = members.get(cursor);
            cursor++;
            if (cursor == size) cursor = 0;
            if (region.state() != RegionState.ACTIVE || region.domain != domain
                    || region.doneEpoch >= epoch) {
                continue;
            }
            // A held claim already makes the needed progress; do not spin on its CAS.
            if (region.queue().isEmpty() || !ColorGate.eligible(region, rs) || region.currentWorker() != null) {
                continue;
            }
            ownerCursor.next = cursor;
            return RegionScheduler.workerHelpOwnEntityOnce(
                    region, publication, epoch);
        }
        ownerCursor.next = cursor;
        return false;
    }

    private static void reportStaleFollower(IslandRegistry.PIsland island, long submittedAtL) {
        long total = STALE_FOLLOWERS.incrementAndGet();
        long now = System.nanoTime();
        long last = STALE_FOLLOWER_LAST_LOG_NANOS.get();
        if (now - last < STALE_FOLLOWER_LOG_INTERVAL_NANOS
                || !STALE_FOLLOWER_LAST_LOG_NANOS.compareAndSet(last, now)) {
            return;
        }
        long previous = STALE_FOLLOWERS_REPORTED.getAndSet(total);
        LOGGER.warn("[async-islands] discarded stale queued unit: total={} sinceLast={} "
                        + "island#{}/gen{} submittedL={} currentL={} claimInterest={} "
                        + "statusClaimWanted={} mainSyncWanted={} deadline={}",
                total, total - previous, island.id, island.gen, submittedAtL,
                island.logicalTick, island.claimInterestAnnounced(), island.statusClaimWanted,
                island.mainSyncWanted, island.nextDeadlineNanos);
    }

    private static CompletionPlan prepareCompletion(IslandRegistry.PIsland island,
                                                    long startNanos) {
        long end = System.nanoTime();
        long nextLogicalTick = island.logicalTick + 1;
        long cost = end - startNanos;
        long ema = island.emaUnitNanos;
        long mx = island.maxUnitNanos - (island.maxUnitNanos >> 6);
        long nextEma = ema == 0 ? cost : (ema * 3 + cost) >> 2;
        long nextMax = Math.max(cost, mx);
        long nextPaceCost = Math.min(cost, island.costNanos);
        long nextUnitsCompleted = island.unitsCompleted + 1;
        // Read before the pacing decisions: a command's ack then means a whole unit ran under its generation.
        long observedPacingGen = island.pacingGen;
        RegionizedServer rsT = RegionScheduler.forLevel(island.level);
        long tickNanos = rsT != null
                ? TemporalControl.effectiveTargetNanos(rsT, island) : TICK_NANOS;
        // Linked islands roll at the shared rate from a shared anchor: phase lock only, their clocks never merge.
        CrossDimLinks.Coupling coupling = island.crossDimCoupling;
        if (coupling != null) {
            long shared = coupling.sharedTargetNanos;
            if (shared > 0) {
                tickNanos = shared;
            }
        }
        long next = island.nextDeadlineNanos;
        long traceDeadline = next;
        long nextMissedDeadlines = island.missedDeadlines;
        long nextLagNanos = island.lagNanos;
        next = (next == 0 ? startNanos : next) + tickNanos;
        if (end - next >= tickNanos && catchUp(end - next, tickNanos)) {
            // Keep the grid and run late units back-to-back within vanilla's catch-up bound.
            CATCH_UP_UNITS.increment();
        } else if (end - next >= tickNanos) {
            // Beyond the catch-up bound: drop the backlog and re-anchor at completion. Never re-anchor on sub-tick
            // drift: the deadline would oscillate around the drive grid and starve quiet islands.
            CATCH_UP_SKIPS.increment();
            nextMissedDeadlines++;
            nextLagNanos += end - next;
            next = end;
        } else if (next > end) {
            nextLagNanos = Math.max(0, nextLagNanos - (next - end));
        }
        // Cap ahead-of-schedule deadlines (e.g. after sprint lockstep); 12ms grace avoids healthy early-submit jitter.
        if (next > end + tickNanos + 12_000_000L) {
            next = end + tickNanos;
        }
        TemporalControl.UnitCompletionDecision temporal = rsT == null
                ? null
                : TemporalControl.prepareUnitCompletion(rsT, island, nextLogicalTick);
        // Yield chaining when Main wants this claim or a fence/fail-closed condition is active.
        boolean fenceWaiting = island.mainInterest()
                || (rsT != null && rsT.mainClaimsFenceActive())
                || RegionWorkerPool.currentUnitChainMustYield()
                || island.retired
                || FabroliaConfig.asyncFailClosedTripped;
        boolean chain = rsT != null && !fenceWaiting
                && temporal != null && temporal.chain();
        if (chain) next = end;
        if (ClockTrace.ENABLED) {
            ClockTrace.unit(island, startNanos, end, nextLogicalTick, traceDeadline, next,
                    nextMissedDeadlines != island.missedDeadlines);
        }
        return new CompletionPlan(island, rsT, temporal, chain, nextLogicalTick,
                cost, nextPaceCost, nextEma, nextMax, nextUnitsCompleted,
                nextMissedDeadlines, nextLagNanos, next, observedPacingGen);
    }

    static final LongAdder CATCH_UP_UNITS = new LongAdder();
    static final LongAdder CATCH_UP_SKIPS = new LongAdder();

    /** True when an island {@code behindNanos} behind its grid keeps it instead of skipping backlog. */
    static boolean catchUp(long behindNanos, long tickNanos) {
        // On the Main clock a late unit missed no tick; its next deadline comes from Main's grid.
        if (tickNanos <= TemporalControl.globalIslandTargetNanos && OrderIds.islandsOnMainClock()) return true;
        return wallCatchUp(behindNanos, tickNanos);
    }

    /** Wall-clock catch-up bound matching vanilla's 1 s + 20 ticks backlog threshold. */
    static boolean wallCatchUp(long behindNanos, long tickNanos) {
        return behindNanos <= 1_000_000_000L + 20L * tickNanos;
    }

    static String catchUpDiagnostics() {
        return " catchUpUnits=" + CATCH_UP_UNITS.sum()
                + " catchUpSkips=" + CATCH_UP_SKIPS.sum();
    }

    /** Reflection/test facade for a standalone completion. */
    private static void complete(IslandRegistry.PIsland island, long startNanos) {
        CompletionPlan plan = prepareCompletion(island, startNanos);
        PreparedSuccessor successor = null;
        try {
            successor = plan.prepareSuccessor();
            PreparedSuccessor successorCommit = successor;
            RegionScheduler.commitSuccessIfHealthy(() -> {
                plan.commit();
                successorCommit.commit();
            });
        } catch (Throwable completionFailure) {
            Throwable failure = RegionScheduler.publishFatalAndSelectWinner(completionFailure);
            if (successor != null) failure = successor.cancel(failure);
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    private record CompletionPlan(
            IslandRegistry.PIsland island,
            RegionizedServer runtime,
            TemporalControl.UnitCompletionDecision temporal,
            boolean chain,
            long nextLogicalTick,
            long cost,
            long nextPaceCost,
            long nextEma,
            long nextMax,
            long nextUnitsCompleted,
            long nextMissedDeadlines,
            long nextLagNanos,
            long nextDeadlineNanos,
            long observedPacingGen) {

        PreparedSuccessor prepareSuccessor() {
            if (chain && !RegionWorkerPool.currentUnitChainMustYield()) {
                // Offered while this unit holds the claim, behind a receipt until the success cut publishes L. The
                // yield check repeats here because a cut may have been requested since completion was planned.
                return prepareChainedSuccessor(runtime, island, nextLogicalTick);
            }
            if (runtime != null) {
                return PreparedSuccessor.preparePaced(
                        runtime, island, nextDeadlineNanos);
            }
            return PreparedSuccessor.NONE;
        }

        void commit() {
            // Fixed-object atomic/field writes only: no allocation, logging,
            // collection mutation or task publication is permitted here.
            if (temporal != null) temporal.commit();
            island.costNanos = cost;
            island.paceCostNanos = nextPaceCost;
            island.emaUnitNanos = nextEma;
            island.maxUnitNanos = nextMax;
            island.unitsCompleted = nextUnitsCompleted;
            island.missedDeadlines = nextMissedDeadlines;
            island.lagNanos = nextLagNanos;
            island.nextDeadlineNanos = nextDeadlineNanos;
            island.appliedPacingGen = observedPacingGen;
            if (chain) island.chainedUnits++;
            // Logical completion is the final publication token.
            island.logicalTick = nextLogicalTick;
        }
    }

    private static boolean runOneHaloTask(RegionizedTaskQueue queue) {
        return RegionScheduler.callSuccessBooleanIfHealthy(() -> {
            Runnable task = queue.poll();
            if (task == null) return false;
            task.run();
            return true;
        });
    }

    private static long lastStallSampleNanos;

    /** True if any incomplete member still has a live worker claim (stalled in-flight, not leaked). */
    private static boolean anyMemberClaimHeld(IslandRegistry.PIsland island, EpochDomain d,
                                              ArrayList<Region> members) {
        boolean held = false;
        for (int i = 0; i < members.size(); i++) {
            Region m = members.get(i);
            Thread w = m.currentWorker();
            if (w == null || m.doneEpoch == d.epoch) {
                continue;
            }
            held = true;
            long now = System.nanoTime();
            if (now - lastStallSampleNanos > 3_000_000_000L) {
                lastStallSampleNanos = now;
                long ageMs = (now - m.claimAcquiredNanos) / 1_000_000L;
                StringBuilder sb = new StringBuilder(512);
                sb.append("STALLED-MEMBER island#").append(island.id)
                  .append(" L=").append(island.logicalTick)
                  .append(" region=").append(Long.toHexString(m.gridKey))
                  .append(" worker=").append(w.getName())
                  .append(" claimPath=").append(m.claimPath)
                  .append(" ageMs=").append(ageMs).append(" stack:");
                StackTraceElement[] st = w.getStackTrace();
                for (int f = 0; f < Math.min(st.length, 14); f++) {
                    sb.append(" <- ").append(st[f]);
                }
                LOGGER.warn("[async-islands] entity phase stalled in-flight (holding, not forcing): {}", sb);
            }
        }
        return held;
    }
}
