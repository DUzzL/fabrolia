package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkDeliveryRecordsTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delayedReadCannotMemoizeAnAnswerFromBeforeInsertionOrClear(boolean clearOld)
            throws Exception {
        var backing = new PausedReadMap();
        var records = new ChunkDeliveryRecords<>(backing);
        long key = 0x11_0000_0007L;
        Object old = clearOld ? new Object() : null;
        Object next = clearOld ? null : new Object();
        if (clearOld) records.compute(key, (k, r) -> old);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var delayed = executor.submit(() -> records.get(key));
            try {
                await(backing.fetched);
                if (clearOld) {
                    records.clear();
                } else {
                    records.compute(key, (k, r) -> next);
                }
            } finally {
                backing.resume.countDown();
            }
            // Its CHM read already happened, so this overlapping call may
            // return the old answer but must not publish that answer for others.
            assertSame(old, delayed.get(5, TimeUnit.SECONDS));
            assertSame(next, records.get(key));
        }
    }

    @Test
    void lookupDuringOverlappingChunkMutationsCannotHideTheLaterCommit() throws Exception {
        var records = new ChunkDeliveryRecords<Object>();
        long key = 0L;
        long neighbor = 1L << 16; // Same lookup slot, different original CHM bin.
        Object old = new Object();
        Object next = new Object();
        Object other = new Object();
        records.compute(key, (k, r) -> old);
        assertSame(old, records.get(key));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var held = executor.submit(() -> records.compute(key, (k, r) -> {
                entered.countDown();
                await(finish);
                return next;
            }));
            try {
                await(entered);
                executor.submit(() -> records.compute(neighbor, (k, r) -> other))
                        .get(5, TimeUnit.SECONDS);
                assertSame(old, records.get(key));
                assertSame(other, records.get(neighbor));
            } finally {
                finish.countDown();
            }
            held.get(5, TimeUnit.SECONDS);
            assertSame(next, records.get(key));
            assertSame(other, records.get(neighbor));
        }
    }

    private static final class PausedReadMap extends ConcurrentHashMap<Long, Object> {
        final CountDownLatch fetched = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        private final AtomicBoolean pause = new AtomicBoolean(true);

        @Override
        public Object get(Object key) {
            Object found = super.get(key);
            if (pause.getAndSet(false)) {
                fetched.countDown();
                await(resume);
            }
            return found;
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "lookup checkpoint timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
