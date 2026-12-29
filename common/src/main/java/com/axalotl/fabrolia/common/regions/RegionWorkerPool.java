package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.scheduler.ReadyQueue;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.ObjLongConsumer;

/**
 * Region-worker pool (~cores-2 workers multiplexing all regions).
 * Ready regions are claimed with {@link Region#tryClaim}, published as {@code currentRegion},
 * drained, and released (rearming if more work arrived). Idle workers park up to 10ms as a missed-wake fallback.
 */
public final class RegionWorkerPool {
    private static final Logger LOGGER = LoggerFactory.getLogger(RegionWorkerPool.class);
    private static final AtomicInteger WORKER_COUNTER = new AtomicInteger();
    private static final int MAX_REGULAR_BEFORE_PROBE = 4;
    /** Parent step for worker -> foreign-executor handoffs. Clear with {@code set(null)}, never
     *  {@code remove()}, so repeated reads don't re-create the ThreadLocal entry. */
    private static final ThreadLocal<StepToken> CAUSAL_STEP = new ThreadLocal<>();

    /** Region workers store their causal step in a plain field; other threads use {@link #CAUSAL_STEP}. */
    private static StepToken causalStep() {
        return Thread.currentThread() instanceof RegionWorkerThread worker
                ? (StepToken) worker.causalStep : CAUSAL_STEP.get();
    }

    private static void setCausalStep(StepToken token) {
        if (Thread.currentThread() instanceof RegionWorkerThread worker) {
            worker.causalStep = token;
        } else {
            CAUSAL_STEP.set(token);
        }
    }

    /**
     * The last thread is a spare: every other one may hold an island unit that waits for Main, and then nobody would be
     * left for the work Main itself waits for. It sleeps until Main calls it.
     */
    private final Thread[] workers;
    private WorkerCores placement;
    private String placementStatus = "off";
    private volatile boolean spareCalled;
    private volatile boolean running;
    private boolean accepting;
    private final Object lifecycleLock = new Object();
    /** Threads waiting on {@link #lifecycleLock}. */
    private int lifecycleWaiters;
    private boolean stopping;
    /** Monotonic flag closing root admission before async-domain collapse; volatile so workers skip
     *  lifecycleLock for shutdown-only activity accounting during normal ticks. */
    private volatile boolean rootAdmissionClosed;
    private Thread drainOwner;
    private boolean terminated;
    private Throwable terminationFailure;
    private Throwable publicationFailure;
    /** First worker failure of this generation; never cleared or replaced. */
    private volatile Throwable fatalFailure;
    private volatile ServerLevel failedLevel;
    private Thread stoppingOwner;
    /** Exclusive physical-Main turn fence: new work may still be published, but workers pause new steps. */
    private boolean exactTurnPaused;
    private boolean exactTurnRequested;
    private Thread exactTurnOwner;
    private boolean exactReplayClosing;
    private long exactRootAdmissions;
    /** Non-causal roots arriving after the exact-turn cut, replayed on resume. */
    private final ConcurrentLinkedQueue<Runnable> exactDeferredRoots =
            new ConcurrentLinkedQueue<>();
    private final AtomicInteger activeSteps = new AtomicInteger();
    /** Published work held outside the pool's own CLQs (region/MAIN_SYNC). */
    private long externalObligations;
    /** Retained claims, tracked as external obligations for exact turn and stop. */
    private final ArrayList<RetainedUnit> retainedUnits = new ArrayList<>();
    /** Exited heads waiting for their barrier, ordered by poll deadline under lifecycleLock. */
    private final ArrayDeque<RetainedUnit> retainedPolls = new ArrayDeque<>();
    private volatile long nextRetainedPoll; // 0 if no poll is scheduled.
    /** Sole carrier allowed to shorten its idle park; assigned/cleared under lifecycleLock. */
    private RegionWorkerThread retainedPollWaiter;
    private long retainedParkDeadline; // Advertised timed park, or 0 if not parked/re-signal needed.
    private static final long RETAINED_POLL_INTERVAL_NANOS = 20_000L;
    private static final long IDLE_PARK_NANOS = 10_000_000L;
    private final LongSupplier retainedClock;
    private final ObjLongConsumer<RegionWorkerPool> idlePark;
    /** Region receipts still QUEUED; their next unit may follow a Main preparation turn. */
    private long queuedRegionalObligations;
    /** Completion epoch under {@link #lifecycleLock} preventing counter-to-zero ABA in stop's fixed point. */
    private long shutdownActivityEpoch;

    boolean isRunning() { return running; }

    /** True while running, before STOPPING, and without fatal failure; long-lived bodies poll this to exit. */
    boolean admitsRoots() {
        synchronized (lifecycleLock) {
            return running && accepting && fatalFailure == null;
        }
    }

