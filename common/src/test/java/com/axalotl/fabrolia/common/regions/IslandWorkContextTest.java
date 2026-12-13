package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaRandomStriping;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class IslandWorkContextTest {
    private static void step(Consumer<RegionWorkerThread> body) throws Exception {
        var task = new FutureTask<Void>(() -> {
            var worker = (RegionWorkerThread) Thread.currentThread();
            worker.outbound.open();
            try {
                body.accept(worker);
            } finally {
                worker.outbound.close();
            }
            return null;
        });
        var thread = new RegionWorkerThread(task, "island-context-test");
        thread.setDaemon(true);
        thread.start();
        task.get(5, TimeUnit.SECONDS);
    }

    @Test
    void migratedUnitKeepsItsOriginalEntropyAndDelayedPackets() throws Exception {
        var unit = new IslandWorkContext();
        var firstBox = new ConnectionOutbox();
        var secondBox = new ConnectionOutbox();
        var events = new ArrayList<Integer>();
        var rng = new Object();
        var seed = new AtomicLong(100);
        int[] draws = new int[4];
        step(worker -> {
            draws[0] = FabroliaRandomStriping.next(rng, seed, 32);
            unit.enter(worker);
            draws[1] = FabroliaRandomStriping.next(rng, seed, 32);
            firstBox.offer(Runnable::run, () -> events.add(1), true, true);
            unit.detach(worker);
            FabroliaRandomStriping.next(rng, seed, 32); // unrelated work cannot consume the suspended stream
            secondBox.offer(Runnable::run, () -> events.add(2), true, true);
        });
        assertEquals(List.of(2), events, "finishing the old carrier must not flush the suspended unit");
        step(worker -> {
            unit.resume(worker);
            draws[2] = FabroliaRandomStriping.next(rng, seed, 32);
            firstBox.offer(Runnable::run, () -> events.add(3), true, true);
            unit.finish(worker);
            draws[3] = FabroliaRandomStriping.next(rng, seed, 32);
        });
        assertEquals(List.of(2, 1, 3), events);
        assertTrue(consecutiveDraws(draws), "enter or handoff replaced the original RNG stream");
    }

    // Java's 48-bit LCG publishes its high 32 bits. Recover the 16 hidden bits of the
    // first sample rather than depending on a process-global nonce or a test-only seed.
    private static boolean consecutiveDraws(int[] draws) {
        long high = Integer.toUnsignedLong(draws[0]) << 16;
        for (int low = 0; low < 65536; low++) {
            long state = high | low;
            boolean match = true;
            for (int i = 1; i < draws.length; i++) {
                state = (state * 25214903917L + 11) & 0xFFFFFFFFFFFFL;
                if ((int) (state >>> 16) != draws[i]) { match = false; break; }
            }
            if (match) return true;
        }
        return false;
    }

    @Test
    void unitThatNeverSuspendsKeepsOriginalSequence() throws Exception {
        var unit = new IslandWorkContext();
        var source = new Object();
        var seed = new AtomicLong(42);
        step(worker -> {
            int before = FabroliaRandomStriping.next(source, seed, 32);
            unit.enter(worker);
            int during = FabroliaRandomStriping.next(source, seed, 32);
            unit.finish(worker);
            int after = FabroliaRandomStriping.next(source, seed, 32);
            assertTrue(consecutiveDraws(new int[]{before, during, after}));
        });
    }

    @Test
    void failedDetachedUnitPublishesHeldPacketsWithoutLosingPrimary() throws Exception {
        var unit = new IslandWorkContext();
        var rejected = new IllegalStateException("event loop closed");
        var primary = new IllegalStateException("region failed");
        var events = new ArrayList<Integer>();
        step(worker -> {
            unit.enter(worker);
            new ConnectionOutbox().offer(task -> { throw rejected; }, () -> events.add(1), true, true);
            new ConnectionOutbox().offer(Runnable::run, () -> events.add(2), true, true);
            unit.detach(worker);
        });
        assertEquals(List.of(), events);
        unit.finishAfter(null, primary);
        assertEquals(List.of(2), events);
        assertArrayEquals(new Throwable[]{rejected}, primary.getSuppressed());
        step(worker -> {
            unit.enter(worker);
            new ConnectionOutbox().offer(Runnable::run, () -> events.add(3), true, true);
            unit.finish(worker);
        });
        assertEquals(List.of(2, 3), events);
    }
}
