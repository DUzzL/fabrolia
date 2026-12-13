package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SuccessTailFailStopWiringTest {
    @Test
    void cancellationDuringBodyCannotPublishSuccessOrRetireASiblingTwice() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            var batch = new RegionTaskFanIn();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var siblingRan = new AtomicBoolean();
            var primary = new IllegalStateException("generation stopped");
            var task = batch.register(() -> {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            });
            var sibling = batch.register(() -> siblingRan.set(true));
            var worker = Thread.ofPlatform().daemon().start(task);
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertFalse(task.cancelBeforeStart(primary));
                sibling.run();
            } finally {
                release.countDown();
                worker.join();
            }
            assertSame(primary, assertThrows(IllegalStateException.class, batch::awaitAndRethrow));
            assertFalse(siblingRan.get());
        });
    }
}
