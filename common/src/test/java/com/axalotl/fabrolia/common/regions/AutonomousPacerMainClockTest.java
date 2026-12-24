package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.DelayQueue;
import java.util.function.Consumer;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.invoke;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.method;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An island a global fence refuses while Main's clock is closed waits for Main's publish: real
 * tickets go through the pacer's own refusal and pull, with the test thread as the daemon.
 */
@Isolated
class AutonomousPacerMainClockTest {
    private static final long TICK = 100L;
    private static final long PERIOD = 50_000_000L;

    @BeforeAll
    static void bootstrapMinecraft() {
        TickDomainsProductionPathTest.bootstrapMinecraft();
    }

    @BeforeEach
    void enabled() {
        assumeTrue(MainClock.ENABLED, "Main clock on (default)");
    }

    @Test
    void onlyThePublishPullsAFencedRefusalAndItPullsOneTicketOnce() throws Exception {
        try (Fixture f = new Fixture()) {
            f.fence();
            long before = System.nanoTime();
            f.fire(false);
            var refused = f.current();
            assertTrue(refused.fireAtNanos() - before >= MainClock.RETRY_NANOS,
                    "a closed clock is not polled at the claim-retry cadence");

            f.releaseFence();
            f.daemonPass();
            assertSame(refused, f.current(), "the end of the fence starts no unit of an unpublished tick");
            f.fire(true);
            var waiting = f.current();
            assertNotSame(refused, waiting, "the ordinary closed clock re-arms through the same waiter");

            long publishedAt = System.nanoTime();
            f.publish(TICK + 1);
            assertSame(waiting, f.current(), "Main only hands the waiter to the daemon");
            f.daemonPass();
            var pulled = f.current();
            assertTrue(pulled.fireAtNanos() >= publishedAt && pulled.fireAtNanos() <= System.nanoTime(),
                    "the retry fires at the publish");

            f.publish(TICK + 1);
            f.daemonPass();
            assertSame(pulled, f.current(), "a repeated publish pulls nothing");
            assertEquals(1, f.beginAll(), "the superseded queue nodes stay inert");
        }
    }

    @Test
    void trackingCompletionNotTheEarlierClaimReleaseReopensTheTicket() throws Exception {
        try (Fixture f = new Fixture()) {
            f.island.mainTrackingWanted = true;
            f.island.mainSyncWanted = true;
            f.island.unitClaim.set(true);
            f.fire(false);
            var waiting = f.current();
            f.island.unitClaim.set(false);
            f.pacer.claimReleased(f.island);
            f.island.mainSyncWanted = false;
            f.pacer.serviceEnded(f.island);
            f.daemonPass();
            assertSame(waiting, f.current());
            assertTrue(f.serviceWaiters().containsKey(f.island), "the tracking tail still owns the stop");

            f.island.mainTrackingWanted = false;
            f.pacer.serviceEnded(f.island);
            f.pacer.serviceEnded(f.island);
            assertTrue(f.serviceWaiters().isEmpty());
            assertEquals(1, f.signals());
            f.daemonPass();
            assertTrue(f.current().fireAtNanos() <= System.nanoTime());
            f.fire(true);
            assertTrue(f.clockWaiters().containsKey(f.island), "service is not a clock publication");
            f.publish(TICK + 1);
            f.daemonPass();
            assertEquals(1, f.beginAll());
        }
    }

    @Test
    void serviceFinishedUnderAnInheritedFenceDoesNotRestartTheRetryTimer() throws Exception {
        try (Fixture f = new Fixture()) {
            f.fence();
            f.island.mainTrackingWanted = true;
            f.fire(false);
            var retry = f.current();
            f.island.mainTrackingWanted = false;
            f.pacer.serviceEnded(f.island);
            assertEquals(1, f.signals());
            f.daemonPass();
            assertSame(retry, f.current());
            f.releaseFence();
            f.fire(true);
            assertTrue(f.clockWaiters().containsKey(f.island));
        }
    }

    @Test
    void serviceEndingBeforeRegistrationAndAfterCancellationCannotStrandOrReviveWork() throws Exception {
        try (Fixture f = new Fixture()) {
            f.island.mainTrackingWanted = true;
            set(TemporalControl.Pacer.class, f.pacer, "serviceWaiters", new ConcurrentHashMap<Object, Object>() {
                @Override public Object put(Object key, Object value) {
                    f.island.mainTrackingWanted = false;
                    f.pacer.serviceEnded(f.island);
                    return super.put(key, value);
                }
            });
            f.fire(false);
            assertTrue(f.serviceWaiters().isEmpty());
            assertTrue(f.current().fireAtNanos() <= System.nanoTime());
            assertEquals(1, f.beginAll());
        }
        try (Fixture f = new Fixture()) {
            f.island.mainTrackingWanted = true;
            f.fire(false);
            f.island.mainTrackingWanted = false;
            f.pacer.serviceEnded(f.island);
            assertEquals(1, f.signals());
            f.cancel();
            f.daemonPass();
            assertNull(f.current());
            assertEquals(0, f.beginAll());
        }
    }

