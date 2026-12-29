package com.axalotl.fabrolia.common.regions;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
final class FrozenArrivalClaimTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void anEntityJoinListenerCanFenceWithoutWaitingForItsOwnClaim() throws Exception {
        try (var f = new RegionPreparationRoutedCommandTest.Fixture()) {
            f.pool.start();
            AtomicInteger joined = new AtomicInteger();
            f.island.pendingArrivals.add(new CrossDimArrivals.StagedOp(f.level, 0L, () -> {
                // The normal fence deadline detects monitor cycles, not a wait on Main's own claim.
                var done = new CountDownLatch(1);
                Thread watchdog = Thread.ofPlatform().daemon().start(() -> {
                    try {
                        if (!done.await(3, TimeUnit.SECONDS)) {
                            f.pool.publishFatalFailure(new AssertionError("arrival fence waited for its own claim"));
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
                try {
                    assertTrue(IslandCommands.quiesceAllExcept(null));
                    IslandCommands.releaseAllExcept();
                    assertTrue(IslandCommands.mainHolds(f.island));
                    joined.incrementAndGet();
                } finally {
                    done.countDown();
                    try {
                        watchdog.join();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                }
            }, "entity", 0L, -1L));
            RegionizedServer.publishFrozenArrivals(f.island);
            assertEquals(1, joined.get());
            assertFalse(f.island.unitClaim.get());
            assertFalse(IslandCommands.mainHoldsAnyClaim());
        }
    }

    @Test
    void publicationFailureReleasesTheClaimAndRetainsTheExactFailure() throws Exception {
        try (var f = new RegionPreparationRoutedCommandTest.Fixture()) {
            f.pool.start();
            RuntimeException broken = new RuntimeException("arrival failed");
            f.island.pendingArrivals.add(new CrossDimArrivals.StagedOp(f.level, 0L, () -> {
                throw broken;
            }, "entity", 0L, -1L));
            assertSame(broken, assertThrows(RuntimeException.class,
                    () -> RegionizedServer.publishFrozenArrivals(f.island)));
            assertSame(broken, RegionScheduler.workerFailureOrNull());
            assertFalse(f.island.unitClaim.get());
            assertFalse(IslandCommands.mainHoldsAnyClaim());
        }
    }
}