    /** Rethrow the generation's first worker failure on the caller. */
    void throwIfFailed() {
        Throwable failure = fatalFailure;
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    boolean hasFatalFailure() {
        return fatalFailure != null;
    }

    Throwable fatalFailureOrNull() {
        return fatalFailure;
    }

    /** Close admission on first failure; running steps finish their finally chain without interrupt. */
    void publishFatalFailure(Throwable failure) {
        if (failure == null) throw new NullPointerException("failure");
        synchronized (lifecycleLock) {
            if (fatalFailure == null) select(failure);
            accepting = false;
            retainedPollWaiter = null;
            retainedParkDeadline = 0L;
            signalLifecycleWaiters();
        }
        for (Thread worker : workers) if (worker != null) LockSupport.unpark(worker);
    }

    /** Lifecycle monitor held: record first failure and the level whose island tick failed. */
    private void select(Throwable failure) {
        fatalFailure = failure;
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return;
        RegionizedServer unit = worker.unitRuntime;
        Region region = worker.currentRegion;
        failedLevel = unit != null ? unit.level : region != null ? region.level : null;
    }

    /** Level whose island tick failed first, or null. */
    ServerLevel failedLevelOrNull() {
        return failedLevel;
    }

    /** Select this generation's fatal winner without consulting stale orphan/test state. */
    Throwable publishAndSelectFatal(Throwable candidate) {
        if (candidate == null) candidate = new NullPointerException("fatal failure");
        publishFatalFailure(candidate);
        Throwable winner = fatalFailure;
        return winner == candidate ? winner : FailStops.mergeFailureCapped(winner, candidate);
    }

    /**
     * Linearize a non-blocking, already-offered success commit against first fatal selection.
     * Causal callers use volatile admission + terminal W checks; unowned callers take {@link #lifecycleLock}.
     */
    void commitSuccessIfHealthy(Runnable commit) {
        if (commit == null) throw new NullPointerException("commit");
        StepToken causalAuthority = currentThreadCausalStepForThisPoolOrNull();
        if (causalAuthority != null) {
            // Enclosing step/permit pins this generation; volatile W read is the admission cut.
            runAcceptedCausalBody(causalAuthority, commit);
            return;
        }
        Throwable failure;
        boolean selectedHere = false;
        synchronized (lifecycleLock) {
            failure = fatalFailure;
            if (failure == null) {
                try {
                    commit.run();
                    return;
                } catch (Throwable thrown) {
                    // Shares lifecycleLock with fatal selection so no peer can interleave a winner.
                    select(thrown);
                    accepting = false;
                    signalLifecycleWaiters();
                    failure = thrown;
                    selectedHere = true;
                }
            }
        }
        if (selectedHere) {
            for (Thread worker : workers) if (worker != null) LockSupport.unpark(worker);
        }
        FailStops.<RuntimeException>rethrow(failure);
    }

    /**
     * Admit one fallible success body against this generation's fatal cut, then run it outside
     * {@link #lifecycleLock}. Terminal cleanup also observes any peer fatal selected mid-run.
     */
    void runSuccessBodyIfHealthy(Runnable body) {
        if (body == null) throw new NullPointerException("body");
        StepToken causalAuthority = currentThreadCausalStepForThisPoolOrNull();
        if (causalAuthority != null) {
            runAcceptedCausalBody(causalAuthority, body);
            return;
        }
        ExternalPermit permit = reserveSuccessBodyPermit(false);

        runAcceptedExternalBody(permit, body);
    }

    /**
     * Generation-owned admission for the autonomous pacer: waits (without holding an ExternalPermit
     * or timing out) across an exact-turn pause rather than deferring or failing. Returns false only
     * if this generation closed normally before admission; rethrows any selected W.
     */
    boolean runPacerBodyIfHealthy(Runnable body) throws InterruptedException {
        if (body == null) throw new NullPointerException("body");
        ExternalPermit permit;
        synchronized (lifecycleLock) {
            while (fatalFailure == null
                    && running && accepting && !stopping && !terminated
                    && !rootAdmissionClosed
                    && (exactTurnRequested || exactTurnPaused
                            || exactReplayClosing)) {
                awaitLifecycleChange();
            }
            Throwable failure = fatalFailure;
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
            if (!running || !accepting || stopping || terminated
                    || rootAdmissionClosed) {
                return false;
            }
            // Re-entrant under lifecycleLock so no exact-turn request can interleave before reservation.
            permit = reserveSuccessBodyPermit(false);
        }
        runAcceptedExternalBody(permit, body);
        return true;
    }

    /** Run a nested success stage already pinned by its enclosing worker step or handoff permit. */
    private void runAcceptedCausalBody(StepToken authority, Runnable body) {
        beginCausalSuccessBodyIfHealthy(authority);
        Throwable failure = null;
        try {
            body.run();
        } catch (Throwable thrown) {
            failure = thrown;
        }
        failure = finishCausalSuccessBody(authority, failure);
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Run one already-accepted external obligation and always terminalize its permit. */
    private void runAcceptedExternalBody(ExternalPermit permit, Runnable body) {

        Throwable failure = null;
        boolean entered = false;
        StepToken previousAuthority = null;
        boolean authorityScopeAttempted = false;
        try {
            entered = permit.beginMainSync();
            if (!entered) {
                throw new IllegalStateException(
                        "success-only body lost its accepted generation permit");
            }
            previousAuthority = causalStep();
            authorityScopeAttempted = true;
            installExternalCausalAuthority(permit, previousAuthority);
            body.run();
        } catch (Throwable thrown) {
            failure = publishAndSelectFatal(thrown);
        } finally {
            if (authorityScopeAttempted) {
                try {
                    restoreCausalAuthority(previousAuthority);
                } catch (Throwable cleanup) {
                    failure = publishAndSelectFatal(
                            FailStops.mergeFailureCapped(failure, cleanup));
                }
            }
            if (entered) {
                failure = permit.finish(failure);
                if (failure != null) failure = publishAndSelectFatal(failure);
            } else if (permit.state.get() != ExternalPermit.TERMINAL) {
                failure = permit.cancelPublication(failure);
                if (failure != null) failure = publishAndSelectFatal(failure);
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Allocation-free boolean form used by hot publication paths. */
    boolean callSuccessBooleanIfHealthy(BooleanSupplier body) {
        if (body == null) throw new NullPointerException("body");
        StepToken causalAuthority = currentThreadCausalStepForThisPoolOrNull();
        if (causalAuthority != null) {
            return callAcceptedCausalBoolean(causalAuthority, body);
        }
        ExternalPermit permit = reserveSuccessBodyPermit(false);
        return callAcceptedExternalBoolean(permit, body);
    }

    private boolean callAcceptedExternalBoolean(
            ExternalPermit permit, BooleanSupplier body) {

        Throwable failure = null;
        boolean entered = false;
        boolean result = false;
        StepToken previousAuthority = null;
        boolean authorityScopeAttempted = false;
        try {
            entered = permit.beginMainSync();
            if (!entered) {
                throw new IllegalStateException(
                        "success-only body lost its accepted generation permit");
            }
            previousAuthority = causalStep();
            authorityScopeAttempted = true;
            installExternalCausalAuthority(permit, previousAuthority);
            result = body.getAsBoolean();
        } catch (Throwable thrown) {
            failure = publishAndSelectFatal(thrown);
        } finally {
            if (authorityScopeAttempted) {
                try {
                    restoreCausalAuthority(previousAuthority);
                } catch (Throwable cleanup) {
                    failure = publishAndSelectFatal(
                            FailStops.mergeFailureCapped(failure, cleanup));
                }
            }
            if (entered) {
                failure = permit.finish(failure);
                if (failure != null) failure = publishAndSelectFatal(failure);
            } else if (permit.state.get() != ExternalPermit.TERMINAL) {
                failure = permit.cancelPublication(failure);
                if (failure != null) failure = publishAndSelectFatal(failure);
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        return result;
    }

    private boolean callAcceptedCausalBoolean(
            StepToken authority, BooleanSupplier body) {
        beginCausalSuccessBodyIfHealthy(authority);
        Throwable failure = null;
        boolean result = false;
        try {
            result = body.getAsBoolean();
        } catch (Throwable thrown) {
            failure = thrown;
        }
        failure = finishCausalSuccessBody(authority, failure);
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        return result;
    }

    /** Fatal-vs-entry cut for a body owned by a live causal step. */
    private void beginCausalSuccessBodyIfHealthy(StepToken authority) {
        if (authority == null || authority.owner != this || !authority.active
                || causalStep() != authority) {
            FailStops.<RuntimeException>rethrow(publishAndSelectFatal(
                    new IllegalStateException(
                            "causal success-only body lost its enclosing pool step")));
        }
        // Volatile read is the admission cut: an existing W refuses entry; a later W cannot revoke it.
        Throwable failure = fatalFailure;
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Terminal W observation for a causal success body; enclosing step remains the sole obligation. */
    private Throwable finishCausalSuccessBody(StepToken authority, Throwable primary) {
        Throwable result = primary;
        if (authority == null || authority.owner != this || !authority.active
                || causalStep() != authority) {
            result = FailStops.mergeFailureCapped(result, new IllegalStateException(
                    "causal success-only body escaped its enclosing pool step"));
        }
        return result == null ? fatalFailure : publishAndSelectFatal(result);
    }

    private void installExternalCausalAuthority(
            ExternalPermit permit, StepToken previousAuthority) {
        StepToken authority = permit.causalAuthority;
        if (authority == null || authority.owner != this || !authority.active) {
            throw new IllegalStateException(
                    "synchronous success body lost its permit causal authority");
        }
        if (previousAuthority != null && previousAuthority != authority
                && previousAuthority.active && previousAuthority.owner != this) {
            throw new IllegalStateException(
                    "synchronous success body crossed active pool generations");
        }
        setCausalStep(authority);
    }

    private static void restoreCausalAuthority(StepToken previousAuthority) {
        setCausalStep(previousAuthority);
    }

    boolean isTerminated() {
        synchronized (lifecycleLock) {
            return terminated;
        }
    }

    /**
     * Worker-exclusion fence for an exclusive physical-Main turn (no timeout). {@code progress}
     * runs outside {@link #lifecycleLock} and services only causal chunk-main work and
     * {@link PassiveConnectionLoops}.
     */
    void pauseExactTurnAndAwait(Runnable progress) {
        pauseExactTurnAndAwait(progress, false, null);
    }

    /**
     * Exclude live bodies without awaiting retained next-unit region work. Returns false (leaving
     * no pause ownership and replaying deferred roots) if routed commands or native controls must run first.
     */
    boolean pauseMainPreparationAndAwait(Runnable progress) {
        return pauseMainPreparationAndAwait(progress, null);
    }

    boolean pauseMainPreparationAndAwait(Runnable progress, BooleanSupplier yieldWhileBusy) {
        return pauseExactTurnAndAwait(progress, true, yieldWhileBusy);
    }

    private boolean pauseExactTurnAndAwait(Runnable progress, boolean retainQueuedRegions,
                                           BooleanSupplier yieldWhileBusy) {
        if (progress == null) throw new NullPointerException("progress");
        if (isOwnWorker(Thread.currentThread())) {
            throw new IllegalStateException("a region worker cannot pause its own pool");
        }
        boolean interrupted = false;
        synchronized (lifecycleLock) {
            if (fatalFailure != null) {
                FailStops.<RuntimeException>rethrow(fatalFailure);
            }
            if (!running || !accepting || stopping || terminated) {
                throw new IllegalStateException(
                        "exact player turn cannot pause an inactive/draining region pool");
            }
            if (exactTurnPaused || exactTurnRequested) {
                throw new IllegalStateException(exactTurnOwner == Thread.currentThread()
                        ? "exact player turn was requested twice by its owner"
                        : "exact player turn already owned by another thread");
            }
            if (retainQueuedRegions && IslandCommands.hasRoutedPending()) return false;
            exactTurnRequested = true;
            exactTurnOwner = Thread.currentThread();
        }

        boolean validatingPausedCut = false;
        Throwable fatalDuringPause = null;
        long nextStillWaitingDiagnostic = System.nanoTime() + 15_000_000_000L;
        for (;;) {
            boolean yieldForRoutedCommand = false;
            synchronized (lifecycleLock) {
                if (fatalFailure != null) {
                    fatalDuringPause = fatalFailure;
                    exactTurnPaused = false;
                    exactTurnRequested = false;
                    exactTurnOwner = null;
                    exactReplayClosing = false;
                    signalLifecycleWaiters();
                }
                if (fatalDuringPause == null && retainQueuedRegions
                        && IslandCommands.hasRoutedPending()) {
                    yieldForRoutedCommand = true;
                }
                // Setting exactTurnPaused under lifecycleLock prevents workers from starting new steps.
                if (fatalDuringPause == null
                        && !yieldForRoutedCommand && !validatingPausedCut
                        && exactTurnQuiescentLocked(retainQueuedRegions)) {
                    exactTurnPaused = true;
                    exactTurnRequested = false;
                    validatingPausedCut = true;
                } else if (fatalDuringPause == null
                        && !yieldForRoutedCommand && !validatingPausedCut) {
                    try {
                        awaitLifecycleChange(1L);
                    } catch (InterruptedException ignored) {
                        interrupted = true;
                    }
                }
            }
            if (fatalDuringPause != null) break;
            if (yieldForRoutedCommand) {
                try {
                    resumeExactTurn(!validatingPausedCut);
                    throwIfFailed();
                    return false;
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            }
            long now = System.nanoTime();
            if (now >= nextStillWaitingDiagnostic) {
                nextStillWaitingDiagnostic = now + 15_000_000_000L;
                try {
                    logExactTurnStillWaiting(retainQueuedRegions);
                } catch (Throwable ignored) {
                    // Diagnostics never decide the generation's fate.
                }
            }
            try {
                throwIfFailed();
                // Yield rather than holding unrelated roots deferred while an accepted worker runs a native op.
                if (!validatingPausedCut && yieldWhileBusy != null && yieldWhileBusy.getAsBoolean()) {
                    resumeExactTurn(true);
                    throwIfFailed();
                    if (interrupted) Thread.currentThread().interrupt();
                    return false;
                }
                progress.run();
                throwIfFailed();
            } catch (Throwable failure) {
                // Select W before reopening the fence and never re-enter progress after a partial run.
                Throwable winner = publishAndSelectFatal(failure);
                synchronized (lifecycleLock) {
                    exactTurnPaused = false;
                    exactTurnRequested = false;
                    exactTurnOwner = null;
                    exactReplayClosing = false;
                    signalLifecycleWaiters();
                }
                for (Thread worker : workers) {
                    if (worker != null) LockSupport.unpark(worker);
                }
                if (interrupted) Thread.currentThread().interrupt();
                FailStops.<RuntimeException>rethrow(winner);
            }
            if (validatingPausedCut) {
                synchronized (lifecycleLock) {
                    // Re-verify after the fenced progress pass in case a raw pool publication arrived.
                    if (exactTurnQuiescentLocked(retainQueuedRegions)
                            && (!retainQueuedRegions || !IslandCommands.hasRoutedPending())) {
                        break;
                    }
                    exactTurnPaused = false;
                    exactTurnRequested = true;
                    validatingPausedCut = false;
                    signalLifecycleWaiters();
                }
            }
            for (Thread worker : workers) if (worker != null) LockSupport.unpark(worker);
        }
        if (interrupted) Thread.currentThread().interrupt();
        if (fatalDuringPause != null) {
            FailStops.<RuntimeException>rethrow(fatalDuringPause);
        }
        return true;
    }

    /** Log stalled obligations every 15s while waiting (no timeout). */
    private void logExactTurnStillWaiting(boolean retainQueuedRegions) {
        long external;
        long regional;
        long admissions;
        int steps;
        synchronized (lifecycleLock) {
            external = externalObligations;
            regional = queuedRegionalObligations;
            admissions = exactRootAdmissions;
            steps = activeSteps.get();
        }
        LOGGER.error("RegionWorkerPool: exact-turn pause still waiting; the turn stays closed "
                        + "(retainQueuedRegions={}, externalObligations={}, "
                        + "queuedRegionalObligations={}, rootAdmissions={}, activeSteps={}, "
                        + "ready={}, global={}, mainOnly={}, mainSafe={}, units={})",
                retainQueuedRegions, external, regional, admissions, steps, ready.size(),
                globalQueueSize(), mainOnlyTasks.size(), mainSafeTasks.size(),
                unitTasks.size() + retainedTails.size());
    }

    /** True when no worker step or retained island is active; independent external permits may remain open. */
    boolean workersIdleForMainService() {
        synchronized (lifecycleLock) {
            return activeSteps.get() == 0 && retainedUnits.isEmpty()
                    && ordinaryQueuesEmpty() && exactRootAdmissions == 0L;
        }
    }

    private boolean exactTurnQuiescentLocked(boolean retainQueuedRegions) {
        return activeSteps.get() == 0 && ordinaryQueuesEmpty()
                && exactRootAdmissions == 0L
                && externalObligations == (retainQueuedRegions ? queuedRegionalObligations : 0L);
    }

    void resumeExactTurn() {
        resumeExactTurn(false);
    }

    private void resumeExactTurn(boolean abortRequested) {
        Throwable failure = null;
        ArrayList<Runnable> head;
        synchronized (lifecycleLock) {
            requireExactTurnOwnerLocked(abortRequested);
            head = takeDeferredRootsLocked();
        }
        failure = replayExactRoots(head, failure);

        boolean interrupted = false;
        ArrayList<Runnable> tail;
        synchronized (lifecycleLock) {
            requireExactTurnOwnerLocked(abortRequested);
            exactReplayClosing = true;
            while (exactRootAdmissions != 0L) {
                try {
                    awaitLifecycleChange();
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            tail = takeDeferredRootsLocked();
        }
        failure = replayExactRoots(tail, failure);

        ArrayList<Runnable> stray = null;
        Throwable invariantFailure = null;
        synchronized (lifecycleLock) {
            requireExactTurnOwnerLocked(abortRequested);
            // Abort still allows live causal publications, which do not enter exactDeferredRoots.
            if (!exactDeferredRoots.isEmpty()
                    || (!abortRequested && exactRootAdmissions != 0L)) {
                invariantFailure = new IllegalStateException(
                        "exact root appeared after replay admission was closed");
                stray = takeDeferredRootsLocked();
            }
        }
        if (invariantFailure != null) {
            failure = publishAndSelectFatal(
                    FailStops.mergeFailureCapped(failure, invariantFailure));
            failure = replayExactRoots(stray, failure);
        }

        synchronized (lifecycleLock) {
            requireExactTurnOwnerLocked(abortRequested);
            exactTurnPaused = false;
            exactTurnRequested = false;
            exactTurnOwner = null;
            exactReplayClosing = false;
            signalLifecycleWaiters();
        }
        for (Thread worker : workers) if (worker != null) LockSupport.unpark(worker);
        if (interrupted) Thread.currentThread().interrupt();
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    private Throwable replayExactRoots(ArrayList<Runnable> roots, Throwable primary) {
        Throwable failure = primary;
        for (Runnable root : roots) {
            if (failure != null) {
                failure = publishAndSelectFatal(
                        cancelQueuedEntry(root, failure));
                continue;
            }
            try {
                root.run();
            } catch (Throwable replayFailure) {
                failure = publishAndSelectFatal(replayFailure);
            }
        }
        return failure;
    }

    private ArrayList<Runnable> takeDeferredRootsLocked() {
        ArrayList<Runnable> roots = new ArrayList<>(exactDeferredRoots.size());
        Runnable root;
        while ((root = exactDeferredRoots.poll()) != null) roots.add(root);
        return roots;
    }

    private void requireExactTurnOwnerLocked(boolean abortRequested) {
        boolean held = abortRequested ? exactTurnRequested && !exactTurnPaused : exactTurnPaused;
        if (!held || exactTurnOwner != Thread.currentThread()) {
            throw new IllegalStateException("exact player turn released by a non-owner");
        }
    }

    boolean ownsPausedExactTurn(Thread thread) {
        synchronized (lifecycleLock) {
            // W closes new admission, not the already-transferred thread identity during finally unwind.
            return exactTurnPaused && exactTurnOwner == thread;
        }
    }

    private void enterRootAdmission() {
        boolean interrupted = false;
        synchronized (lifecycleLock) {
            while (exactReplayClosing && Thread.currentThread() != exactTurnOwner
                    && !(exactTurnRequested && hasLiveCausalStepLocked())) {
                try {
                    awaitLifecycleChange();
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            exactRootAdmissions++;
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** Close one root admission without letting cleanup overwrite an earlier fatal winner. */
    private Throwable closeRootAdmission(Throwable primary,
                                         PublicationGate first,
                                         PublicationGate second,
                                         PublicationGate third) {
        Throwable failure;
        boolean selectedHere = false;
        synchronized (lifecycleLock) {
            failure = fatalFailure;
            if (primary != null) {
                if (failure == null) {
                    select(primary);
                    accepting = false;
                    failure = primary;
                    selectedHere = true;
                } else if (failure != primary) {
                    failure = FailStops.mergeFailureCapped(failure, primary);
                }
            }
            if (exactRootAdmissions <= 0L) {
                IllegalStateException underflow = new IllegalStateException(
                        "exact root admission completed without entry");
                if (failure == null) {
                    select(underflow);
                    accepting = false;
                    failure = underflow;
                    selectedHere = true;
                } else {
                    failure = FailStops.mergeFailureCapped(failure, underflow);
                }
            } else {
                exactRootAdmissions--;
            }
            if (failure == null) {
                try {
                    acceptAdmissionGate(first);
                    acceptAdmissionGate(second);
                    acceptAdmissionGate(third);
                } catch (Throwable commitFailure) {
                    select(commitFailure);
                    accepting = false;
                    failure = commitFailure;
                    selectedHere = true;
                }
            }
            signalLifecycleWaiters();
        }
        if (selectedHere) {
            for (Thread worker : workers) if (worker != null) LockSupport.unpark(worker);
        }
        return failure;
    }

    /** Caller holds lifecycleLock; every queue node is already OFFERING. */
    private static void acceptAdmissionGate(PublicationGate gate) {
        if (gate != null && !gate.accept()) {
            throw new IllegalStateException(
                    "root admission lost an OFFERING publication receipt");
        }
    }

    /**
     * Capture the current pool step for a foreign-executor handoff. Stays causal only while the
     * parent step is active; a delayed callback is classified as an ordinary root.
     */
    Runnable wrapCausalHandoff(Runnable body) {
        if (body == null) throw new NullPointerException("body");
        StepToken token = causalStep();
        synchronized (lifecycleLock) {
            if (token == null || token.owner != this || !token.active) {
                throw new IllegalStateException(
                        "causal region handoff must be captured inside a live pool step");
            }
        }
        return () -> {
            StepToken previous = null;
            boolean previousRead = false;
            Throwable failure = null;
            try {
                previous = causalStep();
                previousRead = true;
                if (previous != null && previous != token) {
                    throw new IllegalStateException(
                            "nested causal handoff changed pool generation");
                }
                // Classifies the parent token, then installs a fresh permit-owned token; never defers.
                runCausalHandoffBodyIfHealthy(token, body);
            } catch (Throwable thrown) {
                failure = publishAndSelectFatal(thrown);
            }
            if (previousRead) {
                try {
                    setCausalStep(previous);
                } catch (Throwable cleanup) {
                    failure = publishAndSelectFatal(
                            FailStops.mergeFailureCapped(failure, cleanup));
                }
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        };
    }

    /** Admit a captured handoff by {@code token}'s live state, not the invoking thread's authority. */
    private void runCausalHandoffBodyIfHealthy(StepToken token, Runnable body) {
        ExternalPermit permit = reserveCausalHandoffPermit(token);
        Throwable failure = null;
        try {
            runAcceptedExternalBody(permit, body);
            return;
        } catch (Throwable thrown) {
            failure = publishAndSelectFatal(thrown);
        } finally {
            // Handles setup failure before runAcceptedExternalBody could terminalize the permit.
            if (permit.state.get() != ExternalPermit.TERMINAL) {
                failure = permit.cancelPublication(failure);
                if (failure != null) failure = publishAndSelectFatal(failure);
            }
        }
        FailStops.<RuntimeException>rethrow(failure);
    }

    /** Refuses expired callbacks at a closed cut without entering exact-root deferral/replay. */
    private ExternalPermit reserveCausalHandoffPermit(StepToken token) {
        ExternalPermit permit = null;
        Throwable failure = null;
        boolean selectedHere = false;
        try {
            synchronized (lifecycleLock) {
                failure = fatalFailure;
                if (failure == null) {
                    try {
                        boolean live = token != null
                                && token.owner == this && token.active;
                        boolean liveParentOpen = live && running && accepting
                                && !terminated && !exactTurnPaused
                                && (!exactReplayClosing || exactTurnRequested);
                        boolean ordinaryRootOpen = running && accepting && !stopping
                                && !terminated && !rootAdmissionClosed
                                && !exactTurnRequested && !exactTurnPaused
                                && !exactReplayClosing;
                        if (!liveParentOpen && !ordinaryRootOpen) {
                            throw new IllegalStateException(
                                    "causal handoff refused by a closed or exclusive "
                                            + "pool generation");
                        }

                        StepToken executionAuthority = new StepToken(this);
                        executionAuthority.active = true;
                        permit = new ExternalPermit(executionAuthority);
                        externalObligations++;
                        if (!permit.acceptPublication()) {
                            throw new IllegalStateException(
                                    "causal handoff lost its fresh publication receipt");
                        }
                    } catch (Throwable admissionFailure) {
                        // Refusal and first-W selection share lifecycleLock so resume/stop cannot interleave.
                        select(admissionFailure);
                        accepting = false;
                        failure = admissionFailure;
                        selectedHere = true;
                        signalLifecycleWaiters();
                    }
                }
            }
        } catch (Throwable boundaryFailure) {
            failure = publishAndSelectFatal(
                    FailStops.mergeFailureCapped(failure, boundaryFailure));
        }
        return admitted(permit, failure, selectedHere);
    }

    /** Tail of a permit reservation outside lifecycleLock: the permit, or its refusal rethrown. */
    private ExternalPermit admitted(ExternalPermit permit, Throwable failure, boolean selectedHere) {
        if (selectedHere) {
            for (Thread worker : workers) if (worker != null) LockSupport.unpark(worker);
        }
        if (failure != null) {
            if (permit != null) {
                failure = permit.cancelPublication(failure);
            }
            FailStops.<RuntimeException>rethrow(
                    publishAndSelectFatal(failure));
        }
        return permit;
    }

    /** Caller holds lifecycleLock; registration shares the monitor so signals cannot be missed. */
    private void awaitLifecycleChange() throws InterruptedException {
        lifecycleWaiters++;
        try {
            lifecycleLock.wait();
        } finally {
            lifecycleWaiters--;
        }
    }

    private void awaitLifecycleChange(long timeoutMillis) throws InterruptedException {
        lifecycleWaiters++;
        try {
            lifecycleLock.wait(timeoutMillis);
        } finally {
            lifecycleWaiters--;
        }
    }

    /** Caller holds lifecycleLock; skip notifyAll when no waiters are registered. */
    private void signalLifecycleWaiters() {
        if (lifecycleWaiters != 0) lifecycleLock.notifyAll();
    }

    RegionWorkerPool(int size) {
        this(size, System::nanoTime, LockSupport::parkNanos);
    }

    RegionWorkerPool(int size, LongSupplier retainedClock, ObjLongConsumer<RegionWorkerPool> idlePark) {
        this.workers = new Thread[Math.max(1, size) + 1];
        this.ready = new ReadyQueue<>(workers.length);
        this.retainedClock = retainedClock;
        this.idlePark = idlePark;
    }

    void start() {
        synchronized (lifecycleLock) {
            if (running) return;
            if (stopping || terminated) {
                throw new IllegalStateException("RegionWorkerPool is one-shot and already stopping/stopped");
            }
            running = true;
            accepting = true;
            if ("cache".equals(FabroliaConfig.regionWorkerCores)) {
                try {
                    placement = WorkerCores.discover(size());
                } catch (java.io.IOException | RuntimeException | LinkageError problem) {
                    // Native-access exceptions can contain the server's installation path.
                    placementStatus = "off: " + (problem instanceof IllegalCallerException ? "native access denied"
                            : problem instanceof java.io.IOException ? problem.getMessage() : problem.getClass().getSimpleName());
                }
                if (placement != null) {
                    startWorkers(placement);
                    // Binding has no dependency on the scheduler. Rejected carriers exit before their first step.
                    String problem = placement.outcome.join();
                    if (problem == null) placementStatus = "cache: " + placement.groups.length + " L3 groups";
                    else {
                        placementStatus = "off: " + problem;
                        placement = null;
                    }
                }
                LOGGER.info("RegionWorkerPool: worker cores {}", placementStatus);
            }
            if (placement == null) startWorkers(null);
        }
        LOGGER.info("RegionWorkerPool: started {} workers", size());
    }

    String workerCores() { return placementStatus; }

    private void startWorkers(WorkerCores layout) {
        int priority = FabroliaConfig.getThreadPriority();
        try {
            for (int i = 0; i < workers.length; i++) {
                WorkerCores.Group group = layout == null ? null : layout.assignment[i];
                Runnable loop = layout == null ? this::workerLoop : () -> {
                    if (layout.bind(group)) workerLoop();
                };
                RegionWorkerThread t = new RegionWorkerThread(loop,
                        "Fabrolia-Region-Worker-" + WORKER_COUNTER.incrementAndGet(), this, i);
                t.setDaemon(true);
                t.setPriority(priority);
                t.setUncaughtExceptionHandler((thr, ex) -> {
                    // Publish fatal before logging so remaining workers stop immediately.
                    publishFatalFailure(ex);
                    try {
                        LOGGER.error("Uncaught in {}", thr.getName(), ex);
                    } catch (Throwable diagnosticFailure) {
                        FailStops.mergeFailureCapped(ex, diagnosticFailure);
                    }
                });
                t.cacheGroup = group;
                workers[i] = t;
                t.start();
            }
        } catch (Throwable failure) {
            if (layout != null) layout.outcome.complete("worker startup failed");
            throw failure;
        }
    }

    void stop() {
        stop(() -> {});
    }

    /** Close root admission for STOPPING; pool workers and {@code owner} may still publish causal children. */
    void beginDraining(Thread owner) {
        if (owner == null) throw new NullPointerException("drain owner");
        synchronized (lifecycleLock) {
            if (!running || terminated) {
                throw new IllegalStateException("cannot close root admission on a stopped pool");
            }
            if (rootAdmissionClosed && drainOwner != owner) {
                throw new IllegalStateException("pool drain owner changed during one generation");
            }
            rootAdmissionClosed = true;
            drainOwner = owner;
        }
    }

    /**
     * Drain to a quiescent fixed point (or cancel queued work after a fatal failure) and join
     * all workers without timeout. {@code progress} lets Main service cold-chunk processors.
     */
    void stop(Runnable progress) {
        if (Thread.currentThread() instanceof RegionWorkerThread) {
            throw new IllegalStateException("RegionWorkerPool.stop cannot join its own worker");
        }
        boolean interrupted = false;
        boolean failedGeneration = false;
        Throwable failure = null;
        synchronized (lifecycleLock) {
            while (stopping && !terminated) {
                if (stoppingOwner == Thread.currentThread()) {
                    throw new IllegalStateException(
                            "RegionWorkerPool.stop re-entered from its cancellation/progress callback");
                }
                try {
                    awaitLifecycleChange();
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            if (terminated) {
                if (interrupted) Thread.currentThread().interrupt();
                if (terminationFailure != null) {
                    FailStops.<RuntimeException>rethrow(terminationFailure);
                }
                return;
            }
            if (!running) {
                terminated = true;
                signalLifecycleWaiters();
                if (interrupted) Thread.currentThread().interrupt();
                return;
            }
            if (fatalFailure != null) {
                failedGeneration = true;
                failure = fatalFailure;
            }
            if (!rootAdmissionClosed) {
                rootAdmissionClosed = true;
                drainOwner = Thread.currentThread();
            } else if (drainOwner != Thread.currentThread()) {
                throw new IllegalStateException("RegionWorkerPool.stop called by a non-drain owner");
            }
            stopping = true;
            stoppingOwner = Thread.currentThread();
        }
        for (Thread t : workers) if (t != null) LockSupport.unpark(t);
        if (failedGeneration) {
            failure = finishFailedGenerationCancellation(progress, failure);
        } else {
            // Root admission is closed; only drainOwner and live workers may publish causal children.
            long nextDrainDiagnostic = System.nanoTime() + 15_000_000_000L;
            boolean idleSnapshotObserved = false;
            long idleSnapshotActivityEpoch = 0L;
            for (;;) {
                Throwable observedFatal = fatalFailure;
                if (observedFatal != null) {
                    failure = FailStops.mergeFailureCapped(observedFatal, failure);
                    failure = finishFailedGenerationCancellation(progress, failure);
                    break;
                }
                try {
                    progress.run();
                } catch (Throwable progressFailure) {
                    failure = publishAndSelectFatal(
                            FailStops.mergeFailureCapped(failure, progressFailure));
                    // Never re-enter progress after a partial failure.
                    failure = finishFailedGenerationCancellation(
                            progress, failure, false);
                    break;
                }
                boolean wake;
                synchronized (lifecycleLock) {
                    boolean queuePending = !ordinaryQueuesEmpty();
                    boolean externalPending = externalObligations != 0L;
                    boolean admissionPending = exactRootAdmissions != 0L;
                    if (!externalPending && !admissionPending && !queuePending
                            && activeSteps.get() == 0) {
                        long observedActivityEpoch = shutdownActivityEpoch;
                        if (idleSnapshotObserved
                                && idleSnapshotActivityEpoch == observedActivityEpoch) {
                            accepting = false;
                            running = false;
                            break;
                        }
                        // Require a second progress pass with an unchanged epoch to prevent counter ABA.
                        idleSnapshotObserved = true;
                        idleSnapshotActivityEpoch = observedActivityEpoch;
                    } else {
                        idleSnapshotObserved = false;
                    }
                    wake = externalPending || admissionPending || queuePending;
                }
                if (wake) for (Thread t : workers) if (t != null) LockSupport.unpark(t);
                long now = System.nanoTime();
                if (now >= nextDrainDiagnostic) {
                    long external;
                    long admissions;
                    long activityEpoch;
                    int steps;
                    int readySize;
                    int globalSize;
                    int mainOnlySize;
                    int mainSafeSize;
                    int unitSize;
                    synchronized (lifecycleLock) {
                        external = externalObligations;
                        admissions = exactRootAdmissions;
                        activityEpoch = shutdownActivityEpoch;
                        steps = activeSteps.get();
                        readySize = ready.size();
                        globalSize = globalQueueSize();
                        mainOnlySize = mainOnlyTasks.size();
                        mainSafeSize = mainSafeTasks.size();
                        unitSize = unitTasks.size() + retainedTails.size();
                    }
                    try {
                        LOGGER.error("RegionWorkerPool: drain still waiting; teardown remains closed "
                                        + "(externalObligations={}, rootAdmissions={}, activityEpoch={}, "
                                        + "activeSteps={}, ready={}, global={}, "
                                        + "mainOnly={}, mainSafe={}, units={})",
                                external, admissions, activityEpoch, steps, readySize, globalSize,
                                mainOnlySize, mainSafeSize, unitSize);
                    } catch (Throwable diagnosticFailure) {
                        failure = FailStops.mergeFailureCapped(failure, diagnosticFailure);
                    }
                    nextDrainDiagnostic = now + 15_000_000_000L;
                }
                LockSupport.parkNanos(this, 100_000L);
            }
        }
        for (Thread t : workers) if (t != null) LockSupport.unpark(t);
        long nextWorkerDiagnostic = System.nanoTime() + 15_000_000_000L;
        for (Thread t : workers) {
            if (t == null) continue;
            while (t.isAlive()) {
                try {
                    t.join(100L);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
                long now = System.nanoTime();
                if (t.isAlive() && now >= nextWorkerDiagnostic) {
                    try {
                        StringBuilder st = new StringBuilder();
                        for (StackTraceElement el : t.getStackTrace()) {
                            st.append("\n  at ").append(el);
                        }
                        LOGGER.error("RegionWorkerPool: still waiting for {} at stop; "
                                        + "teardown remains closed; stack:{}",
                                t.getName(), st);
                    } catch (Throwable diagnosticFailure) {
                        failure = FailStops.mergeFailureCapped(failure, diagnosticFailure);
                    }
                    nextWorkerDiagnostic = now + 15_000_000_000L;
                }
            }
        }
        if (mobSpares != null) {
            for (var executor : mobSpares) {
                if (executor == null) continue;
                try {
                    executor.close();
                } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailureCapped(failure, cleanup);
                }
            }
        }
        try {
            LOGGER.info("RegionWorkerPool: stopped");
        } catch (Throwable diagnosticFailure) {
            failure = FailStops.mergeFailureCapped(failure, diagnosticFailure);
        }
        synchronized (lifecycleLock) {
            stoppingOwner = null;
            stopping = false;
            failure = FailStops.mergeFailureCapped(failure, publicationFailure);
            publicationFailure = null;
            terminationFailure = failure;
            terminated = true;
            signalLifecycleWaiters();
        }
        if (interrupted) Thread.currentThread().interrupt();
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    private Throwable finishFailedGenerationCancellation(
            Runnable progress, Throwable primary) {
        return finishFailedGenerationCancellation(progress, primary, true);
    }

    private Throwable finishFailedGenerationCancellation(
            Runnable progress, Throwable primary, boolean progressAllowed) {
        Throwable failure = primary;
        // Wait for entered steps and in-flight root admissions to finish before sweeping queues.
        while (!failedGenerationBodiesQuiescent()) {
            if (progressAllowed) {
                try {
                    progress.run();
                } catch (Throwable progressFailure) {
                    failure = publishAndSelectFatal(
                            FailStops.mergeFailureCapped(failure, progressFailure));
                    progressAllowed = false;
                }
            }
            for (Thread t : workers) if (t != null) LockSupport.unpark(t);
            LockSupport.parkNanos(this, 100_000L);
        }

        // Cancel QUEUED entries without invoking bodies; RUNNING external owners finish their own finally.
        failure = cancelFailedGenerationQueues(failure);
        long nextCancellationDiagnostic = System.nanoTime() + 15_000_000_000L;
        while (true) {
            boolean obligationsClosed;
            synchronized (lifecycleLock) {
                obligationsClosed = activeSteps.get() == 0
                        && exactRootAdmissions == 0L
                        && externalObligations == 0L;
            }
            if (obligationsClosed
                    && failedGenerationOwnQueuesEmpty()
                    && RegionScheduler.failedGenerationQueuesEmpty(this)) {
                break;
            }
            // Re-sweep in case an in-flight admission published during the first detach.
            failure = cancelFailedGenerationQueues(failure);
            long now = System.nanoTime();
            if (now >= nextCancellationDiagnostic) {
                long external;
                long admissions;
                int steps;
                synchronized (lifecycleLock) {
                    external = externalObligations;
                    admissions = exactRootAdmissions;
                    steps = activeSteps.get();
                }
                try {
                    LOGGER.error("RegionWorkerPool: fail-stop cancellation still waiting "
                                    + "(externalObligations={}, rootAdmissions={}, activeSteps={})",
                            external, admissions, steps);
                } catch (Throwable diagnosticFailure) {
                    failure = FailStops.mergeFailureCapped(failure, diagnosticFailure);
                }
                nextCancellationDiagnostic = now + 15_000_000_000L;
            }
            LockSupport.parkNanos(this, 100_000L);
        }
        synchronized (lifecycleLock) {
            accepting = false;
            running = false;
        }
        return failure;
    }

    private boolean failedGenerationBodiesQuiescent() {
        synchronized (lifecycleLock) {
            return activeSteps.get() == 0 && exactRootAdmissions == 0L;
        }
    }

    private Throwable cancelQueueEntries(ConcurrentLinkedQueue<Runnable> queue, Throwable failure) {
        try {
            Runnable queued;
            while ((queued = queue.poll()) != null) {
                failure = cancelQueuedEntry(queued, failure);
            }
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailureCapped(failure, cleanup);
        }
        return failure;
    }

    /** Physical-stop thread only, after fatal admission has closed. */
    private Throwable cancelFailedGenerationQueues(Throwable primary) {
        Throwable failure = cancelQueueEntries(globalTasks, primary);
        if (placement != null) {
            for (var group : placement.groups) failure = cancelQueueEntries(group.tasks, failure);
        }
        failure = cancelQueueEntries(mainOnlyTasks, failure);
        mainTicketTasks.clear();
        failure = cancelQueueEntries(mainSafeTasks, failure);
        failure = cancelQueueEntries(unitTasks, failure);
        failure = cancelQueueEntries(retainedTails, failure);
        try {
            ArrayList<Runnable> deferred;
            synchronized (lifecycleLock) {
                deferred = takeDeferredRootsLocked();
            }
            for (int i = 0, size = deferred.size(); i < size; i++) {
                failure = cancelQueuedEntry(deferred.get(i), failure);
            }
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailureCapped(failure, cleanup);
        }
        // Tagged ready hints own entity-publication receipts and must be retired individually.
        try {
            ReadyEntry readyEntry;
            while ((readyEntry = ready.poll(-1)) != null) {
                try {
                    readyEntry.cancelPublication();
                } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailureCapped(failure, cleanup);
                }
            }
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailureCapped(failure, cleanup);
        }
        failure = abortRetainedUnits(failure);
        try {
            return RegionScheduler.cancelFailedGenerationQueues(this, failure);
        } catch (Throwable cleanup) {
            return FailStops.mergeFailureCapped(failure, cleanup);
        }
    }

    private boolean failedGenerationOwnQueuesEmpty() {
        synchronized (lifecycleLock) {
            return globalTasks.isEmpty() && localQueuesEmpty() && mainOnlyTasks.isEmpty()
                    && mainSafeTasks.isEmpty()
                    && unitTasks.isEmpty() && retainedTails.isEmpty() && ready.isEmpty()
                    && exactDeferredRoots.isEmpty();
        }
    }

    private Throwable abortRetainedUnits(Throwable failure) {
        // Entered steps already settled; never hold lifecycleLock across abort callbacks.
        while (true) {
            RetainedUnit unit;
            synchronized (lifecycleLock) {
                if (retainedUnits.isEmpty()) return failure;
                unit = retainedUnits.getLast();
            }
            try {
                unit.abort.accept(failure);
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailureCapped(failure, cleanup);
            } finally {
                unit.close();
            }
        }
    }

    String workerActivity() {
        long unitResumes = 0L;
        long remoteCalculations = 0L;
        long sensorSorts = 0, remoteSensorRuns = 0, remoteTrackerRuns = 0;
        for (Thread thread : workers) {
            if (thread instanceof RegionWorkerThread worker) {
                unitResumes += worker.unitResumes;
                remoteCalculations += worker.remoteCalculations;
                sensorSorts += worker.sensorSorts;
                remoteSensorRuns += worker.remoteSensorRuns;
                remoteTrackerRuns += worker.remoteTrackerRuns;
            }
        }
        return "readySteals=" + ready.steals() + ", unitResumes=" + unitResumes
                + ", remoteCalculations=" + remoteCalculations
                + ", sensorSorts=" + sensorSorts + ", remoteSensorRuns=" + remoteSensorRuns
                + ", remoteTrackerRuns=" + remoteTrackerRuns;
    }

    /** Unpark all workers. Called when work lands in a region queue. */
    void wakeAll() {
        for (Thread t : workers) if (t != null) LockSupport.unpark(t);
    }

    /**
     * Targeted wake: unpark up to {@code k} parked workers (Dekker pair with worker
     * {@code parked=true} before final lane re-check; 10ms park fallback backstops holes).
     */
    void wake(int k) {
        wake(k, null);
    }

    private void wake(int k, WorkerCores.Group group) {
        if (k <= 0) return;
        for (Thread t : workers) {
            if (t instanceof RegionWorkerThread w && (group == null || w.cacheGroup == group) && w.parked) {
                w.parked = false;
                LockSupport.unpark(w);
                if (--k == 0) return;
            }
        }
    }

    /** Without the spare; so many island units may be live at once. */
    public int size() { return workers.length - 1; }

    /** Main waits for pool work. */
    void callSpareIfAllWorkersHoldUnits() {
        if (liveCoordinators < size() || spareCalled
                || globalTasks.peek() == null && !ready.mayHaveWork()) return;
        spareCalled = true;
        LockSupport.unpark(workers[size()]);
    }

    private void restSpare() {
        while (!spareCalled && running && fatalFailure == null) LockSupport.park(this);
        spareCalled = false;
    }

    /** Holds a queue node in OFFERING until admission commits or cancels. */
    private static final class PublicationGate {
        private static final int OFFERING = 0;
        private static final int ACCEPTED = 1;
        private static final int CANCELLED = 2;

        private final AtomicInteger state;

        private PublicationGate() {
            this(false);
        }

        private PublicationGate(boolean accepted) {
            state = new AtomicInteger(accepted ? ACCEPTED : OFFERING);
        }

        private boolean accept() {
            return state.compareAndSet(OFFERING, ACCEPTED);
        }

        private void cancel() {
            state.compareAndSet(OFFERING, CANCELLED);
        }

        private boolean awaitAccepted() {
            int spins = 0;
            int observed;
            while ((observed = state.get()) == OFFERING) {
                if (spins++ < 64) Thread.onSpinWait();
                else LockSupport.parkNanos(this, 1_000L);
            }
            return observed == ACCEPTED;
        }
    }

    private static final class EntityReadyReceipt {
        private final EpochDomain.EntityDispatchPublication owner;
        private final long epoch;
        /** Guarded by the owning ReadyEntry monitor. */
        private boolean open = true;

        private EntityReadyReceipt(EpochDomain.EntityDispatchPublication owner,
                                   long epoch) {
            if (owner == null) throw new NullPointerException("owner");
            this.owner = owner;
            this.epoch = epoch;
            // Must precede the ReadyEntry's CLQ-linking CAS.
            owner.openReadyReceipt();
        }

        private void close() {
            if (!open) return;
            open = false;
            owner.closeReadyReceipt();
        }
    }

    private static final class ReadyEntry {
        private final Region region;
        final PublicationGate publication;
        private EntityReadyReceipt entityReceipt;
        /** Open from tryClaim through body/successor tail and entityReceipt close. */
        private boolean claimTransactionOpen;

        private ReadyEntry(Region region, boolean accepted,
                           EpochDomain.EntityDispatchPublication entityPublication,
                           long entityEpoch) {
            if (region == null) throw new NullPointerException("region");
            this.region = region;
            this.publication = new PublicationGate(accepted);
            if (entityPublication != null) {
                this.entityReceipt = new EntityReadyReceipt(
                        entityPublication, entityEpoch);
            }
        }

        private boolean acceptPublication() {
            return publication.accept();
        }

        private void cancelPublication() {
            publication.cancel();
            closeEntityReceipt();
        }

        private boolean awaitPublication() {
            return publication.awaitAccepted();
        }

        /** Transfer liveness witness to the current dispatch before claiming (open-new precedes close-old). */
        private synchronized void ensureEntityReceipt(
                EpochDomain.EntityDispatchPublication current, long currentEpoch) {
            EntityReadyReceipt previous = entityReceipt;
            if (previous != null && previous.owner == current
                    && previous.epoch == currentEpoch) {
                return;
            }
            EntityReadyReceipt replacement =
                    new EntityReadyReceipt(current, currentEpoch);
            entityReceipt = replacement;
            if (previous != null) previous.close();
        }

        private synchronized void closeEntityReceipt() {
            EntityReadyReceipt receipt = entityReceipt;
            if (receipt != null) {
                entityReceipt = null;
                receipt.close();
            }
        }

        private synchronized void closeClaimTransaction() {
            if (!claimTransactionOpen) return;
            region.finishClaimTransaction();
            claimTransactionOpen = false;
        }
    }

    /** One ready-signal inventory: external FIFO and bounded, immediately stealable worker FIFOs. */
    private final ReadyQueue<ReadyEntry> ready;

    private ReadyEntry offerReady(Region region) {
        return offerReady(region, -1);
    }

    private ReadyEntry offerReady(Region region, int producer) {
        ReadyEntry entry = new ReadyEntry(region, false, null, -1L);
        try {
            ready.offer(entry, producer);
        } catch (Throwable publicationFailure) {
            Throwable failure = publishAndSelectFatal(
                    publicationFailure);
            entry.cancelPublication();
            FailStops.<RuntimeException>rethrow(failure);
        }
        return entry;
    }

    private void publishReady(Region region) {
        throwIfFailed();
        ReadyEntry entry = null;
        try {
            entry = offerReady(region);
            ReadyEntry commitEntry = entry;
            commitSuccessIfHealthy(() -> {
                if (!commitEntry.acceptPublication()) {
                    throw new IllegalStateException(
                            "ready publication cancelled before commit");
                }
            });
        } catch (Throwable publicationFailure) {
            Throwable failure = publishAndSelectFatal(publicationFailure);
            if (entry != null) entry.cancelPublication();
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    private ReadyEntry pollReady() {
        ReadyEntry entry;
        int consumer = readyIndex();
        while ((entry = ready.poll(consumer)) != null) {
            if (acceptReady(entry)) return entry;
        }
        return null;
    }

    private int readyIndex() {
        return Thread.currentThread() instanceof RegionWorkerThread worker
                ? worker.readyIndex(this) : -1;
    }

    private boolean acceptReady(ReadyEntry entry) {
        if (entry.awaitPublication()) return true;
        entry.closeEntityReceipt();
        throwIfFailed();
        return false;
    }

    boolean enqueueReady(Region r) {
        return enqueueReady(r, null, -1L);
    }

    boolean rearmReady(Region r, EpochDomain source, long sourceEpoch) {
        return enqueueReady(r, source, sourceEpoch);
    }

    private boolean enqueueReady(
            Region r,
            EpochDomain rearmSource,
            long rearmEpoch) {
        enterRootAdmission();
        ReadyEntry publication = null;
        DeferredRoot deferred = null;
        boolean accepted = false;
        Throwable failure = null;
        try {
            synchronized (r.admissionLock) {
                if (RegionScheduler.ownsRuntime(this, r)) {
                    synchronized (lifecycleLock) {
                        deferred = deferExactRootEntryLocked(() -> {
                            boolean replayed = enqueueReady(r);
                            if (!replayed) {
                                throw new IllegalStateException(
                                        "deferred region-ready publication lost its runtime");
                            }
                        }, null);
                        if (deferred != null) {
                            accepted = true;
                        } else if (acceptSubmissionLocked()) {
                            if (r.deferReadyForDomainRebase()) {
                                // A ready node is only a duplicate-tolerant
                                // liveness nudge. The rebase owner publishes one
                                // fresh new-domain node after moving all post-cut
                                // tasks and reopening claim admission.
                                accepted = true;
                            } else {
                                int producer = rearmSource != null && r.domain == rearmSource
                                        && rearmSource.epoch == rearmEpoch ? readyIndex() : -1;
                                publication = offerReady(r, producer);
                            }
                            accepted = true;
                        }
                    }
                }
            }
        } catch (Throwable thrown) {
            failure = publishAndSelectFatal(thrown);
        }
        if (failure != null) {
            if (publication != null) publication.cancelPublication();
            if (deferred != null) failure = deferred.cancelPublication(failure);
        }
        failure = closeRootAdmission(failure,
                publication == null ? null : publication.publication,
                deferred == null ? null : deferred.publication,
                null);
        if (failure != null) {
            if (publication != null) publication.cancelPublication();
            if (deferred != null) failure = deferred.cancelPublication(failure);
            FailStops.<RuntimeException>rethrow(
                    publishAndSelectFatal(failure));
        }
        return accepted;
    }

    /** Atomically publish a region-queue task together with its ready-lane wakeup. */
    boolean enqueueRegionTask(Region region, Runnable task) {
        enterRootAdmission();
        ExternalTask tracked = null;
        ReadyEntry readyPublication = null;
        DeferredRoot deferred = null;
        boolean accepted = false;
        Throwable failure = null;
        try {
            synchronized (region.admissionLock) {
                if (RegionScheduler.ownsRuntime(this, region)) {
                    synchronized (lifecycleLock) {
                        deferred = deferExactRootEntryLocked(() -> {
                            if (!enqueueRegionTask(region, task)) {
                                throw new IllegalStateException(
                                        "deferred region task lost its runtime");
                            }
                        }, task);
                        if (deferred != null) {
                            accepted = true;
                        } else {
                            tracked = reserveExternalTaskLocked(task);
                        }
                    }
                    if (tracked != null) {
                        if (!region.deferTaskForDomainRebase(tracked)) {
                            RegionizedServer runtime = RegionScheduler.forLevel(
                                    region.level);
                            if (runtime == null || !runtime.ownsRegion(region)) {
                                throw new IllegalStateException(
                                        "region runtime changed during admitted task publication");
                            }
                            boolean mainSafePublished = false;
                            if (RegionScheduler.shouldRunMainSafe(runtime, region)) {
                                synchronized (lifecycleLock) {
                                    if (!rootAdmissionClosed) {
                                        EpochDomain bodyDomain = region.domain;
                                        long bodyEpoch = bodyDomain == null
                                                ? Long.MIN_VALUE : bodyDomain.epoch;
                                        if (!tracked.attachMainSafeBodyReceipt(
                                                region, bodyDomain, bodyEpoch)) {
                                            throw new IllegalStateException(
                                                    "main-safe body crossed a domain-rebase cut");
                                        }
                                        mainSafeTasks.add(tracked);
                                        mainSafePublished = true;
                                    }
                                }
                            }
                            if (!mainSafePublished) {
                                region.queue().submit(tracked);
                                readyPublication = offerReady(region);
                            }
                        }
                        accepted = true;
                    }
                }
            }
        } catch (Throwable thrown) {
            failure = publishAndSelectFatal(thrown);
        }
        if (failure != null) {
            if (readyPublication != null) readyPublication.cancelPublication();
            if (tracked != null) failure = tracked.cancelPublication(failure);
            if (deferred != null) failure = deferred.cancelPublication(failure);
        }
        failure = closeRootAdmission(failure,
                readyPublication == null ? null : readyPublication.publication,
                tracked == null ? null : tracked.permit.publication,
                deferred == null ? null : deferred.publication);
        if (failure != null) {
            if (readyPublication != null) readyPublication.cancelPublication();
            if (tracked != null) failure = tracked.cancelPublication(failure);
            if (deferred != null) failure = deferred.cancelPublication(failure);
            try {
                recordExternalPublicationFailure(failure);
            } catch (Throwable bookkeepingFailure) {
                failure = publishAndSelectFatal(
                        FailStops.mergeFailureCapped(failure, bookkeepingFailure));
            }
            FailStops.<RuntimeException>rethrow(
                    publishAndSelectFatal(failure));
        }
        return accepted;
    }

    /**
     * Atomically reserve a synchronous body. Only an optional queue probe may
     * return empty on healthy refusal: it has not detached or promised any work.
     * Every mandatory body still selects terminal W at the refusal cut, and an
     * already selected W is rethrown for both kinds of caller.
     */
    private ExternalPermit reserveSuccessBodyPermit(boolean probe) {
        ExternalPermit permit = null;
        Throwable failure = null;
        boolean selectedHere = false;
        try {
            synchronized (lifecycleLock) {
                failure = fatalFailure;
                if (failure == null) {
                    try {
                        boolean replayOwner = !exactReplayClosing
                                || Thread.currentThread() == exactTurnOwner;
                        if (!replayOwner || !acceptSubmissionLocked()) {
                            if (probe) return null;
                            throw new IllegalStateException(
                                    "success-only body refused by a closed or exclusive "
                                            + "pool generation");
                        }
                        StepToken executionAuthority = new StepToken(this);
                        executionAuthority.active = true;
                        permit = new ExternalPermit(executionAuthority);
                        externalObligations++;
                        if (!permit.acceptPublication()) {
                            throw new IllegalStateException(
                                    "success-only body lost its fresh publication receipt");
                        }
                    } catch (Throwable admissionFailure) {
                        select(admissionFailure);
                        accepting = false;
                        failure = admissionFailure;
                        selectedHere = true;
                        signalLifecycleWaiters();
                    }
                }
            }
        } catch (Throwable boundaryFailure) {
            failure = publishAndSelectFatal(
                    FailStops.mergeFailureCapped(failure, boundaryFailure));
        }
        return admitted(permit, failure, selectedHere);
    }

    ExternalPermit reserveExternalPermit() {
        enterRootAdmission();
        ExternalPermit permit = null;
        Throwable failure = null;
        try {
            synchronized (lifecycleLock) {
                permit = reserveExternalPermitLocked();
            }
        } catch (Throwable thrown) {
            failure = publishAndSelectFatal(thrown);
        }
        if (failure != null && permit != null) {
            failure = permit.cancelPublication(failure);
        }
        failure = closeRootAdmission(failure,
                permit == null ? null : permit.publication, null, null);
        if (failure != null) {
            if (permit != null) failure = permit.cancelPublication(failure);
            FailStops.<RuntimeException>rethrow(
                    publishAndSelectFatal(failure));
        }
        return permit;
    }

    /** Publish a generation-owned external obligation (MAIN_SYNC) through the exact-turn root cut. */
    boolean publishExternalRoot(Consumer<ExternalPermit> publication) {
        if (publication == null) throw new NullPointerException("publication");
        enterRootAdmission();
        ExternalPermit permit = null;
        DeferredRoot deferred = null;
        boolean accepted = false;
        Throwable failure = null;
        try {
            synchronized (lifecycleLock) {
                deferred = deferExactRootEntryLocked(() -> {
                    if (!publishExternalRoot(publication)) {
                        throw new IllegalStateException(
                                "deferred external root was rejected by its pool generation");
                    }
                }, null);
                if (deferred != null) {
                    accepted = true;
                } else {
                    permit = reserveExternalPermitLocked();
                }
            }
            if (permit != null) {
                publication.accept(permit);
                accepted = true;
            }
        } catch (Throwable thrown) {
            // Select W before cancelling the still-OFFERING permit so a detached consumer cannot start.
            failure = publishAndSelectFatal(thrown);
        }
        if (failure != null) {
            if (permit != null) failure = permit.cancelPublication(failure);
            if (deferred != null) failure = deferred.cancelPublication(failure);
        }
        failure = closeRootAdmission(failure,
                permit == null ? null : permit.publication,
                deferred == null ? null : deferred.publication,
                null);
        if (failure != null) {
            if (permit != null) failure = permit.cancelPublication(failure);
            if (deferred != null) failure = deferred.cancelPublication(failure);
            try {
                recordExternalPublicationFailure(failure);
            } catch (Throwable bookkeepingFailure) {
                failure = publishAndSelectFatal(
                        FailStops.mergeFailureCapped(failure, bookkeepingFailure));
            }
            FailStops.<RuntimeException>rethrow(
                    publishAndSelectFatal(failure));
        }
        return accepted;
    }

    /** Publish a tracked foreign-executor body without a deferred-root replay edge. */
    void executeTrackedExternal(Executor executor, Runnable body) {
        executeTrackedExternal(executor, body, null);
    }

    /**
     * Publish one success-only body to a foreign executor under an external obligation
     * (running {@code beforeExecutorVisibility} under the same root admission). Refusal is fail-stop.
     */
    void executeTrackedExternal(Executor executor, Runnable body,
                                Runnable beforeExecutorVisibility) {
        if (executor == null) throw new NullPointerException("executor");
        if (body == null) throw new NullPointerException("body");
        // Defer direct/CallerRuns execution until publication commits so this thread doesn't wait on itself.
        class ExecutorPublication implements Runnable, RegionTaskFanIn.CancellableQueueEntry {
            final Thread publisher = Thread.currentThread();
            final ExternalTask target;
            boolean inlineRequested;
            boolean publishing = true;

            ExecutorPublication(ExternalTask target) {
                this.target = target;
            }

            @Override
            public void run() {
                if (Thread.currentThread() == publisher && publishing) {
                    if (inlineRequested) {
                        throw new IllegalStateException("external pool task executed more than once");
                    }
                    inlineRequested = true;
                } else {
                    target.run();
                }
            }

            @Override
            public void cancelQueuedBeforeStart() {
                target.cancelQueuedBeforeStart();
            }

            @Override
            public void cancelQueuedBeforeStartWithFailure(Throwable primary) {
                target.cancelQueuedBeforeStartWithFailure(primary);
            }
        }
        ExecutorPublication publication = null;
        enterRootAdmission();
        ExternalTask task = null;
        Throwable failure = null;
        try {
            synchronized (lifecycleLock) {
                if (acceptSubmissionLocked()) {
                    ExternalPermit permit = new ExternalPermit();
                    task = new ExternalTask(body, permit, true);
                    externalObligations++;
                } else {
                    failure = fatalFailure;
                    if (failure == null) {
                        failure = new IllegalStateException(
                                "tracked foreign executor body was refused by its pool generation");
                    }
                }
            }
            if (failure == null) {
                if (beforeExecutorVisibility != null) beforeExecutorVisibility.run();
                publication = new ExecutorPublication(task);
                executor.execute(publication);
            }
        } catch (Throwable publicationFailure) {
            failure = publishAndSelectFatal(FailStops.mergeFailureCapped(failure, publicationFailure));
        }
        if (publication != null) publication.publishing = false;
        if (failure != null) {
            failure = publishAndSelectFatal(failure);
            if (task != null) failure = task.cancelPublication(failure);
        }
        failure = closeRootAdmission(failure,
                task == null ? null : task.permit.publication, null, null);
        if (failure != null) {
            if (task != null) failure = task.cancelPublication(failure);
            try {
                recordExternalPublicationFailure(failure);
            } catch (Throwable bookkeepingFailure) {
                failure = publishAndSelectFatal(
                        FailStops.mergeFailureCapped(failure, bookkeepingFailure));
            }
            FailStops.<RuntimeException>rethrow(
                    publishAndSelectFatal(failure));
        }
        if (publication != null && publication.inlineRequested) publication.target.run();
    }

    private ExternalPermit reserveExternalPermitLocked() {
        if (!acceptSubmissionLocked()) return null;
        ExternalPermit permit = new ExternalPermit();
        externalObligations++;
        return permit;
    }

    private ExternalTask reserveExternalTaskLocked(Runnable body) {
        if (!acceptSubmissionLocked()) return null;
        ExternalPermit permit = new ExternalPermit(null, true);
        ExternalTask task = new ExternalTask(body, permit);
        externalObligations++;
        queuedRegionalObligations++;
        return task;
    }

    private void recordExternalPublicationFailure(Throwable failure) {
        synchronized (lifecycleLock) {
            publicationFailure = FailStops.mergeFailureCapped(publicationFailure, failure);
        }
        publishFatalFailure(failure);
    }

    final class ExternalPermit {
        private static final int QUEUED = 0;
        private static final int RUNNING = 1;
        private static final int TERMINAL = 2;
        private final AtomicInteger state = new AtomicInteger(QUEUED);
        private final PublicationGate publication = new PublicationGate();
        /** Non-null for every synchronous body whose permit pins this generation. */
        private final StepToken causalAuthority;
        private final boolean regionalQueue;

        ExternalPermit() {
            this(null);
        }

        private ExternalPermit(StepToken causalAuthority) {
            this(causalAuthority, false);
        }

        private ExternalPermit(StepToken causalAuthority, boolean regionalQueue) {
            this.causalAuthority = causalAuthority;
            this.regionalQueue = regionalQueue;
        }

        boolean acceptPublication() {
            if (publication.accept()) return true;
            // Publisher may have already cancelled/terminalized its own permit in the callback.
            return state.get() == TERMINAL;
        }

        private boolean awaitPublication() {
            return publication.awaitAccepted();
        }

        Throwable cancelPublication(Throwable primary) {
            publication.cancel();
            if (state.get() == TERMINAL) return primary;
            Throwable failure = primary;
            try {
                if (!cancelBeforeRun()) {
                    failure = FailStops.mergeFailureCapped(failure, new IllegalStateException(
                            "external permit escaped before publication commit"));
                }
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailureCapped(failure, cleanup);
            }
            return failure;
        }

        boolean begin() {
            if (!awaitPublication()) return false;
            synchronized (lifecycleLock) {
                return beginLocked();
            }
        }

        /** QUEUED data becomes a live body at the same cut as Main's pause decision. */
        private boolean beginLocked() {
            if (!state.compareAndSet(QUEUED, RUNNING)) return false;
            if (regionalQueue) queuedRegionalObligations--;
            return true;
        }

        /** Linearize MAIN_SYNC start with fatal publication; cancel and rethrow if fatal won first. */
        boolean beginMainSync() {
            if (!awaitPublication()) {
                throwIfFailed();
                return false;
            }
            synchronized (lifecycleLock) {
                Throwable fatal = fatalFailure;
                if (fatal != null) {
                    Throwable failure = fatal;
                    try {
                        if (!cancelBeforeRun()) {
                            failure = FailStops.mergeFailureCapped(failure, new IllegalStateException(
                                    "detached MAIN_SYNC permit was not QUEUED at fatal cut"));
                        }
                    } catch (Throwable cleanup) {
                        failure = FailStops.mergeFailureCapped(failure, cleanup);
                    }
                    FailStops.<RuntimeException>rethrow(failure);
                    return false;
                }
                return beginLocked();
            }
        }

        boolean cancelBeforeRun() {
            if (!state.compareAndSet(QUEUED, TERMINAL)) return false;
            closeOwnerObligation();
            return true;
        }

        Throwable finish(Throwable primary) {
            return finish(primary, false);
        }

        private Throwable finish(Throwable primary, boolean recordShutdownActivity) {
            Throwable result;
            boolean selectedHere = false;
            synchronized (lifecycleLock) {
                // Share the lifecycle cut with fatal selection so a returning body cannot mask W.
                result = fatalFailure;
                if (result == null) result = primary;
                else if (primary != null && primary != result) {
                    result = FailStops.mergeFailureCapped(result, primary);
                }
                boolean terminalized = state.compareAndSet(RUNNING, TERMINAL);
                if (!terminalized) {
                    result = FailStops.mergeFailureCapped(result, new IllegalStateException(
                            "external pool permit closed outside RUNNING"));
                }
                if (terminalized) {
                    if (externalObligations <= 0L) {
                        result = FailStops.mergeFailureCapped(result, new IllegalStateException(
                                "external pool obligation completed twice or without admission"));
                    } else {
                        externalObligations--;
                    }
                    if (recordShutdownActivity) shutdownActivityEpoch++;
                    if (causalAuthority != null) {
                        if (!causalAuthority.active) {
                            result = FailStops.mergeFailureCapped(result, new IllegalStateException(
                                    "causal execution authority completed twice"));
                        } else {
                            causalAuthority.active = false;
                        }
                    }
                }
                if (result != null && fatalFailure == null) {
                    select(result);
                    accepting = false;
                    selectedHere = true;
                }
                signalLifecycleWaiters();
            }
            if (selectedHere) {
                for (Thread worker : workers) if (worker != null) LockSupport.unpark(worker);
            }
            return result;
        }

        private void closeOwnerObligation() {
            Throwable failure = null;
            synchronized (lifecycleLock) {
                if (externalObligations <= 0L) {
                    failure = new IllegalStateException(
                            "external pool obligation completed twice or without admission");
                } else {
                    externalObligations--;
                }
                if (regionalQueue) queuedRegionalObligations--;
                if (causalAuthority != null) {
                    if (!causalAuthority.active) {
                        failure = FailStops.mergeFailureCapped(failure, new IllegalStateException(
                                "causal execution authority completed twice"));
                    } else {
                        causalAuthority.active = false;
                    }
                }
                signalLifecycleWaiters();
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }
        }
    }

    private final class ExternalTask implements Runnable, RegionTaskFanIn.CancellableQueueEntry {
        private final Runnable body;
        private final ExternalPermit permit;
        private final boolean causalExecution;
        /** Exact region whose topology cut this claim-free body pins until terminal. */
        private Region mainSafeBodyReceiptOwner;

        private ExternalTask(Runnable body, ExternalPermit permit) {
            this(body, permit, false);
        }

        private ExternalTask(Runnable body, ExternalPermit permit,
                             boolean causalExecution) {
            this.body = body;
            this.permit = permit;
            this.causalExecution = causalExecution;
        }

        /** Caller owns the target region's admissionLock and has not published this lane. */
        private synchronized boolean attachMainSafeBodyReceipt(
                Region region, EpochDomain expectedDomain, long expectedEpoch) {
            if (mainSafeBodyReceiptOwner != null) {
                throw new IllegalStateException(
                        "main-safe body received two region transaction receipts");
            }
            if (permit.state.get() != ExternalPermit.QUEUED) {
                throw new IllegalStateException(
                        "main-safe body receipt attached after body start/terminal");
            }
            if (!region.tryOpenMainSafeBodyTransaction(
                    expectedDomain, expectedEpoch)) {
                return false;
            }
            mainSafeBodyReceiptOwner = region;
            return true;
        }

        /** Close only after the ExternalPermit terminal, merging any cleanup failure into primary. */
        private synchronized Throwable closeMainSafeBodyReceipt(Throwable primary) {
            Region owner = mainSafeBodyReceiptOwner;
            if (owner == null) return primary;
            mainSafeBodyReceiptOwner = null;
            try {
                owner.finishClaimTransaction();
            } catch (Throwable cleanup) {
                return FailStops.mergeFailureCapped(primary, cleanup);
            }
            return primary;
        }

        private Throwable cancelPublication(Throwable primary) {
            permit.publication.cancel();
            return cancelBeforeStartInternal(primary);
        }

        @Override
        public void cancelQueuedBeforeStart() {
            Throwable failure = null;
            if (body instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
                try {
                    cancellable.cancelQueuedBeforeStart();
                } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailureCapped(failure, cleanup);
                }
            }
            try {
                if (!permit.cancelBeforeRun()) {
                    failure = FailStops.mergeFailureCapped(failure, new IllegalStateException(
                            "published external task could not be cancelled before run"));
                }
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailureCapped(failure, cleanup);
            }
            if (permit.state.get() == ExternalPermit.TERMINAL) {
                failure = closeMainSafeBodyReceipt(failure);
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }

        @Override
        public void cancelQueuedBeforeStartWithFailure(Throwable primary) {
            Throwable failure = cancelBeforeStartInternal(primary);
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }

        private Throwable cancelBeforeStartInternal(Throwable primary) {
            if (permit.state.get() == ExternalPermit.TERMINAL) {
                return closeMainSafeBodyReceipt(primary);
            }
            Throwable failure = primary;
            // Dense fan-in helpers carry a second, nested obligation. Close it first;
            // invoking body.run() merely to reach that cancellation gate would count as
            // starting successor work after the primary failure.
            if (body instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
                try {
                    cancellable.cancelQueuedBeforeStartWithFailure(primary);
                } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailureCapped(failure, cleanup);
                }
            }
            try {
                if (!permit.cancelBeforeRun()) {
                    failure = FailStops.mergeFailureCapped(failure, new IllegalStateException(
                            "published external task could not be cancelled before run"));
                }
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailureCapped(failure, cleanup);
            }
            if (permit.state.get() == ExternalPermit.TERMINAL) {
                failure = closeMainSafeBodyReceipt(failure);
            }
            return failure;
        }

        @Override
        public void run() {
            if (!permit.awaitPublication()) {
                throwIfFailed();
                return;
            }
            Throwable fatal;
            boolean started = false;
            synchronized (lifecycleLock) {
                fatal = fatalFailure;
                if (fatal == null) started = permit.beginLocked();
            }
            if (fatal != null) {
                Throwable failure = cancelBeforeStartInternal(fatal);
                FailStops.<RuntimeException>rethrow(
                        publishAndSelectFatal(failure));
                return;
            }
            if (!started) {
                throw new IllegalStateException("external pool task executed more than once");
            }
            Throwable failure = null;
            StepToken previous = null;
            StepToken executionAuthority = null;
            boolean authorityPublished = false;
            try {
                if (causalExecution) {
                    previous = causalStep();
                    if (previous != null && previous.owner != RegionWorkerPool.this) {
                        throw new IllegalStateException(
                                "tracked foreign executor crossed pool generations");
                    }
                    executionAuthority = new StepToken(RegionWorkerPool.this);
                    synchronized (lifecycleLock) {
                        executionAuthority.active = true;
                        authorityPublished = true;
                    }
                    setCausalStep(executionAuthority);
                }
                body.run();
                // RegionTaskFanIn records helper failure so its coordinator can
                // drain siblings.  The pool wrapper must still observe W before
                // its caller publishes metrics, re-arms a region, or continues a
                // queue drain after that failed helper body.
                throwIfFailed();
            } catch (Throwable thrown) {
                failure = publishAndSelectFatal(thrown);
            } finally {
                if (causalExecution) {
                    try {
                        setCausalStep(previous);
                    } catch (Throwable cleanup) {
                        failure = publishAndSelectFatal(
                                FailStops.mergeFailureCapped(failure, cleanup));
                    }
                    if (authorityPublished) {
                        Throwable authorityFailure = null;
                        synchronized (lifecycleLock) {
                            if (!executionAuthority.active) {
                                authorityFailure = new IllegalStateException(
                                        "tracked foreign causal authority closed twice");
                            } else {
                                executionAuthority.active = false;
                            }
                            signalLifecycleWaiters();
                        }
                        if (authorityFailure != null) {
                            failure = publishAndSelectFatal(
                                    FailStops.mergeFailureCapped(failure, authorityFailure));
                        }
                    }
                }
                try {
                    failure = permit.finish(failure, causalExecution);
                } catch (Throwable terminalFailure) {
                    failure = publishAndSelectFatal(
                            FailStops.mergeFailureCapped(failure, terminalFailure));
                } finally {
                    // Even an invariant failure inside the permit terminal must
                    // not leave domain rebase waiting on an ownerless receipt.
                    failure = closeMainSafeBodyReceipt(failure);
                }
                if (failure != null) {
                    failure = publishAndSelectFatal(failure);
                }
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }
    }

    /** Pool-owned wrapper for global/main-safe/unit roots, linearizing start against fatal publication. */
    private class QueuedRootTask implements Runnable, RegionTaskFanIn.CancellableQueueEntry {
        private static final int QUEUED = 0;
        private static final int RUNNING = 1;
        private static final int TERMINAL = 2;
        private static final int CANCELLED = 3;

        private final Runnable body;
        private final Runnable cancellationTarget;
        private final AtomicInteger state = new AtomicInteger(QUEUED);
        final PublicationGate publication;

        private QueuedRootTask(Runnable body) {
            this(body, body, false);
        }

        private QueuedRootTask(Runnable body, Runnable cancellationTarget) {
            this(body, cancellationTarget, false);
        }

        private QueuedRootTask(Runnable body, Runnable cancellationTarget,
                               boolean accepted) {
            if (body == null) throw new NullPointerException("body");
            this.body = body;
            this.cancellationTarget = cancellationTarget;
            this.publication = new PublicationGate(accepted);
        }

        final boolean acceptPublication() {
            return publication.accept();
        }

        final Throwable cancelPublication(Throwable primary) {
            publication.cancel();
            return cancelBeforeStartInternal(primary);
        }

        @Override
        public void run() {
            if (!publication.awaitAccepted()) {
                throwIfFailed();
                return;
            }
            Throwable fatal;
            boolean started = false;
            synchronized (lifecycleLock) {
                fatal = fatalFailure;
                if (fatal == null) started = state.compareAndSet(QUEUED, RUNNING);
            }
            if (fatal != null) {
                Throwable failure = cancelBeforeStartInternal(fatal);
                FailStops.<RuntimeException>rethrow(
                        publishAndSelectFatal(failure));
                return;
            }
            if (!started) {
                if (state.get() == CANCELLED) return;
                throw new IllegalStateException("pool root executed more than once");
            }
            Throwable failure = null;
            try {
                body.run();
                throwIfFailed();
            } catch (Throwable thrown) {
                failure = publishAndSelectFatal(thrown);
            }
            try {
                state.set(TERMINAL);
            } catch (Throwable cleanup) {
                failure = publishAndSelectFatal(
                        FailStops.mergeFailureCapped(failure, cleanup));
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }

        @Override
        public void cancelQueuedBeforeStart() {
            Throwable failure = cancelBeforeStartInternal(null);
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }

        @Override
        public void cancelQueuedBeforeStartWithFailure(Throwable primary) {
            cancelBeforeStartInternal(primary);
        }

        private Throwable cancelBeforeStartInternal(Throwable primary) {
            publication.cancel();
            if (!state.compareAndSet(QUEUED, CANCELLED)) return primary;
            return cancelNestedEntry(cancellationTarget, primary);
        }
    }

    /** A root of the Main-only lane, with the island tick that left it to Main. */
    private class MainOnlyTask extends QueuedRootTask {
        private final HandedOver from;

        private MainOnlyTask(Runnable body, HandedOver from) {
            super(() -> from.run(body), body);
            this.from = from;
        }
    }

    private final class MainTicketTask extends MainOnlyTask {
        private MainTicketTask(Runnable body, HandedOver from) {
            super(body, from);
        }

        @Override
        public void run() {
            // A regular drain can find the root before its service index has been published.
            publication.awaitAccepted();
            mainTicketTasks.remove(this);
            super.run();
        }
    }

    /** Replay publication held outside the ordinary queues during an exact Main turn. */
    private final class DeferredRoot extends QueuedRootTask {
        private DeferredRoot(Runnable replay, Runnable cancellationTarget) {
            super(replay, cancellationTarget, false);
        }
    }

    private Throwable cancelNestedEntry(Runnable entry, Throwable primary) {
        Throwable failure = primary;
        if (entry instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
            try {
                cancellable.cancelQueuedBeforeStartWithFailure(primary);
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailureCapped(failure, cleanup);
            }
        }
        return failure;
    }

    /** Cancel one detached queue entry without entering its simulation body. */
    Throwable cancelQueuedEntry(Runnable entry, Throwable primary) {
        return cancelNestedEntry(entry, primary);
    }

    /** Cancel one queued external permit (MAIN_SYNC) without evaluating admission/body. */
    Throwable cancelQueuedPermit(ExternalPermit permit, Throwable primary) {
        if (permit.state.get() == ExternalPermit.TERMINAL) return primary;
        Throwable failure = primary;
        try {
            if (!permit.cancelBeforeRun()) {
                failure = FailStops.mergeFailureCapped(failure, new IllegalStateException(
                        "queued external permit was already running during fail-stop sweep"));
            }
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailureCapped(failure, cleanup);
        }
        return failure;
    }

    Throwable mergeCancellationFailure(Throwable primary, Throwable cleanup) {
        return FailStops.mergeFailureCapped(primary, cleanup);
    }

    void recordCancellationFailure(Throwable cleanup) {
        synchronized (lifecycleLock) {
            publicationFailure = FailStops.mergeFailureCapped(publicationFailure, cleanup);
        }
    }

    /** Pool-level lane for region-group work units (workers only). */
    private final ConcurrentLinkedQueue<Runnable> globalTasks = new ConcurrentLinkedQueue<>();

    private boolean enqueueRootTask(
            ConcurrentLinkedQueue<Runnable> lane,
            Runnable task,
            boolean mainOnly,
            boolean wakeOne,
            String rejectedMessage) {
        enterRootAdmission();
        QueuedRootTask queued = null;
        DeferredRoot deferred = null;
        boolean accepted = false;
        Throwable failure = null;
        try {
            synchronized (lifecycleLock) {
                deferred = deferExactRootEntryLocked(() -> {
                    if (!enqueueRootTask(lane, task, mainOnly, wakeOne, rejectedMessage)) {
                        throw new IllegalStateException(rejectedMessage);
                    }
                }, task);
                if (deferred != null) {
                    accepted = true;
                } else if (acceptSubmissionLocked()) {
                    if (mainOnly) {
                        HandedOver from = HandedOver.here();
                        queued = task instanceof TicketsOnTheWay.Signal ? new MainTicketTask(task, from)
                                : new MainOnlyTask(task, from);
                    } else {
                        queued = new QueuedRootTask(task);
                    }
                    lane.add(queued);
                    if (queued instanceof MainTicketTask ticket) mainTicketTasks.add(ticket);
                    accepted = true;
                }
            }
        } catch (Throwable thrown) {
            failure = publishAndSelectFatal(thrown);
        }
        if (failure != null) {
            if (queued != null) failure = queued.cancelPublication(failure);
            if (deferred != null) failure = deferred.cancelPublication(failure);
        }
        failure = closeRootAdmission(failure,
                queued == null ? null : queued.publication,
                deferred == null ? null : deferred.publication,
                null);
        if (failure != null) {
            if (queued != null) failure = queued.cancelPublication(failure);
            if (deferred != null) failure = deferred.cancelPublication(failure);
            FailStops.<RuntimeException>rethrow(
                    publishAndSelectFatal(failure));
        }
        if (wakeOne && queued != null) wake(1);
        return accepted;
    }

    boolean enqueueGlobal(Runnable task) {
        return enqueueRootTask(globalTasks, task, false, false, "deferred global task was rejected");
    }

    private ThreadPoolExecutor[] mobSpares;

    /** Direct handoff only. The live unit owns and joins every spare before its step token expires. */
    private synchronized Executor mobSpares() {
        var group = Thread.currentThread() instanceof RegionWorkerThread worker ? worker.cacheGroup : null;
        int slot = group == null ? 0 : group.index;
        if (mobSpares == null) mobSpares = new ThreadPoolExecutor[placement == null ? 1 : placement.groups.length];
        if (mobSpares[slot] == null) {
            // A Linux spare inherits the creating carrier's mask. Do not reuse it across cache groups.
            mobSpares[slot] = new ThreadPoolExecutor(0, Integer.MAX_VALUE, 120, TimeUnit.SECONDS,
                    new SynchronousQueue<>(), body -> {
                var thread = new RegionWorkerThread(body, "Fabrolia-Region-Spare-" + WORKER_COUNTER.incrementAndGet());
                thread.cacheGroup = group;
                thread.setDaemon(true);
                thread.setPriority(FabroliaConfig.getThreadPriority());
                return thread;
            });
        }
        return mobSpares[slot];
    }

    void runMobTurns(int count, MobBatch.Turns turns) {
        Executor spares = placement == null ? mobSpares() : task -> mobSpares().execute(task);
        var batch = new MobBatch(turns, spares, count);
        // Wake another carrier only for two slices of work.
        if (!runParts(count, 16, (from, to) -> batch.help(), batch)) batch.finish(null);
    }

    boolean tryRunEntityCalculation(int size, int minimumBatch, RegionScheduler.IntRangeTask body) {
        return runParts(size, minimumBatch, body, null);
    }

    private boolean runParts(int size, int minimumBatch, RegionScheduler.IntRangeTask body, MobBatch mobs) {
        int ranges = Math.min(size(), size / minimumBatch);
        if (ranges < 2 || !(Thread.currentThread() instanceof RegionWorkerThread origin)
                || origin.readyIndex(this) < 0 || currentThreadCausalStepForThisPoolOrNull() == null) {
            return false;
        }
        var group = mobs != null || origin.exclusiveEntityPhase != null ? origin.cacheGroup : null;
        if (group != null && mobs != null && group.needsHelp(size) && liveCoordinators <= 1) group = null;
        if (group != null) {
            ranges = Math.min(ranges, group.workers);
            if (ranges < 2) return false;
        }
        var queue = group == null ? globalTasks : group.tasks;
        var fanIn = new RegionTaskFanIn();
        var signals = new CalculationSignal[ranges];
        Throwable dispatchFailure = null;
        int first = mobs == null ? 0 : 1;
        try {
            for (int i = first; i < ranges; i++) {
                int start = (int) ((long) size * i / ranges);
                int end = (int) ((long) size * (i + 1) / ranges);
                var part = fanIn.register(() -> {
                    runAcceptedCausalBody(currentThreadCausalStepForThisPoolOrNull(),
                            () -> body.run(start, end));
                    RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                    if (worker != origin) worker.remoteCalculations++;
                });
                signals[i] = new CalculationSignal(part, mobs != null);
            }
            synchronized (lifecycleLock) {
                throwIfFailed();
                // Children of the live coordinator step, never deferrable exterior roots.
                for (int i = 1; i < ranges; i++) {
                    var signal = signals[i];
                    queue.add(new QueuedRootTask(signal, signal, true));
                }
            }
            wake(ranges - 1, group);
        } catch (Throwable failure) {
            dispatchFailure = publishAndSelectFatal(failure);
            fanIn.fail(dispatchFailure);
        }
        try {
            // Even a partial dispatch may have stopped a turn that only the coordinator can release.
            if (mobs != null) mobs.finish(dispatchFailure);
            if (dispatchFailure == null) {
                for (int i = first; i < ranges; i++) signals[i].run();
            }
        } catch (Throwable failure) {
            fanIn.fail(publishAndSelectFatal(failure));
        }
        fanIn.awaitAndRethrow();
        throwIfFailed();
        return true;
    }

    private static final class CalculationSignal
            implements Runnable, RegionTaskFanIn.CancellableQueueEntry {
        private final AtomicReference<RegionTaskFanIn.RegisteredTask> action;

        private final boolean stoppable;

        CalculationSignal(RegionTaskFanIn.RegisteredTask action, boolean stoppable) {
            this.action = new AtomicReference<>(action);
            this.stoppable = stoppable;
        }

        @Override public void run() {
            var task = action.getAndSet(null);
            if (task == null) return;
            RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
            Region region = worker.currentRegion;
            EpochDomain domain = worker.currentDomain;
            IslandEntityPhaseScope exclusive = worker.exclusiveEntityPhase;
            FunctionPartition function = worker.functionScope;
            // A coordinator pumping barrier dependencies still owes its own island a fence ACK.
            // Its signal is optional: the spare can drain the entire wave.
            if (stoppable && (region != null || domain != null || exclusive != null || function != null
                    || worker.unitRuntime != null || worker.islandDispatchInFlight || worker.mobTurn != null)) {
                task.cancelBeforeStart(null);
                return;
            }
            worker.currentRegion = null;
            worker.currentDomain = null;
            worker.exclusiveEntityPhase = null;
            worker.functionScope = null;
            try {
                task.run();
            } finally {
                worker.functionScope = function;
                worker.exclusiveEntityPhase = exclusive;
                worker.currentDomain = domain;
                worker.currentRegion = region;
            }
        }

        @Override public void cancelQueuedBeforeStart() {
            cancelQueuedBeforeStartWithFailure(null);
        }

        @Override public void cancelQueuedBeforeStartWithFailure(Throwable failure) {
            var task = action.getAndSet(null);
            if (task != null) task.cancelBeforeStart(failure);
        }
    }

    /**
     * Physical-Main-only lane for vanilla structures owned exclusively by the server thread.
     * Workers must never poll this lane (routed wrappers would re-enqueue here forever).
     */
    private final ConcurrentLinkedQueue<Runnable> mainOnlyTasks =
            new ConcurrentLinkedQueue<>();

    /** Index into mainOnlyTasks: claim waits run tickets, never arbitrary Main work. */
    private final ConcurrentLinkedQueue<MainTicketTask> mainTicketTasks = new ConcurrentLinkedQueue<>();

    boolean pollMainTicketRequest() {
        MainTicketTask ticket = mainTicketTasks.peek();
        if (ticket == null) return false;
        // Both queues have one consumer. Preserve the root and its usual admission/provenance.
        mainOnlyTasks.remove(ticket);
        ticket.run();
        return true;
    }

    /**
     * Main-safe global lane polled by both Main and workers. Entity GROUP tasks stay out:
     * Main spinning on a claim while the holder waits on mainThreadProcessor would deadlock.
     */
    private final ConcurrentLinkedQueue<Runnable> mainSafeTasks =
            new ConcurrentLinkedQueue<>();

    boolean enqueueGlobalMainOnly(Runnable task) {
        return enqueueRootTask(mainOnlyTasks, task, true, false, "deferred main-only task was rejected");
    }

    boolean enqueueGlobalMainSafe(Runnable task) {
        return enqueueRootTask(mainSafeTasks, task, false, false, "deferred main-safe task was rejected");
    }

    /** Drain mainSafeTasks (and mainOnlyTasks on physical Main) to a joint fixed point. */
    void drainMainSafeAll(boolean physicalMain) {
        Runnable body = () -> drainMainSafeBody(physicalMain);
        StepToken causalAuthority = currentThreadCausalStepForThisPoolOrNull();
        if (causalAuthority != null) {
            runAcceptedCausalBody(causalAuthority, body);
            return;
        }
        ExternalPermit permit = reserveSuccessBodyPermit(true);
        if (permit != null) runAcceptedExternalBody(permit, body);
    }

    private void drainMainSafeBody(boolean physicalMain) {
        throwIfFailed();
        for (;;) {
            Runnable g = physicalMain ? mainOnlyTasks.poll() : null;
            if (g == null) g = mainSafeTasks.poll();
            if (g == null) {
                if (!physicalMain || mainOnlyTasks.peek() == null) return;
                continue;
            }
            g.run();
        }
    }

    /**
     * Physical Main, under the all-island fence: runs what the islands left in the Main-only lane before a command
     * block of {@code island} runs its command in {@code tick} ({@link HandedOver#precedes}).
     */
    void drainMainOnlyBefore(long tick, IslandRegistry.PIsland island) {
        if (mainOnlyTasks.isEmpty()) return;
        Runnable body = () -> drainMainOnlyBeforeBody(tick, island);
        StepToken causalAuthority = currentThreadCausalStepForThisPoolOrNull();
        if (causalAuthority != null) {
            runAcceptedCausalBody(causalAuthority, body);
            return;
        }
        ExternalPermit permit = reserveSuccessBodyPermit(true);
        if (permit != null) runAcceptedExternalBody(permit, body);
    }

    private void drainMainOnlyBeforeBody(long tick, IslandRegistry.PIsland island) {
        throwIfFailed();
        for (Runnable queued : mainOnlyTasks) {
            // A task can drain the lane itself, so the walk may meet one that is gone.
            if (queued instanceof MainOnlyTask task && task.from.fromIsland() && task.from.precedes(tick, island)
                    && mainOnlyTasks.remove(task)) {
                task.run();
            }
        }
    }

    /**
     * One non-blocking barrier-pump step. Physical Main consumes only its two
     * Main lanes; non-Main helpers may also steal one ready region.
     */
    boolean stealOne(boolean physicalMain) {
        BooleanSupplier body = () -> stealOneBody(physicalMain);
        StepToken causalAuthority = currentThreadCausalStepForThisPoolOrNull();
        if (causalAuthority != null)
            return callAcceptedCausalBoolean(causalAuthority, body);
        ExternalPermit permit = reserveSuccessBodyPermit(true);
        return permit != null && callAcceptedExternalBoolean(permit, body);
    }

    private boolean stealOneBody(boolean physicalMain) {
        throwIfFailed();
        Runnable g = physicalMain ? mainOnlyTasks.poll() : null;
        if (g == null) g = mainSafeTasks.poll();
        if (g != null) {
            g.run();
            return true;
        }
        // Leave ready entries for region workers so Main does not compete with island owners.
        if (physicalMain) return false;
        ReadyEntry readyEntry = pollReady();
        if (readyEntry == null) {
            return false;
        }
        return stealReadyEntry(readyEntry);
    }

    private boolean stealReadyEntry(ReadyEntry readyEntry) {
        boolean worked = false;
        Throwable failure = null;
        try {
            worked = stealReadyEntryBody(readyEntry);
        } catch (Throwable thrown) {
            // Select W before retiring the only exact ready/tail witness.
            failure = publishAndSelectFatal(thrown);
        }
        closeReadyEntry(readyEntry, failure);
        return worked;
    }

    /** Retires the entry's receipts after its body, then rethrows the selected failure. */
    private void closeReadyEntry(ReadyEntry readyEntry, Throwable failure) {
        try {
            readyEntry.closeEntityReceipt();
        } catch (Throwable receiptFailure) {
            failure = publishAndSelectFatal(
                    FailStops.mergeFailureCapped(failure, receiptFailure));
        }
        try {
            readyEntry.closeClaimTransaction();
        } catch (Throwable transactionFailure) {
            failure = publishAndSelectFatal(
                    FailStops.mergeFailureCapped(failure, transactionFailure));
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    private boolean stealReadyEntryBody(ReadyEntry readyEntry) {
        Region r = readyEntry.region;
        EpochDomain readyDomain = r.domain;
        if (readyDomain != null) {
            EpochDomain.EntityDispatchPublication readyPublication =
                    readyDomain.entityDispatchPublication;
            if (!readyPublication.awaitAccepted()) {
                throwIfFailed();
                return false;
            }
            long readyEpoch = readyDomain.epoch;
            if (readyDomain.entityDispatchPublication == readyPublication
                    && r.groupedEpoch == readyEpoch
                    && r.entityEpoch < readyEpoch) {
                readyEntry.ensureEntityReceipt(readyPublication, readyEpoch);
            }
        }
        if (r.state() != RegionState.ACTIVE) {
            return false;
        }
        RegionizedServer rsPeek = RegionScheduler.forLevel(r.level);
        EpochDomain claimDomain = r.domain;
        long claimEpoch = claimDomain != null
                ? claimDomain.epoch : Long.MIN_VALUE;
        // Color gate: dropping is safe because the blocker's done-mark rearms dependents.
        if (!ColorGate.eligible(r, rsPeek)
                || r.domain != claimDomain
                || (claimDomain != null && claimDomain.epoch != claimEpoch)) {
            return false;
        }
        // Publish currentRegion before claim and clear after release (never nested) so
        // holder == T && T.currentRegion != r is unobservable to CrossRegionGuard, tick locks, and heal forensics.
        RegionWorkerThread stealer = Thread.currentThread() instanceof RegionWorkerThread worker
                ? worker : null;
        if (stealer != null && stealer.currentRegion != null) {
            return false;
        }
        if (stealer != null) stealer.currentRegion = r;
        if (!r.tryClaim(Thread.currentThread(), claimDomain, claimEpoch)) {
            if (stealer != null) stealer.currentRegion = null;
            return false;
        }
        readyEntry.claimTransactionOpen = true;
        // Nothing may run between a successful tryClaim and this try/finally: a throw there would leak the claim.
        boolean claimStamped = false;
        Throwable failure = null;
        try {
            throwIfFailed();
            RegionizedServer claimedServer = RegionScheduler.forLevel(r.level);
            boolean postClaimEligible = ColorGate.eligible(r, claimedServer);
            // Recheck after CAS in case DONE_SEAL published concurrently.
            if (postClaimEligible) {
                r.stampAcquire("stealOne");
                claimStamped = true;
                if (!rerouteIfMainSafe(r, Thread.currentThread())) {
                    r.queue().drain(Integer.MAX_VALUE);
                }
            }
        } catch (Throwable thrown) {
            // Publish fatal before releasing the claim so no successor starts in cleanup.
            failure = publishAndSelectFatal(thrown);
        } finally {
            if (claimStamped) {
                try {
                    r.stampRelease("stealOne");
                } catch (Throwable cleanupFailure) {
                    failure = publishAndSelectFatal(
                            FailStops.mergeFailureCapped(failure, cleanupFailure));
                }
            }
            try {
                r.release(Thread.currentThread());
            } catch (Throwable cleanupFailure) {
                failure = publishAndSelectFatal(
                        FailStops.mergeFailureCapped(failure, cleanupFailure));
            }
            if (stealer != null) stealer.currentRegion = null;
            if (failure == null) failure = fatalFailure;
            if (failure == null) {
                try {
                    // Re-arming and completion stamps publish success; they are never cleanup after a failed task.
                    runSuccessBodyIfHealthy(() -> {
                        RegionizedServer rsSteal = RegionScheduler.forLevel(r.level);
                        if (!r.queue().isEmpty()) {
                            publishReady(r);
                            wake(1);
                        }
                        ColorGate.tryMarkDone(r, rsSteal);
                    });
                } catch (Throwable completionFailure) {
                    failure = publishAndSelectFatal(
                            FailStops.mergeFailureCapped(failure, completionFailure));
                }
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        return true;
    }

    /**
     * Reroute tasks for regions outside the epoch's ordered participant set to the
     * main-safe lane (preserving FIFO). Caller must hold the region claim.
     *
     * @return true if rerouted or retained behind a domain-rebase cut (caller must not drain).
     */
    private boolean rerouteIfMainSafe(Region r, Thread holder) {
        synchronized (r.admissionLock) {
            if (r.currentWorker() != holder) {
                throw new IllegalStateException(
                        "main-safe reroute without the exact live region claim");
            }
            if (r.claimRebaseClosed()) {
                return true;
            }
            RegionizedServer rs = RegionScheduler.forLevel(r.level);
            if (rs == null || !rs.ownsRegion(r)
                    || !RegionScheduler.shouldRunMainSafe(rs, r)) {
                return false;
            }
            EpochDomain bodyDomain = r.domain;
            long bodyEpoch = bodyDomain == null
                    ? Long.MIN_VALUE : bodyDomain.epoch;
            Runnable task;
            synchronized (lifecycleLock) {
                // Keep beginDraining from splitting one FIFO between mixed and shutdown Main lanes.
                while ((task = r.queue().poll()) != null) {
                    transferToMainSafe(r, task, bodyDomain, bodyEpoch);
                }
            }
            return true;
        }
    }

    /**
     * Drain-owner-only transfer of a sealed global region's retained work during shutdown
     * after the previous claim tail has settled.
     */
    boolean rerouteClosedRegionForShutdown(Region r) {
        throwIfFailed();
        synchronized (lifecycleLock) {
            if (!rootAdmissionClosed || drainOwner != Thread.currentThread()) {
                throw new IllegalStateException(
                        "shutdown region reroute without the exact drain owner");
            }
        }
        synchronized (r.admissionLock) {
            if (r.hasClaimOrDoneSeal() || r.claimRebaseClosed()
                    || r.activeClaimTransactions() != 0) {
                return false;
            }
            RegionizedServer rs = RegionScheduler.forLevel(r.level);
            EpochDomain domain = r.domain;
            if (rs == null || !rs.ownsRegion(r) || rs.asyncActive
                    || domain == null || domain.owner != null
                    || !RegionScheduler.shouldRunMainSafe(rs, r)) {
                return false;
            }
            long epoch = domain.epoch;
            Runnable task;
            while ((task = r.queue().poll()) != null) {
                transferToMainSafe(r, task, domain, epoch);
            }
            return true;
        }
    }

    /** Caller owns region admission and the right to detach this FIFO entry. */
    private void transferToMainSafe(
            Region r, Runnable task, EpochDomain domain, long epoch) {
        try {
            if (!(task instanceof ExternalTask external)) {
                throw new IllegalStateException(
                        "untracked task reached the production region queue");
            }
            if (!external.attachMainSafeBodyReceipt(r, domain, epoch)) {
                throw new IllegalStateException(
                        "main-safe reroute crossed a domain-rebase cut");
            }
            synchronized (lifecycleLock) {
                // During stop, route to mainOnlyTasks so physical Main is the sole consumer of retained FIFO/suffix
                // work.
                if (rootAdmissionClosed) mainOnlyTasks.add(external);
                else mainSafeTasks.add(external);
            }
        } catch (Throwable transferFailure) {
            Throwable failure = publishAndSelectFatal(transferFailure);
            failure = cancelQueuedEntry(task, failure);
            FailStops.<RuntimeException>rethrow(
                    publishAndSelectFatal(failure));
        }
    }

    /**
     * Island tick-unit coordinator lane; only top-level ({@code allowUnits=true}) polls it so help-pumps cannot nest
     * units.
     */
    private final ConcurrentLinkedQueue<Runnable> unitTasks = new ConcurrentLinkedQueue<>();
    /** Already-admitted unit continuations (prioritized ahead of fresh heads). */
    private final ConcurrentLinkedQueue<Runnable> retainedTails = new ConcurrentLinkedQueue<>();
    /**
     * Live and detached coordinators until settlement (written under lifecycleLock).
     * Counting detached ones prevents fresh heads parked on a Main fence from occupying every carrier while Main waits
     * on them.
     */
    private volatile int liveCoordinators;

    RetainedUnit retainUnit(Runnable poll, Consumer<Throwable> abort) {
        StepToken step = currentThreadCausalStepForThisPoolOrNull();
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)
                || worker.readyIndex(this) < 0 || step == null || !step.unitActive) {
            throw new IllegalStateException("island continuation retained without an owning unit step");
        }
        var retained = new RetainedUnit(poll, abort);
        synchronized (lifecycleLock) {
            throwIfFailed();
            retainedUnits.add(retained);
            externalObligations++;
            try {
                worker.afterIslandHeadStep(retained::headExited);
                step.retainedUnit = retained;
            } catch (Throwable failure) {
                retained.close();
                throw failure;
            }
        }
        return retained;
    }

    /** One continuation of an already-admitted unit, not an unrelated root. */
    final class RetainedUnit {
        final Runnable poll;
        final Consumer<Throwable> abort;
        private Runnable tail;
        private boolean ready;
        private boolean exited;
        private boolean headReceiptRetired;
        private volatile boolean closed;
        private long pollAtNanos;

        RetainedUnit(Runnable poll, Consumer<Throwable> abort) {
            this.poll = Objects.requireNonNull(poll);
            this.abort = Objects.requireNonNull(abort);
        }

        boolean enqueue(Runnable body) {
            Objects.requireNonNull(body);
            boolean wake;
            try {
                synchronized (lifecycleLock) {
                    if (closed || ready || fatalFailure != null) return false;
                    if (exited) removeRetainedPollLocked(this);
                    ready = true;
                    tail = body;
                    wake = publishIfReadyLocked();
                }
            } catch (Throwable failure) {
                publishAndSelectFatal(failure);
                return false; // Retained receipt remains owned by failed-generation drain.
            }
            if (wake) wake(1);
            return true;
        }

        private void headExited(Throwable failure) {
            long pollAt = delayedRetainedPoll();
            boolean wakeTail = false;
            Thread wakeWaiter = null;
            synchronized (lifecycleLock) {
                exited = true;
                if (failure != null || fatalFailure != null || closed) return;
                if (ready) {
                    wakeTail = publishIfReadyLocked();
                } else {
                    scheduleRetainedPollLocked(this, pollAt);
                    wakeWaiter = signalRetainedPollWaiterLocked(true);
                }
            }
            LockSupport.unpark(wakeWaiter);
            if (wakeTail) wake(1);
        }

        private boolean publishIfReadyLocked() {
            if (!exited || tail == null || closed || fatalFailure != null) return false;
            // Already admitted to this generation; bypass fresh admission.
            retainedTails.add(new QueuedRootTask(tail, null, true));
            tail = null;
            signalLifecycleWaiters();
            return true;
        }

        void close() {
            boolean wakeHead;
            synchronized (lifecycleLock) {
                if (closed) return;
                closed = true;
                tail = null;
                if (exited && !ready) removeRetainedPollLocked(this);
                retainedUnits.remove(this);
                externalObligations--;
                wakeHead = headReceiptRetired && releaseCoordinatorLocked();
                if (rootAdmissionClosed) shutdownActivityEpoch++;
                signalLifecycleWaiters();
            }
            if (wakeHead) wake(1);
        }
    }

    private long delayedRetainedPoll() {
        // Round up by at most 1 ns to reserve zero for the idle fast path.
        return (retainedClock.getAsLong() + RETAINED_POLL_INTERVAL_NANOS) | 1L;
    }

    private void scheduleRetainedPollLocked(RetainedUnit unit, long pollAt) {
        // Clamp to the tail so clock reads outside the monitor never jump ahead of an advertised deadline.
        RetainedUnit last = retainedPolls.peekLast();
        unit.pollAtNanos = last != null && pollAt - last.pollAtNanos < 0L
                ? last.pollAtNanos : pollAt;
        retainedPolls.addLast(unit);
        if (last == null) nextRetainedPoll = unit.pollAtNanos;
    }

    private void removeRetainedPollLocked(RetainedUnit unit) {
        if (retainedPolls.peekFirst() == unit) {
            retainedPolls.removeFirst();
            updateRetainedPollDeadlineLocked();
        } else {
            retainedPolls.removeFirstOccurrence(unit);
        }
    }

    private void updateRetainedPollDeadlineLocked() {
        RetainedUnit first = retainedPolls.peekFirst();
        nextRetainedPoll = first == null ? 0L : first.pollAtNanos;
    }

    /** Assign under the idle-exit cut, or bring an advertised park forward. */
    private RegionWorkerThread signalRetainedPollWaiterLocked(boolean assignIdle) {
        if (nextRetainedPoll == 0L || !running || fatalFailure != null) return null;
        if (retainedPollWaiter != null) {
            if (retainedParkDeadline != 0L && nextRetainedPoll - retainedParkDeadline < 0L) {
                retainedParkDeadline = 0L;
                return retainedPollWaiter;
            }
            return null;
        }
        if (!assignIdle) return null;
        for (Thread thread : workers) {
            if (thread instanceof RegionWorkerThread worker && worker.parked) {
                retainedPollWaiter = worker;
                return worker;
            }
        }
        return null;
    }

    private void releaseRetainedPollWaiterLocked(RegionWorkerThread me) {
        if (retainedPollWaiter == me) {
            retainedPollWaiter = null;
            retainedParkDeadline = 0L;
        }
    }

    private void yieldRetainedPollWaiter(RegionWorkerThread me) {
        Thread wake;
        synchronized (lifecycleLock) {
            releaseRetainedPollWaiterLocked(me);
            wake = signalRetainedPollWaiterLocked(true);
        }
        LockSupport.unpark(wake);
    }

    private void pollRetainedUnit(StepToken step, RegionWorkerThread me, boolean timerOnly) {
        long deadline = nextRetainedPoll;
        if (deadline == 0L) return;
        long now = retainedClock.getAsLong();
        if (now - deadline < 0L) return;
        RetainedUnit due;
        Thread wake;
        synchronized (lifecycleLock) {
            due = retainedPolls.peekFirst();
            if (due == null || now - due.pollAtNanos < 0L || fatalFailure != null) return;
            // Detach before running the callback so another carrier can poll other retained units.
            retainedPolls.removeFirst();
            updateRetainedPollDeadlineLocked();
            releaseRetainedPollWaiterLocked(me);
            wake = signalRetainedPollWaiterLocked(true);
        }
        LockSupport.unpark(wake);
        if (!due.closed) runAcceptedCausalBody(step, due.poll);

        long pollAt = delayedRetainedPoll();
        wake = null;
        synchronized (lifecycleLock) {
            if (!due.ready && !due.closed && fatalFailure == null) {
                scheduleRetainedPollLocked(due, pollAt);
                // A timer-only turn re-arms its own park cut without waking a peer.
                wake = signalRetainedPollWaiterLocked(!timerOnly);
            }
        }
        LockSupport.unpark(wake);
    }

    boolean enqueueUnit(Runnable task) {
        return enqueueRootTask(unitTasks, task, false, true, "deferred unit task was rejected");
    }

    private void workerLoop() {
        RegionWorkerThread me = (RegionWorkerThread) Thread.currentThread();
        boolean spare = me == workers[size()];
        boolean timerOnly = false;
        long nextOrdinaryProbe = 0L;
        if (spare) restSpare();
        while (true) {
            Throwable stepFailure = null;
            StepToken step;
            synchronized (lifecycleLock) {
                while (running && exactTurnPaused && fatalFailure == null) {
                    try {
                        awaitLifecycleChange();
                    } catch (InterruptedException ignored) {
                    }
                }
                if (!running || fatalFailure != null) {
                    releaseRetainedPollWaiterLocked(me);
                    break;
                }
                step = new StepToken(this);
                step.active = true;
                activeSteps.incrementAndGet();
            }
            boolean worked = false;
            try {
                setCausalStep(step);
                me.outbound.open();
                pollRetainedUnit(step, me, timerOnly);
                if (!timerOnly) worked = workOnce(me, !spare);
                me.outbound.close();
            } catch (Throwable thrown) {
                stepFailure = publishAndSelectFatal(thrown);
                try {
                    me.outbound.closeAfter(stepFailure);
                } catch (Throwable cleanup) {
                    stepFailure = publishAndSelectFatal(FailStops.mergeFailureCapped(stepFailure, cleanup));
                }
            } finally {
                try {
                    me.clearReadMemos();
                    me.chunkCache.clear();
                } catch (Throwable cleanup) {
                    stepFailure = publishAndSelectFatal(FailStops.mergeFailureCapped(stepFailure, cleanup));
                }
                boolean handoff = me.hasIslandHeadStep();
                try {
                    if (handoff) {
                        // Revoke causal authority before publishing another carrier; activeSteps still pins teardown.
                        synchronized (lifecycleLock) {
                            step.active = false;
                        }
                        setCausalStep(null);
                        me.finishIslandHeadStep(stepFailure != null ? stepFailure : fatalFailure);
                    }
                } catch (Throwable cleanup) {
                    stepFailure = publishAndSelectFatal(FailStops.mergeFailureCapped(stepFailure, cleanup));
                } finally {
                    boolean wakeHead = false;
                    synchronized (lifecycleLock) {
                        if (!handoff) step.active = false;
                        if (step.admittedUnitHead) {
                            RetainedUnit retained = step.retainedUnit;
                            if (retained == null || retained.closed) {
                                wakeHead = releaseCoordinatorLocked();
                            } else {
                                retained.headReceiptRetired = true;
                            }
                        }
                        activeSteps.decrementAndGet();
                        signalLifecycleWaiters();
                    }
                    if (!handoff) setCausalStep(null);
                    if (wakeHead) wake(1);
                }
            }
            if (stepFailure != null) return;
            if (worked) continue;
            if (spare) {
                restSpare();
                continue;
            }
            if (!timerOnly) nextOrdinaryProbe = 0L;
            timerOnly = parkIdleWorker(me, nextOrdinaryProbe);
            if (timerOnly && nextOrdinaryProbe == 0L) {
                // Keep the idle fallback for detached portal work probed on ordinary turns.
                nextOrdinaryProbe = (retainedClock.getAsLong() + IDLE_PARK_NANOS) | 1L;
            }
        }
    }

    private boolean ordinaryWorkVisible(RegionWorkerThread me) {
        return globalTasks.peek() != null || me.cacheGroup != null && me.cacheGroup.tasks.peek() != null
                || mainSafeTasks.peek() != null || mayHaveEligibleUnit() || ready.mayHaveWork();
    }

    /** Return true only for a deadline-only step, not entry into ordinary work. */
    private boolean parkIdleWorker(RegionWorkerThread me, long nextOrdinaryProbe) {
        me.parked = true;
        if (!ordinaryWorkVisible(me)) {
            long deadline = 0L;
            synchronized (lifecycleLock) {
                if (running && fatalFailure == null && nextRetainedPoll != 0L
                        && (retainedPollWaiter == null || retainedPollWaiter == me)) {
                    retainedPollWaiter = me;
                    deadline = retainedParkDeadline = nextRetainedPoll;
                } else {
                    releaseRetainedPollWaiterLocked(me);
                }
            }
            long parkNanos = deadline == 0L ? IDLE_PARK_NANOS
                    : deadline - retainedClock.getAsLong();
            if (parkNanos > 0L) idlePark.accept(this, parkNanos);
        }
        boolean ownsWait;
        synchronized (lifecycleLock) {
            // Clear under lifecycleLock so a publisher either assigns this worker before this cut or picks another idle
            // carrier.
            me.parked = false;
            ownsWait = retainedPollWaiter == me;
            if (ownsWait) {
                retainedParkDeadline = 0L;
            } else if (retainedPollWaiter != null || nextRetainedPoll == 0L) {
                return false;
            }
        }
        if (ownsWait && running && fatalFailure == null && nextRetainedPoll != 0L
                && (nextOrdinaryProbe == 0L || retainedClock.getAsLong() - nextOrdinaryProbe < 0L)
                && !ordinaryWorkVisible(me)) return true;
        yieldRetainedPollWaiter(me);
        return false;
    }

    boolean isOwnWorker(Thread thread) {
        if (!(thread instanceof RegionWorkerThread)) return false;
        for (Thread worker : workers) if (worker == thread) return true;
        return false;
    }

    private boolean acceptSubmissionLocked() {
        if (!running || !accepting) return false;
        if (exactTurnPaused) return Thread.currentThread() == exactTurnOwner;
        if (exactTurnRequested) {
            Thread caller = Thread.currentThread();
            return caller == exactTurnOwner || isOwnWorker(caller)
                    || hasLiveCausalStepLocked();
        }
        if (!rootAdmissionClosed) return true;
        Thread caller = Thread.currentThread();
        return caller == drainOwner || isOwnWorker(caller)
                || hasLiveCausalStepLocked();
    }

    /** Defer unrelated roots arriving during an exact turn so they cannot starve its fixed point. */
    private boolean deferExactRootLocked(Runnable replay) {
        if (hasLiveCausalStepLocked()) return false;
        return deferExactRootLocked(replay, null);
    }

    private boolean deferExactRootLocked(Runnable replay, Runnable cancellationTarget) {
        DeferredRoot deferred = deferExactRootEntryLocked(replay, cancellationTarget);
        if (deferred == null) return false;
        if (!deferred.acceptPublication()) {
            throw new IllegalStateException("deferred root publication cancelled before commit");
        }
        return true;
    }

    /** Caller keeps the returned receipt OFFERING until its admission closes. */
    private DeferredRoot deferExactRootEntryLocked(
            Runnable replay, Runnable cancellationTarget) {
        // A fatal failure closes the deferred roots too, or a paused exact turn would still accept new work.
        if (fatalFailure != null) return null;
        if (!exactTurnRequested && !exactTurnPaused) return null;
        Thread caller = Thread.currentThread();
        if (caller == exactTurnOwner || isOwnWorker(caller)
                || hasLiveCausalStepLocked()) return null;
        DeferredRoot deferred = new DeferredRoot(replay, cancellationTarget);
        // CLQ allocates its node before the linking CAS (unlike ArrayDeque, no OOME after advancing tail).
        exactDeferredRoots.add(deferred);
        return deferred;
    }

    private boolean hasLiveCausalStepLocked() {
        StepToken token = causalStep();
        return token != null && token.owner == this && token.active;
    }

    /** Cold-path proof that the calling thread holds a live causal step (including foreign handoffs). */
    static boolean currentThreadHasLiveCausalStep() {
        StepToken token = causalStep();
        if (token == null) return false;
        synchronized (token.owner.lifecycleLock) {
            return token.active;
        }
    }

    /** Lock-free owner lookup for already-accepted causal bodies (pinned by activeSteps or ExternalPermit). */
    static RegionWorkerPool currentThreadCausalOwnerOrNull() {
        StepToken token = causalStep();
        return token != null && token.active ? token.owner : null;
    }

    /** Finish the entered unit, then yield for admission cuts or metadata backlog. */
    static boolean currentUnitChainMustYield() {
        RegionWorkerPool owner = currentThreadCausalOwnerOrNull();
        if (owner == null) return false;
        synchronized (owner.lifecycleLock) {
            return owner.exactTurnRequested || owner.exactTurnPaused;
        }
    }

    private StepToken currentThreadCausalStepForThisPoolOrNull() {
        StepToken token = causalStep();
        return token != null && token.owner == this && token.active ? token : null;
    }

    private static final class StepToken {
        final RegionWorkerPool owner;
        boolean active;
        boolean unitActive;
        boolean admittedUnitHead;
        RetainedUnit retainedUnit;

        StepToken(RegionWorkerPool owner) {
            this.owner = owner;
        }
    }

    private int globalQueueSize() {
        int size = globalTasks.size();
        if (placement != null) {
            for (var group : placement.groups) size += group.tasks.size();
        }
        return size;
    }

    private boolean localQueuesEmpty() {
        if (placement != null) {
            for (var group : placement.groups) if (!group.tasks.isEmpty()) return false;
        }
        return true;
    }

    private boolean ordinaryQueuesEmpty() {
        return ready.isEmpty() && globalTasks.isEmpty() && localQueuesEmpty()
                && mainOnlyTasks.isEmpty() && mainSafeTasks.isEmpty()
                && unitTasks.isEmpty() && retainedTails.isEmpty();
    }

    /** Detached accepted data waits while ordinary roots drain into an exact turn. */
    boolean mayServiceDetachedTransfers() {
        synchronized (lifecycleLock) {
            return running && fatalFailure == null && !exactTurnRequested && !exactTurnPaused;
        }
    }

    /** One work step on a worker thread. Returns true if work was executed or attempted. */
    boolean workOnce(RegionWorkerThread me, boolean allowUnits) {
        return workOnce(me, allowUnits, true);
    }

    /** Dependencies may unblock an own member; unrelated ready bodies may not. */
    boolean workBarrierDependenciesOnce(RegionWorkerThread me) {
        return workOnce(me, false, false);
    }

    private boolean workOnce(RegionWorkerThread me, boolean allowUnits, boolean allowReady) {
        boolean worked = workOnceBody(me, allowUnits, allowReady);
        // Monotonic volatile read outside lifecycleLock is safe: false means this step published
        // before beginDraining's volatile write, which precedes the first shutdown progress pass.
        if (worked && rootAdmissionClosed) {
            synchronized (lifecycleLock) {
                shutdownActivityEpoch++;
                signalLifecycleWaiters();
            }
        }
        return worked;
    }

    private boolean workOnceBody(RegionWorkerThread me, boolean allowUnits, boolean allowReady) {
        throwIfFailed();
        boolean regularWorker = allowUnits && me != null;
        if (regularWorker && me.regularSelections >= MAX_REGULAR_BEFORE_PROBE) {
            me.regularSelections = 0;
            boolean preferDependency = me.preferDependencyProbe;
            me.preferDependencyProbe = !preferDependency;
            if (preferDependency && workDependency(me)) return true;
            if (workUnit()) return true;
            if (!preferDependency && workDependency(me)) return true;
        }
        if (allowUnits && NetherPortalTransfers.serviceOne()) {
            if (regularWorker) me.regularSelections++;
            return true;
        }
        ReadyEntry entry = allowReady ? ready.poll(readyIndex()) : null;
        if (entry != null) {
            if (regularWorker) me.regularSelections++;
            return acceptReady(entry) && workReadyEntry(me, entry);
        }
        if (allowUnits && workUnit()) {
            if (regularWorker) me.regularSelections++;
            return true;
        }
        if (!workDependency(me)) return false;
        if (regularWorker) me.regularSelections = 0;
        return true;
    }

    private boolean workUnit() {
        Runnable task = retainedTails.poll();
        if (task != null) {
            task.run();
            return true;
        }
        if (liveCoordinators >= size() || unitTasks.peek() == null) return false;
        synchronized (lifecycleLock) {
            if (liveCoordinators >= size()) return false;
            task = unitTasks.poll();
            if (task == null) return false;
            liveCoordinators++;
        }
        StepToken step = currentThreadCausalStepForThisPoolOrNull();
        if (step != null) {
            step.admittedUnitHead = true;
            step.unitActive = true;
        }
        try {
            task.run();
        } finally {
            if (step != null) {
                step.unitActive = false;
            } else {
                boolean wakeHead;
                synchronized (lifecycleLock) {
                    wakeHead = releaseCoordinatorLocked();
                }
                if (wakeHead) wake(1);
            }
        }
        return true;
    }

    /** Idle scout only; admission rechecks under lifecycleLock. */
    private boolean mayHaveEligibleUnit() {
        return retainedTails.peek() != null
                || (liveCoordinators < size() && unitTasks.peek() != null);
    }

    /** Caller holds lifecycleLock. A full-to-eligible transition can wake a parked carrier. */
    private boolean releaseCoordinatorLocked() {
        return liveCoordinators-- == size() && fatalFailure == null
                && unitTasks.peek() != null;
    }

    private boolean workDependency(RegionWorkerThread me) {
        Runnable task = globalTasks.poll();
        if (task == null && me != null && me.cacheGroup != null) task = me.cacheGroup.tasks.poll();
        if (task == null) task = mainSafeTasks.poll();
        if (task == null) return false;
        task.run();
        return true;
    }

    private boolean workReadyEntry(RegionWorkerThread me, ReadyEntry readyEntry) {
        boolean worked = false;
        Throwable failure = null;
        try {
            worked = workReadyEntryBody(me, readyEntry);
        } catch (Throwable thrown) {
            // Select W before retiring the only exact ready/tail witness.
            failure = publishAndSelectFatal(thrown);
        }
        closeReadyEntry(readyEntry, failure);
        return worked;
    }

    /** Consume an already-published entity obligation directly via a synthetic ReadyEntry. */
    boolean helpAcceptedEntityRegion(RegionWorkerThread me, Region region,
                                     EpochDomain.EntityDispatchPublication publication,
                                     long epoch) {
        EpochDomain domain = region.domain;
        if (domain == null || domain.epoch != epoch
                || domain.entityDispatchPublication != publication
                || !publication.awaitAccepted()) {
            throw new IllegalStateException(
                    "island barrier helper lost its accepted dispatch generation");
        }
        ReadyEntry direct = new ReadyEntry(region, true, publication, epoch);
        return workReadyEntry(me, direct);
    }

    private boolean workReadyEntryBody(RegionWorkerThread me, ReadyEntry readyEntry) {
            Region claimed = readyEntry.region;
            EpochDomain readyDomain = claimed.domain;
            if (readyDomain != null) {
                EpochDomain.EntityDispatchPublication readyPublication =
                        readyDomain.entityDispatchPublication;
                if (!readyPublication.awaitAccepted()) {
                    throwIfFailed();
                    return true;
                }
                long readyEpoch = readyDomain.epoch;
                if (readyDomain.entityDispatchPublication == readyPublication
                        && claimed.groupedEpoch == readyEpoch
                        && claimed.entityEpoch < readyEpoch) {
                    readyEntry.ensureEntityReceipt(readyPublication, readyEpoch);
                }
            }
            if (claimed.state() != RegionState.ACTIVE) return true;
            EpochDomain claimDomain = claimed.domain;
            long claimEpoch = claimDomain != null
                    ? claimDomain.epoch : Long.MIN_VALUE;
            if (!ColorGate.eligible(claimed, RegionScheduler.forLevel(claimed.level))
                    || claimed.domain != claimDomain
                    || (claimDomain != null && claimDomain.epoch != claimEpoch)) {
                return true;
            }
            // Publish currentRegion before claim and clear after release (never nested) so
            // holder == T && T.currentRegion != claimed is unobservable to CrossRegionGuard, tick locks, and heal
            // forensics.
            Region prevPublished = me.currentRegion;
            if (prevPublished != null) {
                throw new IllegalStateException(
                        "nested region claim: " + me.getName() + " entering "
                                + Long.toHexString(claimed.gridKey) + " while publishing "
                                + Long.toHexString(prevPublished.gridKey));
            }
            me.currentRegion = claimed;
            if (!claimed.tryClaim(me, claimDomain, claimEpoch)) {
                me.currentRegion = prevPublished;
                return true;
            }
            readyEntry.claimTransactionOpen = true;
            // Nothing may run between a successful tryClaim and this try/finally: a throw there would leak the claim.
            boolean claimStamped = false;
            Throwable phaseFailure = null;
            try {
                throwIfFailed();
                RegionizedServer claimedServer = RegionScheduler.forLevel(claimed.level);
                // Post-CAS recheck in case DONE_SEAL published concurrently.
                if (ColorGate.eligible(claimed, claimedServer)) {
                    claimed.stampAcquire("workOnce");
                    claimStamped = true;
                    if (!rerouteIfMainSafe(claimed, me)) {
                        claimed.queue().drain(Integer.MAX_VALUE);
                    }
                }
            } catch (Throwable thrown) {
                // Publish fatal before releasing the claim so no successor starts in cleanup.
                phaseFailure = publishAndSelectFatal(thrown);
            } finally {
                if (claimStamped) {
                    try {
                        claimed.stampRelease("workOnce");
                    } catch (Throwable cleanupFailure) {
                        phaseFailure = publishAndSelectFatal(
                                FailStops.mergeFailureCapped(phaseFailure, cleanupFailure));
                    }
                }
                try {
                    claimed.release(me);
                } catch (Throwable cleanupFailure) {
                    phaseFailure = publishAndSelectFatal(
                            FailStops.mergeFailureCapped(phaseFailure, cleanupFailure));
                }
                if (phaseFailure == null) phaseFailure = fatalFailure;
                // Re-arming and completion publish success; a failed phase gets neither.
                if (phaseFailure == null) {
                    try {
                        final Region releasedRegion = claimed;
                        runSuccessBodyIfHealthy(() -> {
                            RegionizedServer rs = RegionScheduler.forLevel(
                                    releasedRegion.level);
                            if (!releasedRegion.queue().isEmpty()) {
                                publishReady(releasedRegion);
                            }
                            ColorGate.tryMarkDone(releasedRegion, rs);
                        });
                    } catch (Throwable completionFailure) {
                        phaseFailure = publishAndSelectFatal(
                                FailStops.mergeFailureCapped(phaseFailure, completionFailure));
                    }
                }
                me.currentRegion = prevPublished;
            }
            if (phaseFailure != null) {
                FailStops.<RuntimeException>rethrow(phaseFailure);
            }
            return true;
    }
}
