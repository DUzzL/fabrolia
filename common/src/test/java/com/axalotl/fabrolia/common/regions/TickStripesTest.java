package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class TickStripesTest {

    private static final int SIDE = 1 << RegionGrid.DEFAULT_SHIFT;

    private static long chunk(int x, int z) {
        return ChunkPos.pack(x, z);
    }

    @Test
    void chunksOfOneCellShareAStripeAndNeighbourCellsDoNot() {
        assertEquals(TickStripes.index(chunk(0, 0)), TickStripes.index(chunk(SIDE - 1, SIDE - 1)));
        assertNotEquals(TickStripes.index(chunk(0, 0)), TickStripes.index(chunk(SIDE, 0)));
        assertNotEquals(TickStripes.index(chunk(0, 0)), TickStripes.index(chunk(0, SIDE)));
        assertNotEquals(TickStripes.index(chunk(-1, 0)), TickStripes.index(chunk(0, 0)));
        // Cells collide only when both coordinates agree modulo 32 cells.
        int wrap = 32 * SIDE;
        assertEquals(TickStripes.index(chunk(3, 5)), TickStripes.index(chunk(3 + wrap, 5 - wrap)));
        assertNotEquals(TickStripes.index(chunk(3, 5)), TickStripes.index(chunk(3 + wrap, 5 + SIDE)));
        for (int x = -300; x <= 300; x += 37) {
            for (int z = -300; z <= 300; z += 41) {
                int stripe = TickStripes.index(chunk(x, z));
                assertTrue(stripe >= 0 && stripe < TickStripes.SIZE);
            }
        }
    }

    @Test
    void reentrantLockingNeedsNoOrder() {
        TickStripes lane = new TickStripes();
        long high = chunk(SIDE * 20, SIDE * 20);
        long low = chunk(0, 0);
        assertTrue(TickStripes.index(high) > TickStripes.index(low));
        lane.lock(low);
        lane.lock(high);
        lane.lock(low); // reentrant: allowed although low < high
        lane.unlock(low);
        lane.unlock(high);
        assertTrue(lane.isHeldByCurrentThread(low));
        lane.unlock(low);
        assertFalse(lane.anyHeldByCurrentThread());
    }

    @Test
    void aNewStripeBelowAHeldOneFailsLoud() {
        TickStripes lane = new TickStripes();
        long high = chunk(SIDE * 20, SIDE * 20);
        long low = chunk(0, 0);
        lane.lock(high);
        try {
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> lane.lock(low));
            assertTrue(e.getMessage().contains("order violated"), e.getMessage());
            assertFalse(lane.isHeldByCurrentThread(low));
        } finally {
            lane.unlock(high);
        }
        assertFalse(lane.anyHeldByCurrentThread());
        lane.lock(low); // the failed attempt left no record behind
        lane.unlock(low);
    }

    @Test
    void laterLanesFollowEarlierLanesButNotTheOtherWayRound() {
        TickStripes block = new TickStripes();
        TickStripes fluid = new TickStripes();
        long chunk = chunk(40, -3);
        block.lock(chunk);
        fluid.lock(chunk);
        fluid.unlock(chunk);
        block.unlock(chunk);

        fluid.lock(chunk);
        try {
            assertThrows(IllegalStateException.class, () -> block.lock(chunk));
        } finally {
            fluid.unlock(chunk);
        }
    }

    @Test
    void lockSortedTakesEachDistinctStripeOnceInAscendingOrder() {
        TickStripes lane = new TickStripes();
        long[] chunks = {chunk(SIDE * 9, 0), chunk(1, 1), chunk(SIDE * 9 + 3, 2), chunk(0, SIDE * 4), chunk(2, 2)};
        int[] held = lane.lockSorted(chunks.length, i -> chunks[(int) i]);
        try {
            assertEquals(3, held.length);
            for (int i = 1; i < held.length; i++) assertTrue(held[i - 1] < held[i]);
            for (long c : chunks) {
                assertTrue(lane.isHeldByCurrentThread(c));
                lane.requireHeld(c);
            }
        } finally {
            lane.unlock(held);
        }
        assertFalse(lane.anyHeldByCurrentThread());
        assertThrows(IllegalStateException.class, () -> lane.requireHeld(chunks[0]));
    }

    @Test
    void lockAllCoversEveryStripeAndRefusesWhileAStripeIsHeld() {
        TickStripes lane = new TickStripes();
        int[] all = lane.lockAll();
        try {
            assertTrue(lane.allHeldByCurrentThread());
        } finally {
            lane.unlock(all);
        }
        assertFalse(lane.anyHeldByCurrentThread());

        long chunk = chunk(SIDE * 5, SIDE * 7);
        lane.lock(chunk);
        try {
            assertThrows(IllegalStateException.class, lane::lockAll);
            assertTrue(lane.isHeldByCurrentThread(chunk));
            assertEquals(1, countHeld(lane));
        } finally {
            lane.unlock(chunk);
        }
    }

    @Test
    void singleChunkWritersAndOrderedMultiLockersNeverDeadlock() throws Exception {
        TickStripes block = new TickStripes();
        TickStripes fluid = new TickStripes();
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        long[] counters = new long[TickStripes.SIZE];
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int seed = t;
            Thread worker = new Thread(() -> {
                Random random = new Random(seed);
                try {
                    start.await();
                    for (int op = 0; op < 4000; op++) {
                        long a = chunk(random.nextInt(512) - 256, random.nextInt(512) - 256);
                        switch (random.nextInt(4)) {
                            case 0 -> { // schedule: one stripe
                                block.lock(a);
                                try { counters[TickStripes.index(a)]++; } finally { block.unlock(a); }
                            }
                            case 1 -> { // pair heal / save pack: block then fluid stripe of one chunk
                                block.lock(a);
                                try {
                                    fluid.lock(a);
                                    try { counters[TickStripes.index(a)]++; } finally { fluid.unlock(a); }
                                } finally { block.unlock(a); }
                            }
                            case 2 -> { // commit/collect: sorted stripes of many chunks
                                long[] due = new long[1 + random.nextInt(12)];
                                for (int i = 0; i < due.length; i++) {
                                    due[i] = chunk(random.nextInt(512) - 256, random.nextInt(512) - 256);
                                }
                                int[] held = block.lockSorted(due.length, i -> due[(int) i]);
                                try {
                                    for (long c : due) counters[TickStripes.index(c)]++;
                                } finally { block.unlock(held); }
                            }
                            default -> { // reentrant schedule inside a held stripe
                                block.lock(a);
                                try {
                                    block.lock(a);
                                    try { counters[TickStripes.index(a)]++; } finally { block.unlock(a); }
                                } finally { block.unlock(a); }
                            }
                        }
                    }
                } catch (Throwable thrown) {
                    failure.compareAndSet(null, thrown);
                } finally {
                    done.countDown();
                }
            }, "stripe-worker-" + t);
            worker.setDaemon(true);
            workers.add(worker);
            worker.start();
        }
        start.countDown();
        assertTrue(done.await(60, TimeUnit.SECONDS), "stripe workers deadlocked");
        assertNull(failure.get(), () -> "stripe worker failed: " + failure.get());
        for (Thread worker : workers) assertFalse(worker.isAlive());
    }

    private static int countHeld(TickStripes lane) {
        int held = 0;
        for (int x = 0; x < 32; x++) {
            for (int z = 0; z < 32; z++) {
                if (lane.isHeldByCurrentThread(chunk(x * SIDE, z * SIDE))) held++;
            }
        }
        return held;
    }
}
