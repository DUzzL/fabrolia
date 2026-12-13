package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated
class FencedOrdinaryUnitPublicationTest {
    private static final long START_L = 11L;
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(15);

    @BeforeAll
    static void bootstrapMinecraft() {
        TickDomainsProductionPathTest.bootstrapMinecraft();
    }

    @Test
    void stalledPublicationFailsTheGenerationBeforeTheFenceReleasesItsClaim() throws Exception {
        var fixture = new Fixture();
        IllegalStateException timeout;
        try (fixture) {
            long step = TimeUnit.SECONDS.toNanos(5);
            var elapsed = new AtomicLong(-step);
            timeout = assertThrows(IllegalStateException.class, () -> fixture.awaitPublications(() -> {
                long now = elapsed.addAndGet(step);
                assertTrue(now <= TIMEOUT_NANOS, "the publication wait exceeded its deadline");
                return now;
            }));
            assertEquals(TIMEOUT_NANOS, elapsed.get());
            assertTrue(timeout.getMessage().contains("ordinary publication did not drain"));
            assertSame(timeout, fixture.pool.fatalFailureOrNull());
            assertTrue(fixture.runtime.currentThreadHoldsAllClaims());
            assertSame(Thread.currentThread(), fixture.island.claimHolder);
            assertTrue(fixture.island.unitClaim.get());
            assertTrue(fixture.island.submitQueued.get(), "the waiter must not retire the old receipt");
            assertFalse(fixture.receipt.isDone());
            assertEquals(START_L, fixture.island.logicalTick);
        }
        assertSame(timeout, fixture.receipt.failureOrNull());
        assertTrue(fixture.receipt.isDone());
        assertFalse(fixture.island.submitQueued.get());
        assertFalse(fixture.island.unitClaim.get());
        assertEquals(START_L, fixture.island.logicalTick);
    }

    @Test
    void retirementObservedAtTheDeadlineDoesNotFailOrReleaseTheFence() throws Exception {
        try (var fixture = new Fixture()) {
            var drained = new CountDownLatch(1);
            // One carrier and the unit FIFO: this marker follows the real older publication.
            assertTrue(fixture.pool.enqueueUnit(drained::countDown));
            var firstSample = new AtomicBoolean(true);
            fixture.awaitPublications(() -> {
                if (firstSample.getAndSet(false)) return 0L;
                fixture.releaseWorker.countDown();
                await(drained);
                return TIMEOUT_NANOS;
            });

            assertTrue(fixture.receipt.isDone());
            assertEquals(IslandTickUnit.AttemptOutcome.NO_BODY, fixture.receipt.outcome());
            assertFalse(fixture.island.submitQueued.get());
            assertEquals(START_L, fixture.island.logicalTick);
            assertTrue(fixture.runtime.currentThreadHoldsAllClaims());
            assertSame(Thread.currentThread(), fixture.island.claimHolder);
            assertTrue(fixture.island.unitClaim.get());
            assertNull(fixture.pool.fatalFailureOrNull());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final RegionWorkerPool pool = new RegionWorkerPool(1);
        final ServerLevel level = TickDomainsProductionPathTest.TestLevel.alloc();
        final RegionizedServer runtime = new RegionizedServer(level, new RegionGrid(3));
        final IslandRegistry.PIsland island = new IslandRegistry.PIsland(1L, START_L);
        final CountDownLatch releaseWorker = new CountDownLatch(1);
        final Map<Field, Object> schedulerState = new LinkedHashMap<>();
        final Map<ServerLevel, RegionizedServer> levels;
        final IslandTickUnit.AttemptReceipt receipt;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            levels = (Map<ServerLevel, RegionizedServer>) field(RegionScheduler.class, "PER_LEVEL").get(null);
            var islands = (Long2ObjectOpenHashMap<IslandRegistry.PIsland>)
                    field(IslandRegistry.class, "islands").get(runtime.islandRegistry);
            islands.put(island.id, island);
            island.level = level;
            runtime.asyncActive = true;
            try {
                install("pool", pool);
                install("transitionPool", null);
                install("orphanFatalFailure", null);
                install("server", null);
                install("active", true);
                install("accepting", true);
                Object running = Arrays.stream(field(RegionScheduler.class, "lifecycleState")
                                .getType().getEnumConstants())
                        .filter(state -> ((Enum<?>) state).name().equals("RUNNING"))
                        .findFirst().orElseThrow();
                install("lifecycleState", running);
                levels.put(level, runtime);
                pool.start();
                var occupied = new CountDownLatch(1);
                assertTrue(pool.enqueueGlobal(() -> {
                    occupied.countDown();
                    await(releaseWorker);
                }));
                await(occupied);
                receipt = IslandTickUnit.submitUnit(runtime, island);
                assertTrue(island.submitQueued.get());
                assertFalse(receipt.isDone());
                runtime.globalSprintAdmissionFenced = true;
                assertTrue(runtime.quiesceAllIslands());
            } catch (Throwable failure) {
                try {
                    close();
                } catch (Throwable cleanup) {
                    if (failure != cleanup) failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        void awaitPublications(java.util.function.LongSupplier clock) {
            runtime.awaitFencedOrdinaryUnitPublications(new ArrayList<>(List.of(island)), clock);
        }

        private void install(String name, Object value) throws Exception {
            Field field = field(RegionScheduler.class, name);
            schedulerState.put(field, field.get(null));
            field.set(null, value);
        }

        @Override
        public void close() throws Exception {
            // On a failed test an unstarted root can retire, but must not tick the test level.
            runtime.asyncActive = false;
            Throwable winner = pool.fatalFailureOrNull();
            try {
                if (runtime.currentThreadHoldsAllClaims()) {
                    Throwable releaseFailure = runtime.releaseAllIslands(winner);
                    if (releaseFailure != winner) FailStops.<RuntimeException>rethrow(releaseFailure);
                }
            } finally {
                releaseWorker.countDown();
                try {
                    pool.stop();
                } catch (Throwable failure) {
                    if (failure != winner) throw failure;
                } finally {
                    levels.remove(level, runtime);
                    for (var entry : schedulerState.entrySet()) entry.getKey().set(null, entry.getValue());
                }
            }
        }
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(3, TimeUnit.SECONDS), "worker checkpoint did not arrive");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
