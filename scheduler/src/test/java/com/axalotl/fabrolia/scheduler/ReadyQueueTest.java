package com.axalotl.fabrolia.scheduler;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReadyQueueTest {
    @Test
    void idleWorkerStealsOldestSignalWhileOwnerIsStillBusy() throws Exception {
        var ready = new ReadyQueue<String>(2);
        var offered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var owner = new FutureTask<Void>(() -> {
            ready.offer("first", 0);
            ready.offer("second", 0);
            offered.countDown();
            assertTrue(release.await(3, TimeUnit.SECONDS));
            return null;
        });
        Thread.ofPlatform().daemon().start(owner);
        try {
            assertTrue(offered.await(3, TimeUnit.SECONDS));
            assertFalse(ready.isEmpty());
            assertTrue(ready.mayHaveWork());
            assertEquals("first", ready.poll(1));
            assertEquals("second", ready.poll(-1), "quiescence owner must see a worker lane too");
            assertNull(ready.poll(1));
            assertTrue(ready.isEmpty());
            assertFalse(ready.mayHaveWork());
            assertEquals(1L, ready.steals(), "only a worker-to-worker local detach counts");
        } finally {
            release.countDown();
            owner.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void continuousLocalTrafficLeavesOpportunitiesForSharedAndEachVictim() {
        var ready = new ReadyQueue<String>(3);
        ready.offer("external-old", -1);
        ready.offer("external-next", -1);
        ready.offer("one-old", 1);
        ready.offer("one-next", 1);
        ready.offer("two-old", 2);
        ready.offer("local-old", 0);
        var selected = new ArrayList<String>();
        for (int i = 0; i < 24; i++) {
            ready.offer("local-" + i, 0);
            selected.add(ready.poll(0));
        }
        assertEquals("local-old", selected.getFirst());
        assertEquals(List.of("external-old", "one-old", "external-next", "two-old"),
                selected.stream().filter(signal -> !signal.startsWith("local-")).limit(4).toList());
    }

    @Test
    void overflowingLocalInventorySpillsAfterExistingExternalWorkAndDrainsExactlyOnce() {
        var ready = new ReadyQueue<Integer>(1);
        ready.offer(-2, -1);
        for (int i = 0; i < 40; i++) ready.offer(i, 0);
        ready.offer(-1, -1);
        var drained = new ArrayList<Integer>();
        Integer entry;
        while ((entry = ready.poll(-1)) != null) drained.add(entry);
        assertEquals(42, drained.size());
        assertEquals(42, drained.stream().distinct().count());
        assertEquals(-2, drained.getFirst());
        assertTrue(drained.indexOf(-1) < drained.indexOf(0), "older local items remain bounded and independently drainable");
        assertTrue(drained.indexOf(39) < drained.indexOf(-1), "overflow respects external FIFO");
        assertTrue(ready.isEmpty());
    }
}
