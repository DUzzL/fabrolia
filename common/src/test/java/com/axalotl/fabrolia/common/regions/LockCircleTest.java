package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which waits of Fabrolia's threads can never end while the calling thread waits for them. */
final class LockCircleTest {
    private static final String WORKER = "Fabrolia-Region-Worker-LockCircleTest";

    @Test
    void findsAWorkerThatWaitsForAMonitorOfThisThread() throws Exception {
        Object monitor = new Object();
        Thread worker = new Thread(() -> { synchronized (monitor) { Thread.onSpinWait(); } }, WORKER);
        synchronized (monitor) {
            assertNull(own(), "nobody waits yet");
            worker.start();
            assertTrue(await().contains("waits for java.lang.Object@"));
        }
        worker.join(5_000L);
        assertNull(own());
    }

    @Test
    void findsAWorkerThatWaitsThroughAnotherThread() throws Exception {
        ReentrantLock mine = new ReentrantLock();
        Object between = new Object();
        CountDownLatch holds = new CountDownLatch(1);
        Thread middle = new Thread(() -> {
            synchronized (between) {
                holds.countDown();
                mine.lock();
                mine.unlock();
            }
        }, "a mod's thread");
        Thread worker = new Thread(() -> { synchronized (between) { Thread.onSpinWait(); } }, WORKER);
        mine.lock();
        try {
            middle.start();
            assertTrue(holds.await(5, TimeUnit.SECONDS));
            worker.start();
            assertTrue(await().contains("through a mod's thread"));
        } finally {
            mine.unlock();
        }
        worker.join(5_000L);
        middle.join(5_000L);
    }

    @Test
    void aLockOfAnotherThreadIsNoCircle() throws Exception {
        Object monitor = new Object();
        CountDownLatch holds = new CountDownLatch(1);
        CountDownLatch end = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            synchronized (monitor) {
                holds.countDown();
                try {
                    end.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "busy but alive");
        Thread worker = new Thread(() -> { synchronized (monitor) { Thread.onSpinWait(); } }, WORKER);
        other.start();
        assertTrue(holds.await(5, TimeUnit.SECONDS));
        worker.start();
        for (int i = 0; i < 100 && worker.getState() != Thread.State.BLOCKED; i++) Thread.sleep(10);
        assertNull(own());
        end.countDown();
        worker.join(5_000L);
        other.join(5_000L);
    }

    /** Only this test's worker: other test classes run at the same time. */
    private static String own() {
        String circle = LockCircle.throughCurrentThread();
        return circle != null && circle.contains(WORKER) ? circle : null;
    }

    private static String await() throws InterruptedException {
        String circle = null;
        for (int i = 0; i < 200 && (circle = own()) == null; i++) Thread.sleep(10);
        assertNotNull(circle);
        return circle;
    }
}
