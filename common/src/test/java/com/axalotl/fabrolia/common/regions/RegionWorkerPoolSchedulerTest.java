package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegionWorkerPoolSchedulerTest {
    @Test
    void inlineReadySignalDoesNotRunBeforeHeadUnwindsAndTailSurvivesDrain() {
        var pool = new RegionWorkerPool(2);
        var signalled = new CountDownLatch(1);
        var releaseHead = new CountDownLatch(1);
        var otherUnit = new CountDownLatch(1);
        var postedOutbox = new AtomicBoolean();
        var headExiting = new AtomicBoolean();
        var tails = new AtomicInteger();
        pool.start();
        try {
            assertTrue(pool.enqueueUnit(() -> {
                // Queue a held off-loop operation on the current physical
                // carrier; the continuation must observe its scheduling.
                new ConnectionOutbox().offer(task -> {
                    postedOutbox.set(true);
                    task.run();
                }, () -> {}, false, true);
                var unit = pool.retainUnit(() -> {}, failure -> {
                    throw new AssertionError("orderly drain cancelled retained unit", failure);
                });
                assertTrue(unit.enqueue(() -> {
                    try {
                        assertTrue(headExiting.get(), "tail entered before the retained head unwound");
                        assertTrue(postedOutbox.get(), "tail entered before the physical outbox closed");
                        tails.incrementAndGet();
                    } finally {
                        unit.close();
                    }
                }));
                signalled.countDown();
                await(releaseHead);
                headExiting.set(true);
            }));
            await(signalled);
            assertTrue(pool.enqueueUnit(otherUnit::countDown));
            await(otherUnit); // A later FIFO unit passed; the first tail is not visible yet.
            assertEquals(0, tails.get());
            pool.beginDraining(Thread.currentThread());
        } finally {
            releaseHead.countDown();
            pool.stop();
        }
        assertEquals(1, tails.get());
    }

    @Test
    void physicalExitHookHasNoCausalAuthorityButStillPinsTheStep() {
        var pool = new RegionWorkerPool(1);
        var hookEntered = new CountDownLatch(1);
        var releaseHook = new CountDownLatch(1);
        var ownerInHook = new AtomicReference<RegionWorkerPool>();
        pool.start();
        try {
            assertTrue(pool.enqueueUnit(() -> {
                var worker = (RegionWorkerThread) Thread.currentThread();
                worker.afterIslandHeadStep(failure -> {
                    ownerInHook.set(RegionWorkerPool.currentThreadCausalOwnerOrNull());
                    hookEntered.countDown();
                    await(releaseHook);
                });
            }));
            await(hookEntered);
            assertNull(ownerInHook.get(), "the unwound head could still admit causal work");
            assertFalse(pool.workersIdleForMainService(),
                    "the exit hook retired its active-step receipt early");
        } finally {
            releaseHook.countDown();
            pool.stop();
        }
    }

    @Test
    void oneCarrierFinishesTheDetachedIslandBeforeAdmittingACommandWaiter() {
        commandFenceWaitsForDetachedIsland(1);
    }

    @Test
    void saturatedCarriersLeaveOneForTheDetachedIslandThatMainMustFence() {
        commandFenceWaitsForDetachedIsland(3);
    }

    private static void commandFenceWaitsForDetachedIsland(int carriers) {
        var pool = new RegionWorkerPool(carriers);
        var islandHead = new CountDownLatch(1);
        var letHeadUnwind = new CountDownLatch(1);
        var mainFenceOpen = new CountDownLatch(1);
        var parkedCommands = new CountDownLatch(carriers - 1);
        var detachedTerminal = new CountDownLatch(1);
        var retained = new AtomicReference<RegionWorkerPool.RetainedUnit>();
        var admittedBeforeTerminal = new AtomicInteger();
        var allCommandsEntered = new CountDownLatch(carriers);
        var terminal = new AtomicBoolean();
        pool.start();
        try {
            assertTrue(pool.enqueueUnit(() -> {
                retained.set(pool.retainUnit(() -> {}, failure -> {}));
                islandHead.countDown();
                await(letHeadUnwind);
            }));
            await(islandHead);
            for (int i = 0; i < carriers; i++) {
                assertTrue(pool.enqueueUnit(() -> {
                    if (!terminal.get()) admittedBeforeTerminal.incrementAndGet();
                    parkedCommands.countDown();
                    allCommandsEntered.countDown();
                    // Same wait graph as routed commands: this coordinator
                    // holds its own claim and lends/parks until Main is done.
                    await(mainFenceOpen);
                }));
            }
            await(parkedCommands);
            assertTrue(pool.enqueueGlobal(() -> {
                // This member receipt is the only route to A's terminal cut.
                var unit = retained.get();
                assertTrue(unit.enqueue(() -> {
                    terminal.set(true);
                    unit.close();
                    detachedTerminal.countDown();
                }));
            }));
            letHeadUnwind.countDown();
            // Main cannot release command waiters before fencing detached A.
            await(detachedTerminal);
            assertEquals(carriers - 1, admittedBeforeTerminal.get());
            mainFenceOpen.countDown();
            await(allCommandsEntered);
        } finally {
            // Teardown only: a regression can unfence B so the test cannot leak workers.
            letHeadUnwind.countDown();
            mainFenceOpen.countDown();
            stopTestPool(pool, allCommandsEntered.getCount() == 0L && detachedTerminal.getCount() == 0L);
        }
    }

    @Test
    void spareCoordinatorSlotLetsAnIndependentIslandAdvanceDuringADetachedMember() {
        var pool = new RegionWorkerPool(2);
        var memberEntered = new CountDownLatch(1);
        var finishMember = new CountDownLatch(1);
        var independentAdvanced = new CountDownLatch(1);
        var retainedAdvanced = new CountDownLatch(1);
        pool.start();
        try {
            assertTrue(pool.enqueueUnit(() -> {
                var unit = pool.retainUnit(() -> {}, failure -> {});
                assertTrue(pool.enqueueGlobal(() -> {
                    memberEntered.countDown();
                    await(finishMember);
                    assertTrue(unit.enqueue(() -> {
                        unit.close();
                        retainedAdvanced.countDown();
                    }));
                }));
                pool.wake(1);
            }));
            await(memberEntered);
            assertTrue(pool.enqueueUnit(independentAdvanced::countDown));
            await(independentAdvanced);
            assertEquals(1L, retainedAdvanced.getCount(), "island advanced before its held member joined");
            finishMember.countDown();
            await(retainedAdvanced);
        } finally {
            finishMember.countDown();
            stopTestPool(pool, retainedAdvanced.getCount() == 0L);
        }
    }

    private static void stopTestPool(RegionWorkerPool pool, boolean completed) {
        if (completed) {
            pool.stop();
            return;
        }
        var teardown = new IllegalStateException("test ended before the retained work could settle");
        pool.publishFatalFailure(teardown);
        try {
            pool.stop();
        } catch (IllegalStateException failure) {
            if (failure != teardown) throw failure;
        }
    }

    @Test
    void steadyReadyBacklogDoesNotStrandRetainedGroupOrTail() {
        var pool = new RegionWorkerPool(1);
        var registered = new CountDownLatch(1);
        var releaseHead = new CountDownLatch(1);
        var retained = new AtomicReference<RegionWorkerPool.RetainedUnit>();
        var groupBacklog = new AtomicInteger();
        var tailBacklog = new AtomicInteger();
        var ordinaryUnitBacklog = new AtomicInteger();
        var tailRan = new CountDownLatch(1);
        pool.start();
        try {
            assertTrue(pool.enqueueUnit(() -> {
                retained.set(pool.retainUnit(() -> {}, failure -> {
                    throw new AssertionError("ordinary traffic blocked an accepted unit", failure);
                }));
                registered.countDown();
                await(releaseHead);
            }));
            await(registered);
            for (int i = 0; i < 64; i++) {
                // NEW regions yield immediately while maintaining FIFO depth.
                RegionWorkerPoolMainOnlyLaneTest.publishReady(pool, new Region(null, i));
            }
            assertTrue(pool.enqueueUnit(() ->
                    ordinaryUnitBacklog.set(RegionWorkerPoolMainOnlyLaneTest.readyCount(pool))));
            // Same autonomous global lane used by grouped island dependencies.
            assertTrue(pool.enqueueGlobal(() -> {
                groupBacklog.set(RegionWorkerPoolMainOnlyLaneTest.readyCount(pool));
                var unit = retained.get();
                assertTrue(unit.enqueue(() -> {
                    tailBacklog.set(RegionWorkerPoolMainOnlyLaneTest.readyCount(pool));
                    unit.close();
                    tailRan.countDown();
                }));
            }));
            releaseHead.countDown();
            await(tailRan);
        } finally {
            releaseHead.countDown();
            pool.stop();
        }
        assertTrue(ordinaryUnitBacklog.get() > 0, "regular unit waited for ready exhaustion");
        assertTrue(groupBacklog.get() > 0, "group prerequisite waited for ready exhaustion");
        assertTrue(tailBacklog.get() > 0, "retained tail waited for ready exhaustion");
    }

    @Test
    void idleCarrierServicesARetainedRecoveryWithoutWaitingForItsIdleFallback() {
        var clock = new AtomicLong();
        var waitingForBarrier = new AtomicBoolean();
        var initialIdle = new CountDownLatch(1);
        var idleAfterTail = new CountDownLatch(1);
        var tailRan = new CountDownLatch(1);
        var recoveredAt = new AtomicLong();
        var pool = new RegionWorkerPool(1, clock::get, (owner, nanos) -> {
            if (waitingForBarrier.get()) {
                clock.addAndGet(nanos); // Advance only by what the real worker asked to park for.
            } else {
                (tailRan.getCount() == 0L ? idleAfterTail : initialIdle).countDown();
                LockSupport.park(owner);
            }
        });
        pool.start();
        try {
            await(initialIdle);
            assertTrue(pool.enqueueUnit(() -> {
                waitingForBarrier.set(true);
                var watchdog = new EntityBarrierWatchdog(1, clock.get());
                var retained = new AtomicReference<RegionWorkerPool.RetainedUnit>();
                retained.set(pool.retainUnit(() -> {
                    long now = clock.get();
                    if (watchdog.observe(1, now, false) == EntityBarrierWatchdog.Action.HEAL) {
                        recoveredAt.set(now);
                        var unit = retained.get();
                        assertTrue(unit.enqueue(() -> {
                            unit.close();
                            waitingForBarrier.set(false);
                            tailRan.countDown();
                        }));
                    }
                }, failure -> {}));
            }));
            await(tailRan);
            await(idleAfterTail);
            assertTrue(recoveredAt.get() < 250_000L,
                    "recovery paid the pool's ordinary idle wait");
        } finally {
            stopTestPool(pool, tailRan.getCount() == 0L);
        }
    }

    @Test
    void oneIdleCarrierKeepsTheDeadlineAndHandsItOffBeforeOrdinaryWork() throws InterruptedException {
        int carriers = 3;
        long shortParkBound = 250_000L;
        var firstIdle = new IdleParkRound(carriers);
        var parkRound = new AtomicReference<>(firstIdle);
        var initialTimer = new CountDownLatch(1);
        var clock = new AtomicLong();
        var handoffs = new LinkedBlockingQueue<Thread>();
        var trackHandoffs = new AtomicBoolean();
        var ordinaryCarrier = new AtomicReference<Thread>();
        var ordinaryEntered = new CountDownLatch(1);
        var releaseOrdinary = new CountDownLatch(1);
        var tailRan = new CountDownLatch(1);
        var pool = new RegionWorkerPool(carriers, clock::get, (owner, nanos) -> {
            Thread worker = Thread.currentThread();
            parkRound.get().record(worker, nanos);
            if (nanos < shortParkBound) {
                initialTimer.countDown();
                if (trackHandoffs.get()) handoffs.add(worker);
            }
            // The test delivers explicit wakes and advances the deadline clock.
            // A carrier using the ordinary fallback cannot serve the timer by accident.
            LockSupport.park(owner);
        });
        pool.start();
        try {
            await(firstIdle.allParked);
            assertTrue(pool.enqueueUnit(() -> {
                var retained = new AtomicReference<RegionWorkerPool.RetainedUnit>();
                retained.set(pool.retainUnit(() -> {
                    var unit = retained.get();
                    assertTrue(unit.enqueue(() -> {
                        unit.close();
                        tailRan.countDown();
                    }));
                }, failure -> {}));
            }));
            await(initialTimer);

            // Re-check every carrier against the same still-future deadline.
            var surveyed = new IdleParkRound(carriers);
            parkRound.set(surveyed);
            pool.wakeAll();
            await(surveyed.allParked);
            var timed = surveyed.requests.entrySet().stream()
                    .filter(request -> request.getValue() < shortParkBound)
                    .map(java.util.Map.Entry::getKey).toList();
            assertEquals(1, timed.size(), "one retained deadline woke the idle pool");

            trackHandoffs.set(true);
            assertTrue(pool.enqueueGlobal(() -> {
                ordinaryCarrier.set(Thread.currentThread());
                ordinaryEntered.countDown();
                await(releaseOrdinary);
            }));
            // enqueueGlobal does not wake carriers. Wake only the current timer
            // so progress on a second carrier requires its deadline handoff.
            LockSupport.unpark(timed.getFirst());
            await(ordinaryEntered);
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            Thread replacement;
            do {
                replacement = handoffs.poll(Math.max(0L, until - System.nanoTime()), TimeUnit.NANOSECONDS);
                assertNotNull(replacement, "ordinary work left the retained deadline unattended");
            } while (replacement == ordinaryCarrier.get());
            clock.addAndGet(shortParkBound);
            LockSupport.unpark(replacement);
            await(tailRan);
        } finally {
            releaseOrdinary.countDown();
            stopTestPool(pool, tailRan.getCount() == 0L);
        }
    }

    private static final class IdleParkRound {
        final CountDownLatch allParked;
        final ConcurrentHashMap<Thread, Long> requests = new ConcurrentHashMap<>();

        IdleParkRound(int carriers) {
            allParked = new CountDownLatch(carriers);
        }

        void record(Thread worker, long nanos) {
            if (requests.putIfAbsent(worker, nanos) == null) allParked.countDown();
        }
    }

    @Test
    void aBlockedRecoveryDoesNotKeepAnotherRetainedIslandFromAdvancing() {
        var pool = new RegionWorkerPool(2);
        var firstPolling = new CountDownLatch(1);
        var releaseFirstPoll = new CountDownLatch(1);
        var firstTail = new CountDownLatch(1);
        var secondTail = new CountDownLatch(1);
        pool.start();
        try {
            assertTrue(pool.enqueueUnit(() -> {
                var retained = new AtomicReference<RegionWorkerPool.RetainedUnit>();
                retained.set(pool.retainUnit(() -> {
                    firstPolling.countDown();
                    await(releaseFirstPoll);
                    var unit = retained.get();
                    assertTrue(unit.enqueue(() -> {
                        unit.close();
                        firstTail.countDown();
                    }));
                }, failure -> {}));
            }));
            await(firstPolling);
            assertTrue(pool.enqueueUnit(() -> {
                var retained = new AtomicReference<RegionWorkerPool.RetainedUnit>();
                retained.set(pool.retainUnit(() -> {
                    var unit = retained.get();
                    assertTrue(unit.enqueue(() -> {
                        unit.close();
                        secondTail.countDown();
                    }));
                }, failure -> {}));
            }));
            await(secondTail);
            assertEquals(1L, firstTail.getCount(), "the blocked recovery has not finished");
            releaseFirstPoll.countDown();
            await(firstTail);
        } finally {
            releaseFirstPoll.countDown();
            stopTestPool(pool, firstTail.getCount() == 0L && secondTail.getCount() == 0L);
        }
    }

    @Test
    void exactTurnWaitsForPreviouslyAdmittedContinuationWithoutDeferringIt() {
        var pool = new RegionWorkerPool(1);
        var afterHead = new CountDownLatch(1);
        var retained = new AtomicReference<RegionWorkerPool.RetainedUnit>();
        var ran = new AtomicBoolean();
        var signalled = new AtomicBoolean();
        pool.start();
        boolean paused = false;
        try {
            assertTrue(pool.enqueueUnit(() -> retained.set(pool.retainUnit(
                    () -> {}, failure -> {}))));
            assertTrue(pool.enqueueGlobal(afterHead::countDown));
            pool.wake(1);
            await(afterHead);
            assertFalse(ran.get());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            pool.pauseExactTurnAndAwait(() -> {
                if (signalled.compareAndSet(false, true)) {
                    var unit = retained.get();
                    assertTrue(unit.enqueue(() -> {
                        ran.set(true);
                        unit.close();
                    }));
                }
                assertTrue(ran.get() || System.nanoTime() - deadline < 0L,
                        "accepted continuation deferred behind the exact cut it owns");
            });
            paused = true;
            assertTrue(ran.get(), "exact Main turn opened before the accepted continuation");
        } finally {
            if (paused) pool.resumeExactTurn();
            if (!signalled.get()) pool.publishFatalFailure(
                    new IllegalStateException("test ended before the dependency could complete"));
            pool.stop();
        }
    }

    @Test
    void failureAbortsDetachedUnitWithoutDependingOnBarrierCompletion() {
        var pool = new RegionWorkerPool(2);
        var headRegistered = new CountDownLatch(1);
        var headExitedBody = new AtomicBoolean();
        var aborted = new AtomicReference<Throwable>();
        var abortCalls = new AtomicInteger();
        var primary = new IllegalStateException("synthetic owner failure");
        pool.start();
        assertTrue(pool.enqueueUnit(() -> {
            pool.retainUnit(() -> {}, failure -> {
                assertTrue(headExitedBody.get());
                abortCalls.incrementAndGet();
                aborted.set(failure);
            });
            headRegistered.countDown();
            headExitedBody.set(true);
        }));
        await(headRegistered);
        assertTrue(pool.enqueueUnit(() -> { throw primary; }));
        assertSame(primary, assertThrows(IllegalStateException.class, pool::stop));
        assertSame(primary, aborted.get());
        assertEquals(1, abortCalls.get());
    }

    @Test
    void aCoordinatorPumpingItsBarrierCannotJoinAStoppableMobTurn() {
        var pool = new RegionWorkerPool(2);
        var pumping = new CountDownLatch(1);
        var first = new CountDownLatch(1);
        var pumped = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        var trespassed = new AtomicBoolean();
        var calls = new AtomicInteger();
        var domain = new EpochDomain();
        var retained = new AtomicReference<Thread>();
        pool.start();
        try {
            assertTrue(pool.enqueueUnit(() -> {
                var worker = (RegionWorkerThread) Thread.currentThread();
                retained.set(worker);
                worker.currentDomain = domain;
                worker.islandDispatchInFlight = true;
                pumping.countDown();
                try {
                    await(first);
                    pool.workBarrierDependenciesOnce(worker);
                    assertSame(domain, worker.currentDomain);
                } finally {
                    worker.currentDomain = null;
                    worker.islandDispatchInFlight = false;
                    pumped.countDown();
                }
            }));
            await(pumping);
            assertTrue(pool.enqueueUnit(() -> {
                try {
                    pool.runMobTurns(32, new MobBatch.Turns() {
                        @Override public void run(int index, java.util.function.Consumer<String> gate) {
                            if (Thread.currentThread() == retained.get()) trespassed.set(true);
                            calls.incrementAndGet();
                            if (index == 0) { first.countDown(); await(pumped); }
                        }
                        @Override public void apply(int index, String reason) {}
                    });
                } finally { done.countDown(); }
            }));
            await(done);
        } finally {
            first.countDown();
            pumped.countDown();
            pool.stop();
        }
        assertEquals(32, calls.get());
        assertFalse(trespassed.get(), "a parked coordinator cannot answer its own island's Main fence");
    }

    @Test
    void pureCalculationJoinsTheEnteredRemoteBodyEvenWhenItsSiblingFails() throws InterruptedException {
        var pool = new RegionWorkerPool(2);
        var remoteEntered = new CountDownLatch(1);
        var releaseRemote = new CountDownLatch(1);
        var localFailed = new CountDownLatch(1);
        var coordinatorReturned = new CountDownLatch(1);
        var remoteExited = new AtomicBoolean();
        var joinedBeforeThrow = new AtomicBoolean();
        var remoteThread = new AtomicReference<Thread>();
        var coordinator = new AtomicReference<Thread>();
        var caught = new AtomicReference<Throwable>();
        var primary = new IllegalStateException("synthetic calculation failure");
        pool.start();
        try {
            assertTrue(pool.enqueueUnit(() -> {
                coordinator.set(Thread.currentThread());
                try {
                    pool.tryRunEntityCalculation(20, 10, (from, to) -> {
                        if (from != 0) {
                            remoteThread.set(Thread.currentThread());
                            remoteEntered.countDown();
                            await(releaseRemote);
                            remoteExited.set(true);
                        } else {
                            await(remoteEntered);
                            localFailed.countDown();
                            throw primary;
                        }
                    });
                } catch (Throwable failure) {
                    joinedBeforeThrow.set(remoteExited.get());
                    caught.set(failure);
                    throw failure;
                } finally {
                    coordinatorReturned.countDown();
                }
            }));
            await(localFailed);
            assertFalse(coordinatorReturned.await(100, TimeUnit.MILLISECONDS),
                    "failure returned despite the controlled remote body still being active");
        } finally {
            releaseRemote.countDown();
            assertSame(primary, assertThrows(IllegalStateException.class, pool::stop));
        }
        await(coordinatorReturned);
        assertTrue(joinedBeforeThrow.get());
        assertTrue(remoteThread.get() != coordinator.get());
        assertSame(primary, caught.get());
    }

    @Test
    void failingCalculationDoesNotRunAnUnenteredPartOnTheOrigin() {
        var pool = new RegionWorkerPool(2);
        var helperOccupied = new CountDownLatch(1);
        var releaseHelper = new CountDownLatch(1);
        var coordinatorReturned = new CountDownLatch(1);
        var ranUnentered = new AtomicBoolean();
        var caught = new AtomicReference<Throwable>();
        var primary = new IllegalStateException("coordinator range failed");
        pool.start();
        try {
            assertTrue(pool.enqueueGlobal(() -> {
                helperOccupied.countDown();
                await(releaseHelper);
            }));
            pool.wake(1);
            await(helperOccupied);
            assertTrue(pool.enqueueUnit(() -> {
                try {
                    pool.tryRunEntityCalculation(20, 10, (from, to) -> {
                        if (from == 0) throw primary;
                        ranUnentered.set(true);
                    });
                } catch (Throwable failure) {
                    caught.set(failure);
                    throw failure;
                } finally {
                    coordinatorReturned.countDown();
                }
            }));
            await(coordinatorReturned);
            assertFalse(ranUnentered.get(), "an unentered partition ran after the batch failed");
            assertSame(primary, caught.get());
        } finally {
            releaseHelper.countDown();
            assertSame(primary, assertThrows(IllegalStateException.class, pool::stop));
        }
        assertFalse(ranUnentered.get(), "failure drain entered queued calculation work");
    }

    @Test
    void aPassReadInPartsCoversEveryIndexOnceUnderTheUnitsClockAndLendsNoClaim() {
        var pool = new RegionWorkerPool(3);
        var domain = new EpochDomain();
        var seen = new AtomicInteger[100];
        java.util.Arrays.setAll(seen, i -> new AtomicInteger());
        var bothInside = new CountDownLatch(2);
        var failure = new AtomicReference<Throwable>();
        var done = new CountDownLatch(1);
        pool.start();
        try {
            assertTrue(pool.enqueueUnit(() -> {
                try {
                    var origin = (RegionWorkerThread) Thread.currentThread();
                    origin.currentDomain = domain;
                    assertTrue(origin.tryReadInParts(seen.length, 7, (from, to) -> {
                        var worker = (RegionWorkerThread) Thread.currentThread();
                        assertSame(domain, worker.currentDomain);
                        assertTrue(worker.islandDispatchInFlight);
                        bothInside.countDown();
                        await(bothInside);
                        for (int i = from; i < to; i++) seen[i].incrementAndGet();
                    }));
                    assertSame(domain, origin.currentDomain);
                    assertFalse(origin.islandDispatchInFlight);
                    assertFalse(origin.tryReadInParts(20, 7, (from, to) -> {}), "too little for two workers");
                } catch (Throwable thrown) {
                    failure.set(thrown);
                } finally {
                    ((RegionWorkerThread) Thread.currentThread()).currentDomain = null;
                    done.countDown();
                }
            }));
            await(done);
        } finally {
            pool.stop();
        }
        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        for (var count : seen) assertEquals(1, count.get());
    }

    private static void await(CountDownLatch signal) {
        try {
            assertTrue(signal.await(3, TimeUnit.SECONDS), "worker checkpoint did not arrive");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
