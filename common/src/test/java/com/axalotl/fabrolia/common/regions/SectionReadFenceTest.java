package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class SectionReadFenceTest {
    @Test
    void rebindPublishesBothSectionsBeforeTheirNextOwnersEnter() throws Exception {
        Object[] sections = {new Object(), new Object()};
        int[] counts = {2, 3};
        CountDownLatch halfway = new CountDownLatch(1);
        CountDownLatch entering = new CountDownLatch(2);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var bind = pool.submit(() -> SectionReadFence.rebind(() -> {
                counts[0] = 5;
                halfway.countDown();
                try {
                    assertTrue(entering.await(3, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
                counts[1] = 7;
            }));
            assertTrue(halfway.await(3, TimeUnit.SECONDS));
            var a = pool.submit(() -> read(sections[0], counts, entering));
            var b = pool.submit(() -> read(sections[1], counts, entering));
            bind.get(3, TimeUnit.SECONDS);
            assertEquals(12, a.get(3, TimeUnit.SECONDS));
            assertEquals(12, b.get(3, TimeUnit.SECONDS));
        }
    }

    private static int read(Object section, int[] counts, CountDownLatch entering) {
        entering.countDown();
        synchronized (SectionReadFence.lock(section)) {
            return counts[0] + counts[1];
        }
    }
}