    @Test
    void aPublishBetweenTheClockCheckAndTheRegistrationIsNotLost() throws Exception {
        try (Fixture f = new Fixture()) {
            f.fence();
            set(TemporalControl.Pacer.class, f.pacer, "mainClockWaiters", new ConcurrentHashMap<Object, Object>() {
                @Override
                public Object put(Object island, Object waiter) {
                    f.publish(TICK + 1); // finds no waiter
                    return super.put(island, waiter);
                }
            });
            f.fire(false);
            assertTrue(f.current().fireAtNanos() <= System.nanoTime(), "the re-check pulls the retry itself");
            assertTrue(f.clockWaiters().isEmpty());
            assertEquals(1, f.beginAll());
        }
    }

    @Test
    void aPublishNeverPullsARetryBeforeItsDeadline() throws Exception {
        try (Fixture f = new Fixture()) {
            f.fence();
            long deadline = net.minecraft.util.Util.getNanos() + 3_600_000_000_000L;
            f.island.nextDeadlineNanos = deadline;
            f.fire(false);
            var refused = f.current();
            assertEquals(deadline, refused.deadlineNanos());
            f.publish(TICK + 1);
            f.daemonPass();
            assertSame(refused, f.current());
        }
    }

    @Test
    void aCancelledRetiredOrReplacedRetryIsNotRevivedByThePublish() throws Exception {
        try (Fixture f = new Fixture()) {
            f.fence();
            f.fire(false);
            f.cancel();
            f.publish(TICK + 1);
            f.daemonPass();
            assertNull(f.current(), "cancelled before the publish");
            assertEquals(0, f.beginAll());
        }
        try (Fixture f = new Fixture()) {
            f.fence();
            f.fire(false);
            f.publish(TICK + 1);
            f.cancel();
            f.daemonPass();
            assertNull(f.current(), "cancelled between the publish and the daemon's pull");
            assertEquals(0, f.beginAll());
        }
        try (Fixture f = new Fixture()) {
            f.fence();
            f.fire(false);
            f.pacer.reconcile(f.runtime); // the committed topology has no such island
            f.publish(TICK + 1);
            f.daemonPass();
            assertNull(f.current(), "retired by a topology commit");
            assertEquals(0, f.beginAll());
        }
        try (Fixture f = new Fixture()) {
            f.fence();
            f.fire(false);
            f.island.pacingGen++;
            f.pacer.reseed(f.runtime, f.island);
            var fresh = f.current();
            f.publish(TICK + 1);
            f.daemonPass();
            assertSame(fresh, f.current(), "the new pacing generation keeps its own ticket");
            assertEquals(1, f.beginAll());
        }
    }

    @Test
    void everyOtherRefusalKeepsTheClaimRetryCadence() throws Exception {
        Map<String, Consumer<Fixture>> cases = new LinkedHashMap<>();
        cases.put("clock already open", f -> {
            f.fence();
            f.publish(TICK + 1);
        });
        cases.put("no global fence", f -> f.island.announceClaimInterest());
        cases.put("Main service requested", f -> {
            f.fence();
            f.island.mainSyncWanted = true;
        });
        cases.put("sprinting island", f -> {
            f.fence();
            f.island.cells.add(1L);
            var sprint = new TemporalControl.Session("test-sprint");
            sprint.cells.add(1L);
            sprint.sprintRemaining.set(5L);
            f.runtime.temporalSessions.add(sprint);
        });
        cases.put("no landing gate", f -> {
            f.fence();
            LandingGate.install(null);
        });
        for (var each : cases.entrySet()) {
            try (Fixture f = new Fixture()) {
                each.getValue().accept(f);
                f.fire(false);
                assertTrue(f.current().fireAtNanos() <= System.nanoTime() + TemporalControl.Pacer.CLAIM_RETRY_NANOS,
                        each.getKey());
                assertTrue(f.clockWaiters().isEmpty(), each.getKey());
            }
        }
    }

