package com.axalotl.fabrolia.common.regions.crowd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

import static com.axalotl.fabrolia.common.regions.crowd.ContactPlanTest.build;
import static com.axalotl.fabrolia.common.regions.crowd.ContactPlanTest.touch;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 35, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CrowdWindowTest {
    @Test
    void smallWindowsStartQueuedRootsBeforeNewlyReadySuccessors() {
        CrowdWindow window = new CrowdWindow();
        List<Integer> order = new ArrayList<>();
        window.open(plan(0, 8, 0, 0), order::add);
        try (window) {
            window.drainAsCoordinator();
        }
        assertEquals(List.of(0, 1, 2, 3), order);
    }

    @Test
    void smallWindowReleasesBothBranchesInEncounterOrderAfterADenseOpening() {
        CrowdWindow window = new CrowdWindow();
        ContactPlan plan = plan(new int[128]);
        drain(window, plan);
        build(plan, new int[]{0, -2, 2}, new int[3]);
        assertEquals(List.of(0, 2, 1), drain(window, plan));
    }

    @Test
    void reopeningAdaptsToAChainAndToParallelWorkHiddenBehindOneRoot() throws Exception {
        CrowdWindow window = new CrowdWindow();
        List<Integer> order = new ArrayList<>();
        window.open(plan(new int[64]), order::add);
        try (window) {
            assertEquals(0, window.helperLimit());
            window.drainAsCoordinator();
        }
        assertEquals(64, order.size());

        // The two branches depend on the middle cell but have no order relative to each other.
        CountDownLatch branches = new CountDownLatch(2);
        AtomicIntegerArray completed = new AtomicIntegerArray(8);
        long generation = window.open(plan(0, -2, 2, -2, 2, -2, 2, 0), node -> {
            if (node == 1 || node == 2) {
                assertEquals(1, completed.get(0));
                branches.countDown();
                await(branches);
            } else if (node > 2) {
                assertEquals(1, completed.get(node - 2));
                if (node == 7) assertEquals(1, completed.get(6));
            }
            completed.incrementAndGet(node);
        });
        Task helper;
        try (window) {
            assertTrue(window.helperLimit() > 0, "a single ready root must not disable later parallelism");
            helper = start(() -> window.helpUntilClosed(generation));
            window.drainAsCoordinator();
        }
        helper.finish();
        for (int i = 0; i < completed.length(); i++) assertEquals(1, completed.get(i));
    }

    @Test
    void largerWindowsPrioritizeDepthAndKeepReadyTiesInFifoOrder() {
        int[] x = new int[64];
        for (int node = 0; node < x.length; node++) x[node] = node * 8;
        x[61] = x[63] = x[1];
        x[62] = x[2];

        CrowdWindow window = new CrowdWindow();
        ContactPlan plan = plan(x);
        List<Integer> order = new ArrayList<>();
        // A close may discard nonempty queues. Reopening must start with fresh buckets.
        window.open(plan, order::add);
        window.close();
        window.open(plan, order::add);
        try (window) {
            window.drainAsCoordinator();
        }

        List<Integer> expected = new ArrayList<>(List.of(1, 2, 61, 0));
        for (int node = 3; node <= 60; node++) expected.add(node);
        expected.addAll(List.of(62, 63));
        assertEquals(expected, order);
    }

    @Test
    void nearbyReadyWorkCannotKeepBypassingTheFifoHead() {
        CrowdWindow window = new CrowdWindow();
        ContactPlan plan = nearbyRoots(64, true);

        List<Integer> order = drain(window, plan);
        assertEquals(List.of(0, 2, 3, 4, 1), order.subList(0, 5));
        assertEquals(IntStream.range(5, plan.size()).boxed().toList(), order.subList(5, order.size()));
    }

    @Test
    void invalidationKeepsBypassedNodesAndReopeningRestoresLocality() {
        CrowdWindow window = new CrowdWindow();
        ContactPlan plan = nearbyRoots(64, true);
        List<Integer> order = new ArrayList<>();
        window.open(plan, node -> {
            order.add(node);
            if (node == 4) window.invalidateOnCoordinator(node, () -> order.add(-1));
        });
        try (window) {
            window.drainAsCoordinator();
        }
        assertEquals(List.of(0, 2, 3, 4, -1, 1), order.subList(0, 6));
        assertEquals(IntStream.range(5, plan.size()).boxed().toList(), order.subList(6, order.size()));
        assertEquals(List.of(0, 2, 3, 4, 1), drain(window, plan).subList(0, 5));
    }

    @Test
    void prefersNearbyTopDepthRootsButNotTheirReadyLowerDepthSuccessors() {
        ContactPlan plan = spatialPlan(64, true,
                -0.5, -0.5, -0.5, 80, 5.5, 5.5,
                -0.5, -0.5, -0.5, 80, 5.5, 5.5);

        List<Integer> expected = new ArrayList<>(List.of(0, 2, 1));
        IntStream.range(6, plan.size()).forEach(expected::add);
        expected.addAll(List.of(3, 5, 4));
        assertEquals(expected, drain(new CrowdWindow(), plan));
    }

    @Test
    void doesNotLookPastTheBoundedReadyPrefixForNearbyWork() {
        ContactPlan plan = spatialPlan(64, true,
                -0.5, -0.5, 32, 80, 64, 80, 96, 80, 128, 80, 160, 80, 192, 80, 224, 80, 256, 80, 5.5, 5.5);
        assertEquals(IntStream.range(0, plan.size()).boxed().toList(), drain(new CrowdWindow(), plan));
    }

    @Test
    void keepsFifoForCellOnlySmallAndReadyScarcePlans() {
        ContactPlan narrow = new ContactPlan();
        narrow.reset(66);
        // Three equal-depth independent chains, each publishing only one more body.
        for (int node = 0; node < narrow.size(); node++) {
            narrow.nodeAt(node, switch (node % 3) {
                case 0 -> -0.5;
                case 1 -> 80.0;
                default -> 5.5;
            }, -0.5);
        }
        narrow.seal();

        CrowdWindow window = new CrowdWindow();
        for (ContactPlan plan : List.of(nearbyRoots(64, false), nearbyRoots(63, true), narrow)) {
            assertEquals(IntStream.range(0, plan.size()).boxed().toList(), drain(window, plan));
        }
    }

    @Test
    void aYieldingHelperDoesNotPassItsLocalityToTheCoordinator() throws Exception {
        CrowdWindow window = new CrowdWindow();
        ContactPlan plan = nearbyRoots(64, true);
        List<Integer> order = new ArrayList<>();
        long generation = window.open(plan, order::add);
        try (window) {
            start(() -> window.helpUntilClosed(generation, () -> !order.isEmpty())).finish();
            assertEquals(List.of(0), order);
            window.drainAsCoordinator();
        }
        // The coordinator starts at 1, not at the nearby candidate for the helper's node 0.
        assertEquals(List.of(0, 1, 2), order.subList(0, 3));
        assertEquals(IntStream.range(0, plan.size()).boxed().toList(), order.stream().sorted().toList());
    }

    @Test
    void handlesDepthBeyondTheReadyBitmapWithoutLosingOrReorderingContactNodes() {
        int[] x = new int[4100];
        x[0] = 8;
        CrowdWindow window = new CrowdWindow();
        List<Integer> order = new ArrayList<>();
        window.open(plan(x), order::add);
        try (window) {
            window.drainAsCoordinator();
        }

        assertEquals(x.length, order.size());
        assertEquals(1, order.getFirst());
        assertTrue(order.remove(Integer.valueOf(0)));
        for (int i = 0; i < order.size(); i++) assertEquals(i + 1, order.get(i));
    }
    @Test
    void runsEveryNodeExactlyOnceAndPublishesContactPredecessorsWithOneToSixteenThreads() throws Exception {
        Random random = new Random(4485);
        int count = 128;
        for (int threads = 1; threads <= 16; threads++) {
            for (int layout = 0; layout < 4; layout++) {
                int[] x = new int[count];
                int[] z = new int[count];
                for (int i = 0; i < count; i++) {
                    x[i] = switch (layout) {
                        case 0 -> random.nextInt(33) - 16;
                        case 1 -> i % 16 - 8;
                        case 2 -> -1;
                        default -> i * 4 - count;
                    };
                    z[i] = switch (layout) {
                        case 0 -> random.nextInt(33) - 16;
                        case 1 -> i / 16 - 4;
                        case 2 -> -1;
                        default -> 0;
                    };
                }
                for (int radius = 1; radius <= 2; radius++) {
                    assertContactExecution(x, z, radius, threads, layout == 3);
                }
            }
        }
    }

    @Test
    void ordersSharedWriteFootprintsAcrossCellBoundaries() throws Exception {
        // Block positions on both sides of zero; some pairs need radius two despite being only 4 blocks apart.
        int[] block = {-4, 0, 4, -1, 3, -3, 1, 5, 2};
        int[] x = Arrays.stream(block).map(value -> Math.floorDiv(value, ContactPlan.CELL_BLOCKS)).toArray();
        int[] z = new int[x.length];
        for (int i = 0; i < x.length; i++) {
            for (int j = i + 1; j < x.length; j++) {
                if (Math.abs(block[i] - block[j]) <= 4) assertTrue(touch(x, z, i, j, 2));
                if (Math.abs(x[i] - x[j]) == 2) {
                    int shared = (x[i] + x[j]) >> 1;
                    assertEquals(1, Math.abs(x[i] - shared));
                    assertEquals(1, Math.abs(x[j] - shared));
                }
            }
        }
        assertContactExecution(x, z, 2, 4, false);
    }

    @Test
    void servesSimultaneousExclusivesInNodeOrderBeforeStartingANewlyReadySuccessor() throws Exception {
        CrowdWindow window = new CrowdWindow();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch thirdEntered = new CountDownLatch(1);
        CountDownLatch drain = new CountDownLatch(1);
        CountDownLatch opened = new CountDownLatch(1);
        AtomicLong generation = new AtomicLong();
        AtomicReference<Thread> first = new AtomicReference<>();
        AtomicReference<Thread> second = new AtomicReference<>();
        AtomicReference<Thread> coordinator = new AtomicReference<>();
        List<Integer> order = new ArrayList<>();
        Task driver = start(() -> {
            coordinator.set(Thread.currentThread());
            generation.set(window.open(plan(0, 8, 16, 16), node -> {
                if (node == 0) {
                    first.set(Thread.currentThread());
                    firstStarted.countDown();
                    await(secondStarted);
                    awaitPark(window, second.get());
                    window.exclusive(node, () -> {
                        assertEquals(List.of(), order);
                        assertTrue(window.inExclusive(node));
                        assertFalse(window.inExclusive(1));
                        window.exclusive(node, () -> order.add(0));
                        window.runOnCoordinator(node, () -> {
                            assertSame(coordinator.get(), Thread.currentThread());
                            assertTrue(window.inExclusive(node));
                            window.exclusive(node, () -> order.add(1));
                        });
                        assertEquals(List.of(0, 1), order);
                    });
                    assertFalse(window.inExclusive(node));
                    assertEquals(List.of(0, 1, 2), order);
                } else if (node == 1) {
                    second.set(Thread.currentThread());
                    secondStarted.countDown();
                    // All three roots must be active before either requester
                    // closes admission. Otherwise the stop may precede root 2.
                    await(thirdEntered);
                    window.runOnCoordinator(node, () -> {
                        assertSame(coordinator.get(), Thread.currentThread());
                        assertEquals(List.of(0, 1), order);
                        order.add(2);
                    });
                    assertEquals(List.of(0, 1, 2), order);
                } else if (node == 2) {
                    thirdEntered.countDown();
                    awaitPark(window, first.get());
                    assertEquals(List.of(), order);
                } else {
                    assertEquals(List.of(0, 1, 2), order);
                }
            }));
            opened.countDown();
            try (window) {
                await(drain);
                window.drainAsCoordinator();
            }
        });
        await(opened);
        Task helperA = start(() -> window.helpUntilClosed(generation.get()));
        await(firstStarted);
        Task helperB = start(() -> window.helpUntilClosed(generation.get()));
        await(secondStarted);
        drain.countDown();
        driver.finish();
        helperA.finish();
        helperB.finish();
        assertEquals(1, window.exclusiveStops());
        assertTrue(window.nanosStopped() > 0);
        assertTrue(window.helperBodies() >= 2);
    }

    @Test
    void escapeQuiescesEnteredBodiesAndRunsTheUnstartedSuffixInIndexOrder() throws Exception {
        CrowdWindow window = new CrowdWindow();
        Thread coordinator = Thread.currentThread();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch otherStarted = new CountDownLatch(1);
        CountDownLatch escapeStarted = new CountDownLatch(1);
        CountDownLatch requestOther = new CountDownLatch(1);
        CountDownLatch requestEscape = new CountDownLatch(1);
        int[] x = new int[64];
        for (int i = 0; i < x.length; i++) x[i] = i * 8;
        // Deeper roots 1, 3 and 5 enter first, leaving earlier holes in the cut.
        x[61] = x[1];
        x[62] = x[3];
        x[63] = x[5];
        List<String> effects = new ArrayList<>();
        int[] published = {0};
        long generation = window.open(plan(x), node -> {
            switch (node) {
                case 1 -> {
                    firstStarted.countDown();
                    await(releaseFirst);
                    published[0] = 1;
                }
                case 3 -> {
                    otherStarted.countDown();
                    await(requestOther);
                    window.runOnCoordinator(node, () -> {
                        assertSame(coordinator, Thread.currentThread());
                        effects.add("other effect");
                    });
                    effects.add("other tail");
                }
                case 5 -> {
                    escapeStarted.countDown();
                    await(requestEscape);
                    window.invalidateOnCoordinator(node, () -> {
                        assertEquals(1, published[0]);
                        assertSame(coordinator, Thread.currentThread());
                        assertTrue(window.inExclusive(node));
                        effects.add("escape effect");
                    });
                    window.runOnCoordinator(node, () -> effects.add("escape tail"));
                }
                default -> {
                    assertSame(coordinator, Thread.currentThread());
                    effects.add(Integer.toString(node));
                }
            }
        });
        Task first = start(() -> window.helpUntilClosed(generation));
        Task other;
        Task escape;
        try (window) {
            try {
                await(firstStarted);
                other = start(() -> window.helpUntilClosed(generation));
                await(otherStarted);
                escape = start(() -> window.helpUntilClosed(generation));
                await(escapeStarted);
                requestOther.countDown();
                awaitPark(window, other.thread());
                // A normal stop does not admit another helper while waiting on active bodies.
                start(() -> window.helpUntilClosed(generation)).finish();
                requestEscape.countDown();
                awaitPark(window, escape.thread());
                start(() -> window.helpUntilClosed(generation)).finish();
            } finally {
                requestOther.countDown();
                requestEscape.countDown();
                releaseFirst.countDown();
            }
            window.drainAsCoordinator();
        }
        first.finish();
        other.finish();
        escape.finish();
        List<String> expected = new ArrayList<>(List.of("escape effect", "escape tail", "other effect", "other tail"));
        for (int i = 0; i < x.length; i++) {
            if (i != 1 && i != 3 && i != 5) expected.add(Integer.toString(i));
        }
        assertEquals(expected, effects);
        assertEquals(3, window.helperBodies());

        // This window is reusable; a completed fallback must not freeze later openings.
        List<Integer> reopened = new ArrayList<>();
        window.open(plan(0, 8, 0), reopened::add);
        try (window) {
            window.drainAsCoordinator();
        }
        assertEquals(List.of(0, 1, 2), reopened);
    }

    @Test
    void escapeInsideAHelperExclusiveKeepsTheCoordinatorAvailableWhileItsOwnBodyWaits() throws Exception {
        CrowdWindow window = new CrowdWindow();
        Thread coordinator = Thread.currentThread();
        CountDownLatch helperStarted = new CountDownLatch(1);
        CountDownLatch coordinatorStarted = new CountDownLatch(1);
        List<String> effects = new ArrayList<>();
        long generation = window.open(plan(0, 8, 16, 0), node -> {
            switch (node) {
                case 0 -> {
                    helperStarted.countDown();
                    await(coordinatorStarted);
                    awaitPark(window, coordinator);
                    window.exclusive(node, () -> {
                        window.invalidateOnCoordinator(node, () -> {
                            assertSame(coordinator, Thread.currentThread());
                            window.invalidateOnCoordinator(node, () -> effects.add("nested escape"));
                        });
                        assertTrue(window.inExclusive(node));
                        effects.add("helper exclusive");
                    });
                    window.runOnCoordinator(node, () -> effects.add("helper tail"));
                }
                case 1 -> {
                    coordinatorStarted.countDown();
                    window.exclusive(node, () -> effects.add("coordinator effect"));
                    effects.add("coordinator tail");
                }
                default -> effects.add(Integer.toString(node));
            }
        });
        Task helper = start(() -> window.helpUntilClosed(generation));
        try (window) {
            await(helperStarted);
            window.drainAsCoordinator();
        }
        helper.finish();
        assertEquals(List.of("nested escape", "helper exclusive", "helper tail",
                "coordinator effect", "coordinator tail", "2", "3"), effects);
    }

    @Test
    void coordinatorServesAHopWhileItIsWaitingForItsOwnExclusive() throws Exception {
        CrowdWindow window = new CrowdWindow();
        Thread coordinator = Thread.currentThread();
        CountDownLatch helperStarted = new CountDownLatch(1);
        CountDownLatch coordinatorStarted = new CountDownLatch(1);
        List<Integer> order = new ArrayList<>();
        long generation = window.open(plan(0, 8), node -> {
            if (node == 0) {
                helperStarted.countDown();
                await(coordinatorStarted);
                awaitPark(window, coordinator);
                window.runOnCoordinator(node, () -> {
                    assertSame(coordinator, Thread.currentThread());
                    order.add(node);
                });
                assertEquals(List.of(0, 1), order);
            } else {
                coordinatorStarted.countDown();
                window.exclusive(node, () -> order.add(node));
            }
        });
        Task helper = start(() -> window.helpUntilClosed(generation));
        try (window) {
            await(helperStarted);
            window.drainAsCoordinator();
        }
        helper.finish();
        assertEquals(List.of(0, 1), order);
        assertEquals(1, window.exclusiveStops());
    }

    @Test
    void lateAndStaleHelpersDoNotParticipateInAReopenedWindow() throws Exception {
        CrowdWindow window = new CrowdWindow();
        List<Integer> order = new ArrayList<>();
        ContactPlan plan = plan(0, 0, 8);
        long old = window.open(plan, order::add);
        try (window) {
            window.drainAsCoordinator();
        }
        start(() -> window.helpUntilClosed(old)).finish();
        start(window::helpUntilClosed).finish();
        assertEquals(3, order.size());
        assertEquals(1, order.stream().filter(node -> node == 2).count());
        assertTrue(order.indexOf(0) >= 0 && order.indexOf(0) < order.indexOf(1));
        order.clear();
        Thread coordinator = Thread.currentThread();
        window.open(plan, node -> {
            assertSame(coordinator, Thread.currentThread());
            order.add(node);
        });
        try (window) {
            start(() -> window.helpUntilClosed(old)).finish();
            window.drainAsCoordinator();
        }
        assertEquals(3, order.size());
        assertEquals(1, order.stream().filter(node -> node == 2).count());
        assertTrue(order.indexOf(0) >= 0 && order.indexOf(0) < order.indexOf(1));
        assertEquals(0, window.helperBodies());
    }

    @Test
    void closeWaitsForAnEnteredHelperAndRejectsNewBodies() throws Exception {
        CrowdWindow window = new CrowdWindow();
        CountDownLatch opened = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch hold = new CountDownLatch(1);
        CountDownLatch leftBody = new CountDownLatch(1);
        AtomicLong generation = new AtomicLong();
        Task driver = start(() -> {
            generation.set(window.open(plan(0, 8), node -> {
                assertEquals(0, node);
                entered.countDown();
                await(hold);
                leftBody.countDown();
            }));
            opened.countDown();
            await(entered);
            window.close();
            assertEquals(0, leftBody.getCount());
        });
        await(opened);
        Task helper = start(() -> window.helpUntilClosed(generation.get()));
        try {
            await(entered);
            awaitPark(window, driver.thread());
            start(() -> window.helpUntilClosed(generation.get())).finish();
        } finally {
            hold.countDown();
        }
        driver.finish();
        helper.finish();
        assertEquals(1, window.helperBodies());
    }

    @Test
    void failureStopsAdmissionAndCloseJoinsBeforeReportingSuppressedFailures() throws Exception {
        CrowdWindow window = new CrowdWindow();
        RuntimeException first = new RuntimeException("primary");
        RuntimeException second = new RuntimeException("secondary");
        CountDownLatch helperStarted = new CountDownLatch(1);
        CountDownLatch secondMayFail = new CountDownLatch(1);
        long generation = window.open(plan(0, 8, 8), node -> {
            if (node == 0) {
                helperStarted.countDown();
                await(secondMayFail);
                throw second;
            }
            if (node == 1) throw first;
            fail("successor started after failure");
        });
        Task helper = start(() -> window.helpUntilClosed(generation));
        await(helperStarted);
        try {
            window.drainAsCoordinator();
        } finally {
            secondMayFail.countDown();
        }
        assertSame(first, assertThrows(RuntimeException.class, window::close));
        helper.finish();
        assertArrayEquals(new Throwable[]{second}, first.getSuppressed());
    }

    @Test
    void exclusiveFailureReachesCallerAndPreventsItsSuccessor() {
        CrowdWindow window = new CrowdWindow();
        AssertionError failure = new AssertionError("exclusive failure");
        window.open(plan(0, 0), node -> {
            assertEquals(0, node);
            assertSame(failure, assertThrows(AssertionError.class, () -> window.exclusive(node, () -> {
                throw failure;
            })));
        });
        window.drainAsCoordinator();
        assertSame(failure, assertThrows(AssertionError.class, window::close));
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(1, window.exclusiveStops());
    }

    @Test
    void earlierWaiterDoesNotResumeAfterALaterExclusiveFails() throws Exception {
        CrowdWindow window = new CrowdWindow();
        var bothStarted = new CountDownLatch(2);
        var firstServed = new AtomicBoolean();
        var resumed = new AtomicBoolean();
        var error = new IllegalArgumentException("second request");
        long generation = window.open(plan(0, 8), node -> {
            bothStarted.countDown();
            await(bothStarted);
            if (node == 0) {
                window.exclusive(node, () -> firstServed.set(true));
                resumed.set(true);
            } else {
                window.exclusive(node, () -> { throw error; });
            }
        });
        var peer = start(() -> window.helpUntilClosed(generation));
        window.drainAsCoordinator();
        assertSame(error, assertThrows(IllegalArgumentException.class, window::close));
        peer.finish();
        assertTrue(firstServed.get());
        assertFalse(resumed.get());
    }

    @Test
    void idleCoordinatorRoutesFailureToTheHelperBeforeClosing() throws Exception {
        CrowdWindow window = new CrowdWindow();
        Thread coordinator = Thread.currentThread();
        RuntimeException failure = new RuntimeException("routed failure");
        CountDownLatch helperStarted = new CountDownLatch(1);
        AtomicReference<Throwable> reported = new AtomicReference<>();
        long generation = window.open(plan(0, 0), node -> {
            assertEquals(0, node);
            helperStarted.countDown();
            awaitPark(window, coordinator);
            reported.set(assertThrows(RuntimeException.class, () -> window.runOnCoordinator(node, () -> {
                assertSame(coordinator, Thread.currentThread());
                throw failure;
            })));
        });
        Task helper = start(() -> window.helpUntilClosed(generation));
        await(helperStarted);
        window.drainAsCoordinator();
        assertSame(failure, assertThrows(RuntimeException.class, window::close));
        helper.finish();
        assertSame(failure, reported.get());
    }

    @Test
    void interruptDoesNotAbandonAWaitingExclusiveOrClearTheFlag() throws Exception {
        CrowdWindow window = new CrowdWindow();
        CountDownLatch helperStarted = new CountDownLatch(1);
        CountDownLatch coordinatorStarted = new CountDownLatch(1);
        AtomicReference<Thread> helping = new AtomicReference<>();
        CountDownLatch exclusiveRan = new CountDownLatch(1);
        long generation = window.open(plan(0, 8), node -> {
            if (node == 0) {
                helping.set(Thread.currentThread());
                helperStarted.countDown();
                await(coordinatorStarted);
                window.exclusive(node, () -> {
                    assertTrue(Thread.currentThread().isInterrupted());
                    exclusiveRan.countDown();
                });
            } else {
                coordinatorStarted.countDown();
                Thread helper = helping.get();
                awaitPark(window, helper);
                helper.interrupt();
            }
        });
        Task helper = start(() -> window.helpUntilClosed(generation));
        try (window) {
            await(helperStarted);
            window.drainAsCoordinator();
        }
        helper.finish();
        assertEquals(0, exclusiveRan.getCount());
    }

    @Test
    void aDirectMonitorCycleFailsWithoutRunningTheExclusive() throws Exception {
        CrowdWindow window = new CrowdWindow();
        Object monitor = new Object();
        CountDownLatch opened = new CountDownLatch(1);
        CountDownLatch holderStarted = new CountDownLatch(1);
        CountDownLatch peerApproached = new CountDownLatch(1);
        AtomicLong generation = new AtomicLong();
        AtomicBoolean exclusiveRan = new AtomicBoolean();
        AtomicBoolean peerAcquired = new AtomicBoolean();
        Task driver = start(() -> {
            generation.set(window.open(plan(0, 8), node -> {
                if (node == 0) {
                    synchronized (monitor) {
                        holderStarted.countDown();
                        await(peerApproached);
                        window.exclusive(node, () -> exclusiveRan.set(true));
                    }
                } else {
                    peerApproached.countDown();
                    synchronized (monitor) {
                        peerAcquired.set(true);
                    }
                }
            }));
            opened.countDown();
            await(holderStarted);
            window.drainAsCoordinator();
            IllegalStateException failure = assertThrows(IllegalStateException.class, window::close);
            assertTrue(failure.getMessage().contains("node 0 entered a safepoint holding"));
            assertTrue(failure.getMessage().contains("node 1 needs that monitor"));
        });
        await(opened);
        Task helper = start(() -> window.helpUntilClosed(generation.get()));
        driver.finish();
        helper.finish();
        assertFalse(exclusiveRan.get());
        assertTrue(peerAcquired.get());
        assertEquals(0, window.exclusiveStops());
    }

    @Test
    void helperYieldCompletesTheLastBodyBeforeHandingOffItsSuccessor() throws Exception {
        CrowdWindow window = new CrowdWindow();
        Thread coordinator = Thread.currentThread();
        AtomicBoolean yield = new AtomicBoolean();
        int[] seen = {0};
        long generation = window.open(plan(0, 0), node -> {
            assertEquals(node, seen[0]++);
            if (node == 0) {
                assertNotSame(coordinator, Thread.currentThread());
                yield.set(true);
            } else {
                assertSame(coordinator, Thread.currentThread());
            }
        });
        try (window) {
            start(() -> window.helpUntilClosed(generation, yield::get)).finish();
            window.drainAsCoordinator();
        }
        assertEquals(2, seen[0]);
        assertEquals(1, window.helperBodies());
    }

    @Test
    void twoHundredThousandReopensWithRacingHelpersMakeProgress() throws Exception {
        CrowdWindow window = new CrowdWindow();
        ContactPlan plan = new ContactPlan();
        AtomicLong published = new AtomicLong();
        AtomicIntegerArray calls = new AtomicIntegerArray(12);
        IntConsumer body = node -> assertEquals(0, calls.getAndIncrement(node));
        Runnable help = () -> {
            long seen = 0;
            for (;;) {
                long next = published.get();
                if (next < 0) return;
                if (next != seen) {
                    window.helpUntilClosed(next);
                    seen = next;
                } else {
                    Thread.onSpinWait();
                }
            }
        };
        Task one = start(help);
        Task two = start(help);
        Random random = new Random(1841);
        int helped = 0;
        try {
            for (int round = 0; round < 200_000; round++) {
                int size = random.nextInt(13);
                plan.reset(size);
                for (int node = 0; node < size; node++) {
                    calls.set(node, 0);
                    plan.node(node, random.nextInt(9) - 4, random.nextInt(9) - 4);
                }
                plan.seal();
                published.set(window.open(plan, body));
                try (window) {
                    window.drainAsCoordinator();
                }
                helped += window.helperBodies();
                for (int node = 0; node < size; node++) assertEquals(1, calls.get(node));
                if (Thread.currentThread().isInterrupted()) fail("test deadline reached");
            }
        } finally {
            published.set(-1);
        }
        one.finish();
        two.finish();
        assertTrue(helped > 0);
    }

    private static void assertContactExecution(int[] x, int[] z, int radius, int threads, boolean independent) throws Exception {
        Thread coordinator = Thread.currentThread();
        CrowdWindow window = new CrowdWindow();
        AtomicIntegerArray state = new AtomicIntegerArray(x.length);
        int[] published = new int[x.length];
        CountDownLatch helping = new CountDownLatch(1);
        CountDownLatch simultaneous = new CountDownLatch(threads);
        long generation = window.open(build(new ContactPlan(radius), x, z), node -> {
            assertTrue(state.compareAndSet(node, 0, 1), "node ran more than once");
            if (Thread.currentThread() != coordinator) helping.countDown();
            if (independent && node < threads) {
                simultaneous.countDown();
                await(simultaneous);
            }
            for (int from = 0; from < node; from++) {
                if (touch(x, z, from, node, radius)) {
                    assertEquals(from + 1, published[from], "contact predecessor not published");
                    assertEquals(2, state.get(from), "contact predecessor still active");
                }
            }
            if ((node & 7) == 0) Thread.yield();
            published[node] = node + 1;
            state.set(node, 2);
        });
        List<Task> helpers = new ArrayList<>();
        try (window) {
            for (int i = 1; i < threads; i++) helpers.add(start(() -> window.helpUntilClosed(generation)));
            if (threads > 1) await(helping);
            window.drainAsCoordinator();
        }
        for (Task helper : helpers) helper.finish();
        for (int node = 0; node < x.length; node++) assertEquals(2, state.get(node));
    }

    private static ContactPlan plan(int... x) {
        return build(new ContactPlan(), x, new int[x.length]);
    }

    private static ContactPlan nearbyRoots(int size, boolean positions) {
        // Node 1 is far in Z alone; 2 through 5 form a run of nearby non-contacting roots.
        return spatialPlan(size, positions,
                -0.5, -0.5, -0.5, 80, 5.5, 5.5, 11.5, -0.5, 17.5, 5.5, 23.5, -0.5);
    }

    private static ContactPlan spatialPlan(int size, boolean positions, double... xz) {
        ContactPlan plan = new ContactPlan();
        plan.reset(size);
        for (int node = 0; node < size; node++) {
            double x = node < xz.length / 2 ? xz[2 * node] : 128.0 + 32.0 * node;
            double z = node < xz.length / 2 ? xz[2 * node + 1] : -128.0;
            if (positions) plan.nodeAt(node, x, z);
            else plan.node(node, (int) Math.floor(x / ContactPlan.CELL_BLOCKS),
                    (int) Math.floor(z / ContactPlan.CELL_BLOCKS));
        }
        plan.seal();
        return plan;
    }

    private static List<Integer> drain(CrowdWindow window, ContactPlan plan) {
        List<Integer> order = new ArrayList<>();
        window.open(plan, order::add);
        try (window) {
            window.drainAsCoordinator();
        }
        return order;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "checkpoint not reached");
        } catch (InterruptedException cause) {
            Thread.currentThread().interrupt();
            throw new AssertionError(cause);
        }
    }

    private static void awaitPark(CrowdWindow window, Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (LockSupport.getBlocker(thread) != window) {
            if (System.nanoTime() - deadline >= 0) fail("window wait not reached by " + thread);
            Thread.onSpinWait();
        }
    }

    private static Task start(Runnable body) {
        FutureTask<Void> result = new FutureTask<>(body, null);
        return new Task(Thread.ofPlatform().daemon().start(result), result);
    }

    private record Task(Thread thread, FutureTask<Void> result) {
        void finish() throws Exception {
            result.get(10, TimeUnit.SECONDS);
        }
    }
}
