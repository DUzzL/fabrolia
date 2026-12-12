package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 item 4: the claim hand-over of a ridden-tree lend ({@link IslandCommands#runUnderLentClaim})
 * between a parked coordinator thread and the thread that runs the body (Main in production, the
 * test thread here), on real {@link IslandRegistry.PIsland} ledgers, and the receipt's handshake
 * ({@link IslandCommands#tryOpenLend} against {@link IslandCommands#closeLend}).
 */
class RiddenTreeLendTest {

    /** A coordinator thread that takes the island's unit claim and parks until released. */
    private static final class Coordinator implements AutoCloseable {
        final IslandRegistry.PIsland island;
        final CountDownLatch holding = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread thread;

        Coordinator(IslandRegistry.PIsland island) throws InterruptedException {
            this.island = island;
            this.thread = new Thread(() -> {
                if (!island.unitClaim.compareAndSet(false, true)) throw new IllegalStateException("claim taken");
                island.noteClaim("unit");
                holding.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                island.clearClaim();
                island.unitClaim.set(false);
            }, "test-coordinator-" + island.id);
            thread.start();
            assertTrue(holding.await(5, TimeUnit.SECONDS));
        }

        @Override
        public void close() throws InterruptedException {
            release.countDown();
            thread.join(5_000);
            assertFalse(thread.isAlive());
        }
    }

    private static AtomicInteger opened() {
        AtomicInteger lend = new AtomicInteger();
        assertTrue(IslandCommands.tryOpenLend(lend));
        assertEquals(IslandCommands.LEND_LENT, lend.get());
        return lend;
    }

    @Test
    void theBodyRunsWithMainAsHolderAndTheClaimGoesBackUnchanged() throws Exception {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(4101L, 0L);
        try (Coordinator c = new Coordinator(island)) {
            String site = island.claimSite;
            long siteNanos = island.claimSiteNanos;
            long wall = island.claimWallMillis;
            AtomicInteger lend = opened();
            AtomicBoolean ran = new AtomicBoolean();
            IslandCommands.runUnderLentClaim(island, c.thread, lend, () -> {
                ran.set(true);
                assertTrue(IslandCommands.mainHolds(island), "the body sees its island as held");
                assertSame(Thread.currentThread(), island.claimHolder);
                assertSame(lend, island.riddenLend);
                assertEquals(IslandCommands.LEND_LENT, lend.get());
                assertTrue(island.unitClaim.get(), "the claim flag stays set");
            });
            assertTrue(ran.get());
            assertFalse(IslandCommands.mainHolds(island));
            assertSame(c.thread, island.claimHolder, "the ledger names the coordinator again");
            assertEquals(site, island.claimSite);
            assertEquals(siteNanos, island.claimSiteNanos);
            assertEquals(wall, island.claimWallMillis);
            assertNull(island.riddenLend);
            assertEquals(IslandCommands.LEND_RETURNED, lend.get());
            assertTrue(island.unitClaim.get(), "the lend never releases the claim");
        }
        assertFalse(island.unitClaim.get());
    }

    @Test
    void aFailingBodyStillHandsTheClaimBack() throws Exception {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(4102L, 0L);
        try (Coordinator c = new Coordinator(island)) {
            RuntimeException boom = new RuntimeException("body failure");
            AtomicInteger lend = opened();
            RuntimeException thrown = assertThrows(RuntimeException.class,
                    () -> IslandCommands.runUnderLentClaim(island, c.thread, lend, () -> {
                        throw boom;
                    }));
            assertSame(boom, thrown, "the body's failure propagates unchanged");
            assertFalse(IslandCommands.mainHolds(island));
            assertSame(c.thread, island.claimHolder);
            assertEquals("unit", island.claimSite);
            assertNull(island.riddenLend);
            assertEquals(IslandCommands.LEND_RETURNED, lend.get());
            assertTrue(island.unitClaim.get());
        }
    }

    @Test
    void noLendWithoutTheParkedCoordinatorsClaim() throws Exception {
        IslandRegistry.PIsland free = new IslandRegistry.PIsland(4103L, 0L);
        Thread other = new Thread(() -> { }, "test-other");
        AtomicInteger freeLend = opened();
        assertThrows(IllegalStateException.class,
                () -> IslandCommands.runUnderLentClaim(free, other, freeLend, () -> { }),
                "an island without a claim lends nothing");
        assertNull(free.riddenLend);
        assertFalse(IslandCommands.mainHolds(free));
        assertEquals(IslandCommands.LEND_RETURNED, freeLend.get(), "a refused lend still releases its receipt");

        IslandRegistry.PIsland held = new IslandRegistry.PIsland(4104L, 0L);
        try (Coordinator c = new Coordinator(held)) {
            AtomicBoolean ran = new AtomicBoolean();
            assertThrows(IllegalStateException.class,
                    () -> IslandCommands.runUnderLentClaim(held, other, opened(), () -> ran.set(true)),
                    "only the claim's holder can be the lending waiter");
            assertThrows(IllegalStateException.class,
                    () -> IslandCommands.runUnderLentClaim(held, Thread.currentThread(), opened(),
                            () -> ran.set(true)),
                    "the body's thread cannot lend to itself");
            assertThrows(IllegalStateException.class,
                    () -> IslandCommands.runUnderLentClaim(held, c.thread, new AtomicInteger(),
                            () -> ran.set(true)),
                    "a receipt Main did not take is never lent");
            assertFalse(ran.get());
            assertSame(c.thread, held.claimHolder);
            assertNull(held.riddenLend);
            assertFalse(IslandCommands.mainHolds(held));

            // A second lend of the same island while one is open is refused; the open one stays marked.
            AtomicInteger outer = opened();
            AtomicReference<Throwable> nested = new AtomicReference<>();
            IslandCommands.runUnderLentClaim(held, c.thread, outer, () -> {
                try {
                    IslandCommands.runUnderLentClaim(held, c.thread, opened(), () -> ran.set(true));
                } catch (Throwable t) {
                    nested.set(t);
                }
                assertSame(outer, held.riddenLend, "the refused nested lend leaves the open lend's mark");
            });
            assertTrue(nested.get() instanceof IllegalStateException);
            assertFalse(ran.get());
            assertSame(c.thread, held.claimHolder);
            assertNull(held.riddenLend);
        }
    }

    @Test
    void aCoordinatorThatLeftFirstIsNeverLent() {
        AtomicInteger lend = new AtomicInteger();
        long before = IslandCommands.RIDDEN_LEND_UNWIND_WAITS.sum();
        IslandCommands.closeLend(lend);
        assertEquals(IslandCommands.LEND_CLOSED, lend.get());
        assertFalse(IslandCommands.tryOpenLend(lend), "Main loses the receipt to the coordinator's exit");
        assertEquals(before, IslandCommands.RIDDEN_LEND_UNWIND_WAITS.sum(), "no wait without a lend");
    }

    @Test
    void anUnwindingCoordinatorWaitsForTheHandBack() throws Exception {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(4105L, 0L);
        AtomicInteger lend = new AtomicInteger();
        CountDownLatch bodyEntered = new CountDownLatch(1);
        AtomicBoolean coordinatorReturned = new AtomicBoolean();
        AtomicReference<Thread> holderSeenAfterWait = new AtomicReference<>();
        AtomicReference<Object> lendSeenAfterWait = new AtomicReference<>(new Object());
        AtomicInteger stateSeenAfterWait = new AtomicInteger(-1);
        CountDownLatch holding = new CountDownLatch(1);
        Thread coordinator = new Thread(() -> {
            if (!island.unitClaim.compareAndSet(false, true)) throw new IllegalStateException("claim taken");
            island.noteClaim("unit");
            holding.countDown();
            try {
                bodyEntered.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            // A failure ends the park while Main still runs the lent body (routeAndPark's finally).
            IslandCommands.closeLend(lend);
            holderSeenAfterWait.set(island.claimHolder);
            lendSeenAfterWait.set(island.riddenLend);
            stateSeenAfterWait.set(lend.get());
            coordinatorReturned.set(true);
            island.clearClaim();
            island.unitClaim.set(false);
        }, "test-unwinding-coordinator");
        coordinator.start();
        assertTrue(holding.await(5, TimeUnit.SECONDS));
        long waitsBefore = IslandCommands.RIDDEN_LEND_UNWIND_WAITS.sum();
        assertTrue(IslandCommands.tryOpenLend(lend));
        IslandCommands.runUnderLentClaim(island, coordinator, lend, () -> {
            bodyEntered.countDown();
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (IslandCommands.RIDDEN_LEND_UNWIND_WAITS.sum() == waitsBefore && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(IslandCommands.RIDDEN_LEND_UNWIND_WAITS.sum() > waitsBefore,
                    "the coordinator reached its hand-back wait");
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            assertFalse(coordinatorReturned.get(), "the coordinator does not unwind during the lend");
        });
        coordinator.join(5_000);
        assertFalse(coordinator.isAlive());
        assertTrue(coordinatorReturned.get());
        assertSame(coordinator, holderSeenAfterWait.get(), "it resumes only after the ledger names it again");
        assertNull(lendSeenAfterWait.get());
        assertEquals(IslandCommands.LEND_RETURNED, stateSeenAfterWait.get());
        assertFalse(island.unitClaim.get());
    }

    @Test
    void aNormalExitAfterTheHandBackDoesNotWait() throws Exception {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(4106L, 0L);
        try (Coordinator c = new Coordinator(island)) {
            AtomicInteger lend = opened();
            IslandCommands.runUnderLentClaim(island, c.thread, lend, () -> { });
            long before = IslandCommands.RIDDEN_LEND_UNWIND_WAITS.sum();
            IslandCommands.closeLend(lend);
            assertEquals(before, IslandCommands.RIDDEN_LEND_UNWIND_WAITS.sum());
            assertEquals(IslandCommands.LEND_RETURNED, lend.get());
        }
    }
}
