package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.utils.VisibleChunkReadSnapshot;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** A worker's memo of its last snapshot lookup answers exactly as the snapshot it memoizes. */
final class VisibleChunkReadMemoTest {

    @Test
    void workerMemoAnswersAsTheSnapshotAcrossKeysAndSnapshots() throws Exception {
        var first = new Long2ObjectLinkedOpenHashMap<Object>();
        var second = new Long2ObjectLinkedOpenHashMap<Object>();
        for (long k = -8; k < 8; k++) {
            first.put(k, new Object());
            if (k % 3 != 0) second.put(k, new Object());
        }
        VisibleChunkReadSnapshot<Object> a = VisibleChunkReadSnapshot.of(first);
        VisibleChunkReadSnapshot<Object> b = VisibleChunkReadSnapshot.of(second);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        RegionWorkerThread worker = new RegionWorkerThread(() -> {
            try {
                Random r = new Random(7L);
                for (int i = 0; i < 20_000; i++) {
                    long key = r.nextInt(20) - 10;
                    boolean useA = r.nextInt(4) != 0;
                    var map = useA ? first : second;
                    var read = useA ? a : b;
                    assertSame(map.get(key), read.get(key));
                    assertSame(map.get(key), read.get(key), "a repeated key answers from the memo");
                }
                assertNull(b.get(0L), "a memoized null of one snapshot");
                assertSame(first.get(0L), a.get(0L), "does not leak into another snapshot");
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "visible-memo");
        worker.start();
        worker.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
        assertSame(first.get(3L), a.get(3L), "a non-worker thread reads the copy");
    }

    @Test
    void workerPageMemoAnswersAsTheCompletedLevelSnapshot() throws Exception {
        byte absent = 33;
        CompletedChunkLevels.Builder builder = new CompletedChunkLevels.Builder(absent);
        Random r = new Random(11L);
        for (int i = 0; i < 400; i++) {
            builder.set(CompletedChunkLevels.pack(r.nextInt(160) - 80, r.nextInt(160) - 80), (byte) r.nextInt(34));
        }
        CompletedChunkLevels older = builder.publish();
        for (int i = 0; i < 400; i++) {
            builder.set(CompletedChunkLevels.pack(r.nextInt(160) - 80, r.nextInt(160) - 80), (byte) r.nextInt(34));
        }
        CompletedChunkLevels newer = builder.publish();
        long[] keys = new long[5000];
        int[] expectOlder = new int[keys.length];
        int[] expectNewer = new int[keys.length];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = CompletedChunkLevels.pack(r.nextInt(200) - 100, r.nextInt(200) - 100);
            expectOlder[i] = older.get(keys[i]);
            expectNewer[i] = newer.get(keys[i]);
        }
        AtomicReference<Throwable> failure = new AtomicReference<>();
        RegionWorkerThread worker = new RegionWorkerThread(() -> {
            try {
                Random pick = new Random(3L);
                for (int round = 0; round < 4; round++) {
                    for (int i = 0; i < keys.length; i++) {
                        boolean useOlder = pick.nextInt(3) == 0;
                        int expected = useOlder ? expectOlder[i] : expectNewer[i];
                        org.junit.jupiter.api.Assertions.assertEquals(expected,
                                (useOlder ? older : newer).get(keys[i]));
                    }
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "levels-memo");
        worker.start();
        worker.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    /** An idle worker would keep the last chunk map it read, and with it all chunks of a level nobody is in. */
    @Test
    void anIdleWorkerKeepsNoSnapshot() throws Exception {
        var holders = new Long2ObjectLinkedOpenHashMap<Object>();
        holders.put(1L, new Object());
        VisibleChunkReadSnapshot<Object> chunks = VisibleChunkReadSnapshot.of(holders);
        CompletedChunkLevels.Builder builder = new CompletedChunkLevels.Builder((byte) 33);
        builder.set(CompletedChunkLevels.pack(1, 1), (byte) 31);
        CompletedChunkLevels levels = builder.publish();
        RegionWorkerPool pool = new RegionWorkerPool(1);
        pool.start();
        try {
            var step = new java.util.concurrent.CompletableFuture<RegionWorkerThread>();
            pool.enqueueGlobal(() -> {
                chunks.get(1L);
                levels.get(CompletedChunkLevels.pack(1, 1));
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                if (worker.visibleMemoSnapshot != chunks || worker.levelsMemoSnapshot != levels) {
                    step.completeExceptionally(new AssertionError("no memo inside a step"));
                }
                step.complete(worker);
            });
            RegionWorkerThread worker = step.get(10, java.util.concurrent.TimeUnit.SECONDS);
            // The next step of the only worker begins after the end of this one.
            var next = new java.util.concurrent.CompletableFuture<Object[]>();
            pool.enqueueGlobal(() -> next.complete(new Object[] {worker.visibleMemoSnapshot, worker.visibleMemoValue,
                    worker.levelsMemoSnapshot, worker.levelsMemoPage}));
            for (Object kept : next.get(10, java.util.concurrent.TimeUnit.SECONDS)) assertNull(kept);
        } finally {
            pool.stop();
        }
    }
}