    /**
     * One island that finished Main's published tick, with a due ticket. The pool has no workers and
     * the pacer no daemon: the test thread owns the pacer and runs its stages.
     */
    private static final class Fixture implements AutoCloseable {
        final TemporalControl.Pacer pacer = new TemporalControl.Pacer();
        final ServerLevel level = TickDomainsProductionPathTest.TestLevel.alloc();
        final RegionizedServer runtime = new RegionizedServer(level, new RegionGrid(3));
        final IslandRegistry.PIsland island = new IslandRegistry.PIsland(1L, TICK);
        final Object fenceReceipt = new Object();
        final Map<Field, Object> schedulerState = new LinkedHashMap<>();
        final Map<ServerLevel, RegionizedServer> levels;
        final LandingGate previousGate = LandingGate.active();
        final DelayQueue<TemporalControl.Pacer.Entry> queue;
        final Method fire = method(TemporalControl.Pacer.class, "fire", TemporalControl.Pacer.Entry.class);
        final Method pull = method(TemporalControl.Pacer.class, "pullReleasedClaimRetries");

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            levels = (Map<ServerLevel, RegionizedServer>) field(RegionScheduler.class, "PER_LEVEL").get(null);
            queue = (DelayQueue<TemporalControl.Pacer.Entry>) get(TemporalControl.Pacer.class, pacer, "queue");
            island.level = level;
            island.logicalTick = TICK;
            runtime.asyncActive = true;
            try {
                RegionWorkerPool pool = new RegionWorkerPool(1);
                set(RegionWorkerPool.class, pool, "running", true);
                set(RegionWorkerPool.class, pool, "accepting", true);
                install("pool", pool);
                install("transitionPool", null);
                install("orphanFatalFailure", null);
                install("server", null);
                install("active", true);
                install("accepting", true);
                install("lifecycleState", Arrays.stream(field(RegionScheduler.class, "lifecycleState")
                                .getType().getEnumConstants())
                        .filter(state -> ((Enum<?>) state).name().equals("RUNNING"))
                        .findFirst().orElseThrow());
                levels.put(level, runtime);
                LandingGate.install(allocate(LandingGate.class));
                MainClock.publishForTest(TICK, net.minecraft.util.Util.getNanos(), PERIOD);
                set(TemporalControl.Pacer.class, pacer, "thread", Thread.currentThread());
                pacer.ensure(runtime, island);
            } catch (Throwable failure) {
                close();
                throw failure;
            }
        }

        private void install(String name, Object value) throws Exception {
            Field field = field(RegionScheduler.class, name);
            schedulerState.put(field, field.get(null));
            field.set(null, value);
        }

        void fence() {
            runtime.installGlobalFenceIntent(fenceReceipt);
            island.unitClaim.set(true);
        }

        void releaseFence() {
            island.unitClaim.set(false);
            runtime.clearGlobalFenceIntent(fenceReceipt);
        }

        /** Main's publish as {@link MainClock#publish} orders it: the tick, then the waiters. */
        void publish(long tick) {
            MainClock.publishForTest(tick, net.minecraft.util.Util.getNanos(), PERIOD);
            pacer.mainTickPublished();
        }

        void daemonPass() throws Exception {
            invoke(pull, pacer);
        }

        /** The pacer drops an ineligible island's authority. */
        void cancel() {
            runtime.asyncActive = false;
            pacer.ensure(runtime, island);
            runtime.asyncActive = true;
        }

        /** The daemon's stage for the queued ticket, whose attempt must be refused. */
        void fire(boolean landing) throws Exception {
            var ticket = current();
            var entry = queue.stream().filter(e -> e.ticket == ticket).findFirst().orElseThrow();
            assertTrue(queue.remove(entry));
            assertTrue(entry.awaitAcceptedPublication());
            assertTrue(entry.state.begin(ticket));
            assertTrue(RegionScheduler.runPacerBodyIfCurrent(runtime, () -> {
                try {
                    entry.firedAttempt = landing ? TemporalControl.Pacer.landingFire(entry)
                            : (IslandTickUnit.AttemptReceipt) invoke(fire, pacer, entry);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            }));
            assertNull(entry.firedAttempt, "no unit may be admitted");
        }

        TemporalControl.Pacer.TicketState.Ticket current() throws Exception {
            var state = ((Map<?, ?>) get(TemporalControl.Pacer.class, pacer, "states")).get(island);
            return state == null ? null : (TemporalControl.Pacer.TicketState.Ticket)
                    get(TemporalControl.Pacer.TicketState.class, state, "current");
        }

        Map<?, ?> serviceWaiters() throws Exception {
            return (Map<?, ?>) get(TemporalControl.Pacer.class, pacer, "serviceWaiters");
        }

        int signals() throws Exception {
            return ((java.util.Queue<?>) get(TemporalControl.Pacer.class, pacer, "releasedClaims")).size();
        }

        Map<?, ?> clockWaiters() throws Exception {
            return (Map<?, ?>) get(TemporalControl.Pacer.class, pacer, "mainClockWaiters");
        }

        /** How many queue nodes could begin an attempt. */
        int beginAll() {
            int begun = 0;
            for (var entry : List.copyOf(queue)) if (entry.state.begin(entry.ticket)) begun++;
            return begun;
        }

        @Override
        public void close() throws Exception {
            levels.remove(level, runtime);
            LandingGate.install(previousGate);
            MainClock.resetForTest();
            for (var entry : schedulerState.entrySet()) entry.getKey().set(null, entry.getValue());
        }
    }
}
