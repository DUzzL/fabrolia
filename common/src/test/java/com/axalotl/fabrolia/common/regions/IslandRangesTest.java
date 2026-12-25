package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class IslandRangesTest {

    @Test
    void sharedPassPublishesTheSerialSequenceAcrossMixedItems() {
        var items = new Items(-1, null, true);
        assertNull(run(items, 4096));

        assertEquals(serialSequence(4096), items.sent);
        assertTrue(items.threads.size() > 1, "a helper took a range");
        assertEquals(Set.of(items.coordinator), items.principals, "helpers act for the coordinator");
    }

    @Test
    void aFailedCapturePublishesEverythingAheadOfItAndNothingBehind() {
        var failure = new IllegalStateException("synthetic sendChanges failure");
        var items = new Items(3000, failure, false);
        assertSame(failure, run(items, 4096));

        List<String> expected = serialSequence(3000);
        expected.add("3000/partial");
        assertEquals(expected, items.sent);
    }

    @Test
    void aSmallPassStaysOnItsCoordinator() {
        var items = new Items(-1, null, false);
        int count = IslandRanges.MIN_ITEMS - 1;
        assertNull(run(items, count));

        assertEquals(serialSequence(count), items.sent);
        assertEquals(Set.of(items.coordinator), items.threads);
    }

    private static boolean coordinatorOnly(int index) {
        return index % 7 == 3;
    }

    /** What a plain loop over the items sends. */
    private static List<String> serialSequence(int count) {
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            if (coordinatorOnly(i)) expected.add(i + "/serial");
            else for (int k = 0; k < i % 3; k++) expected.add(i + "/" + k);
        }
        return expected;
    }

    private static final class Items implements IslandRanges.Ordered.Items<Object> {
        final List<String> sent = new ArrayList<>();
        final Set<Thread> threads = ConcurrentHashMap.newKeySet();
        final Set<Thread> principals = ConcurrentHashMap.newKeySet();
        private final CountDownLatch helped = new CountDownLatch(1);
        private final int failAt;
        private final RuntimeException failure;
        private final boolean awaitHelper;
        volatile Thread coordinator;

        Items(int failAt, RuntimeException failure, boolean awaitHelper) {
            this.failAt = failAt;
            this.failure = failure;
            this.awaitHelper = awaitHelper;
        }

        @Override
        public Object newRange() {
            return this;
        }

        @Override
        public boolean capture(int index, Object range, ArrayList<Object> journal) {
            Thread thread = Thread.currentThread();
            threads.add(thread);
            principals.add(RegionWorkerThread.currentPrincipal());
            if (thread != coordinator) helped.countDown();
            // The coordinator always runs the first range: hold it until a helper has one.
            if (index == 0 && awaitHelper) await(helped);
            if (coordinatorOnly(index)) return false;
            if (index == failAt) {
                journal.add(index + "/partial");
                throw failure;
            }
            for (int k = 0; k < index % 3; k++) journal.add(index + "/" + k);
            return true;
        }

        @Override
        public void publish(int index, ArrayList<Object> journal, int from, int to, boolean complete) {
            assertSame(coordinator, Thread.currentThread());
            for (int i = from; i < to; i++) sent.add((String) journal.get(i));
        }

        @Override
        public void serial(int index) {
            assertSame(coordinator, Thread.currentThread());
            sent.add(index + "/serial");
        }
    }

    private static Throwable run(Items items, int count) {
        return onCoordinator(worker -> {
            items.coordinator = worker;
            new IslandRanges.Ordered().run(worker, count, IslandRanges.GRAIN, items);
        });
    }

    /** Runs {@code body} as a unit coordinator of a four-worker pool; returns what it threw. */
    private static Throwable onCoordinator(Consumer<RegionWorkerThread> body) {
        var pool = new RegionWorkerPool(4);
        var done = new CountDownLatch(1);
        var thrown = new AtomicReference<Throwable>();
        pool.start();
        try {
            assertTrue(pool.enqueueUnit(() -> {
                try {
                    var worker = (RegionWorkerThread) Thread.currentThread();
                    body.accept(worker);
                } catch (Throwable failure) {
                    thrown.set(failure);
                } finally {
                    done.countDown();
                }
            }));
            await(done);
        } finally {
            pool.stop();
        }
        return thrown.get();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(20, TimeUnit.SECONDS), "timed out");
        } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
        }
    }
}
