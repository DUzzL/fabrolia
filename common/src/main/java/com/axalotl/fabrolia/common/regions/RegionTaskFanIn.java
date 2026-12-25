package com.axalotl.fabrolia.common.regions;

import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Failure-preserving fan-in for helper work under one Region claim.
 * Each registered task holds an obligation until return or pre-start cancellation so a
 * failure cannot release the claim while sibling helpers still run. The first failure
 * closes the start gate atomically, cancels queued bodies, awaits running ones, and
 * rethrows the first failure with bounded suppressed diagnostics.
 */
public final class RegionTaskFanIn {
    private static final int NEW = 0;
    private static final int RUNNING = 1;
    private static final int TERMINAL = 2;
    private static final int CANCELLED = 3;
    private static final int MAX_SUPPRESSED = 8;

    private final AtomicInteger pending = new AtomicInteger();
    private final ArrayList<RegisteredTask> registered = new ArrayList<>();
    private Throwable firstFailure;
    private int suppressedFailures;

    /** Hook for queue wrappers to close publication and fan-in obligations without running after fail-stop. */
    public interface CancellableQueueEntry {
        void cancelQueuedBeforeStart();

        /** Failure-aware shutdown cut; entries owning a future/fan-in may record {@code primary}. */
        default void cancelQueuedBeforeStartWithFailure(Throwable primary) {
            cancelQueuedBeforeStart();
        }
    }

    /** Register before publication so a fast helper cannot escape the fan-in. */
    public RegisteredTask register(Runnable body) {
        RegisteredTask task = new RegisteredTask(Objects.requireNonNull(body, "body"));
        synchronized (this) {
            registered.add(task);
            pending.incrementAndGet();
            if (firstFailure != null) task.cancelNewLocked();
        }
        return task;
    }

    /** Retain a coordinator/publication failure without opening pending obligations. */
    public void fail(Throwable failure) {
        recordFailure(failure);
    }

    /** Wait without a force-open timeout, then rethrow the first failure. */
    public void awaitAndRethrow() {
        boolean interrupted = false;
        long spinUntil = System.nanoTime() + 30_000L;
        while (pending.get() != 0) {
            if (Thread.interrupted()) interrupted = true;
            if (System.nanoTime() < spinUntil) {
                Thread.onSpinWait();
            } else {
                LockSupport.parkNanos(25_000L);
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        Throwable failure;
        synchronized (this) {
            failure = firstFailure;
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    private void recordFailure(Throwable failure) {
        if (failure == null) return;
        Throwable selected = RegionScheduler.isActive()
                ? RegionScheduler.publishFatalAndSelectWinner(failure)
                : failure;
        synchronized (this) {
            recordSelectedFailureLocked(selected);
        }
    }

    /** Caller holds this monitor; W was selected before acquiring it. */
    private void recordSelectedFailureLocked(Throwable failure) {
        if (firstFailure == null) {
            firstFailure = failure;
            // run() takes this monitor before NEW -> RUNNING, so every NEW task is unstarted.
            for (int i = 0, size = registered.size(); i < size; i++) {
                registered.get(i).cancelNewLocked();
            }
        } else if (firstFailure != failure && suppressedFailures < MAX_SUPPRESSED) {
            try {
                firstFailure.addSuppressed(failure);
                suppressedFailures++;
            } catch (Throwable ignored) {
                // Diagnostics must never replace the primary failure or open the fan-in.
            }
        }
    }

    public final class RegisteredTask implements Runnable, CancellableQueueEntry {
        private final Runnable body;
        private final AtomicInteger state = new AtomicInteger(NEW);

        private RegisteredTask(Runnable body) {
            this.body = body;
        }

        @Override
        public void run() {
            boolean started = false;
            Throwable duplicateFailure = null;
            synchronized (RegionTaskFanIn.this) {
                int current = state.get();
                if (current == NEW) {
                    if (firstFailure == null) {
                        started = state.compareAndSet(NEW, RUNNING);
                    } else {
                        cancelNewLocked();
                    }
                } else if (current != CANCELLED) {
                    duplicateFailure = new IllegalStateException(
                            "region helper executed more than once");
                }
            }
            if (duplicateFailure != null) recordFailure(duplicateFailure);
            if (!started) return;
            Throwable failure = null;
            try {
                // Admit against global W too: fan-in monitor does not serialize with lifecycleLock (covers direct
                // runs).
                RegionScheduler.runSuccessBodyIfHealthy(body);
            } catch (Throwable thrown) {
                recordFailure(thrown);
                failure = thrown;
            }
            if (failure == null) {
                try {
                    // Align normal pending==0 completion with the scheduler's success-vs-W cut.
                    RegionScheduler.commitSuccessIfHealthy(this::retireRunning);
                    return;
                } catch (Throwable selectedFailure) {
                    recordFailure(selectedFailure);
                    failure = selectedFailure;
                }
            }
            if (failure != null) retireRunning();
        }

        private void retireRunning() {
            // Guard against double decrement if fail-stop races with post-commit retirement.
            if (state.compareAndSet(RUNNING, TERMINAL)) pending.decrementAndGet();
        }

        /** Cancel if still NEW; if already RUNNING its own finally owns retirement. Still records {@code failure}. */
        public boolean cancelBeforeStart(Throwable failure) {
            Throwable selected = failure == null ? null
                    : (RegionScheduler.isActive()
                            ? RegionScheduler.publishFatalAndSelectWinner(failure)
                            : failure);
            synchronized (RegionTaskFanIn.this) {
                boolean cancelled = cancelNewLocked();
                if (selected != null) recordSelectedFailureLocked(selected);
                return cancelled;
            }
        }

        @Override
        public void cancelQueuedBeforeStart() {
            cancelBeforeStart(null);
        }

        @Override
        public void cancelQueuedBeforeStartWithFailure(Throwable primary) {
            cancelBeforeStart(primary);
        }

        /** Caller holds RegionTaskFanIn.this. */
        private boolean cancelNewLocked() {
            if (!state.compareAndSet(NEW, CANCELLED)) return false;
            pending.decrementAndGet();
            return true;
        }
    }
}
