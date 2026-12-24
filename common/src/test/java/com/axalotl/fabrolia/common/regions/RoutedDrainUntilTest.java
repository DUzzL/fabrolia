package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 26.4 (18.14 items 4 and 5): the budgeted drain step of Main's bounded waits
 * ({@link IslandCommands#drainRoutedBatchUntil}, the step of {@code LandingGate}'s W2 sync and of the
 * player-order waits), executed on real routed bodies in the routed queue. No level is published, so
 * the drain needs no fence (as on a server whose islands are not running): the test pins the deadline
 * rules, not the fence.
 */
class RoutedDrainUntilTest {
    private static final long MS = 1_000_000L;

    private Queue<Object> routed;
    private Constructor<?> routedCmd;
    private Constructor<?> routedResult;
    private Method isDone;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        assertTrue(RegionScheduler.publishedLevels().isEmpty() || !IslandCommands.requiresMainFence(),
                "the test runs the unfenced drain");
        Field f = IslandCommands.class.getDeclaredField("ROUTED");
        f.setAccessible(true);
        routed = (Queue<Object>) f.get(null);
        assertTrue(routed.isEmpty(), "no routed body left by another test");
        Class<?> cmd = Class.forName(IslandCommands.class.getName() + "$RoutedCmd");
        Class<?> result = Class.forName(IslandCommands.class.getName() + "$RoutedResult");
        routedCmd = cmd.getDeclaredConstructor(IslandCommands.Invocation.class, BooleanSupplier.class, result,
                Runnable.class, long.class, boolean.class, IslandRegistry.PIsland.class, Thread.class);
        routedCmd.setAccessible(true);
        routedResult = result.getDeclaredConstructor();
        routedResult.setAccessible(true);
        isDone = result.getDeclaredMethod("isDone");
        isDone.setAccessible(true);
    }

    @AfterEach
    void tearDown() {
        // Leave nothing queued for other tests.
        IslandCommands.drainRoutedBatchUntil(System.nanoTime() + 10_000 * MS);
        assertTrue(routed.isEmpty());
    }

    private Object enqueue(String name, List<String> ran, long busyNanos) throws Exception {
        IslandCommands.Invocation inv = new IslandCommands.Invocation("island_task", -1, name);
        Object fut = routedResult.newInstance();
        BooleanSupplier body = () -> {
            ran.add(name);
            long end = System.nanoTime() + busyNanos;
            while (System.nanoTime() < end) Thread.onSpinWait();
            return true;
        };
        Object cmd = routedCmd.newInstance(inv, body, fut, (Runnable) () -> { }, -1L, false, null, null);
        routed.add(cmd);
        return fut;
    }

    private boolean done(Object fut) throws Exception {
        return (boolean) isDone.invoke(fut);
    }

    @Test
    void nestedDrainCanCompleteTheNextRiddenReceiptBeforeTheOuterIteratorReturnsIt() throws Exception {
        List<String> ran = new ArrayList<>();
        var first = new IslandRegistry.PIsland(601, 0);
        var second = new IslandRegistry.PIsland(602, 0);
        var ready = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        Thread waiter = Thread.ofPlatform().start(() -> {
            for (var island : List.of(first, second)) {
                island.unitClaim.set(true);
                island.noteClaim("nested drain");
            }
            ready.countDown();
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                for (var island : List.of(first, second)) {
                    island.clearClaim();
                    island.unitClaim.set(false);
                }
            }
        });
        try {
            assertTrue(ready.await(2, java.util.concurrent.TimeUnit.SECONDS));
            for (var island : List.of(first, second)) {
                var inv = new IslandCommands.Invocation("entity_tick", island.id, "ridden tree");
                inv.riddenLend = true;
                inv.observesPlayers = 2;
                inv.movesPlayers = 2;
                BooleanSupplier body = () -> {
                    ran.add("run " + island.id);
                    if (island == first) IslandCommands.drainRoutedBatch();
                    ran.add("done " + island.id);
                    return true;
                };
                routed.add(routedCmd.newInstance(inv, body, routedResult.newInstance(), null, 0L, false,
                        island, waiter));
            }
            IslandCommands.drainRoutedBatch();
            assertEquals(List.of("run 601", "run 602", "done 602", "done 601"), ran);
            assertTrue(routed.isEmpty());
        } finally {
            release.countDown();
            waiter.join(2000);
            assertFalse(waiter.isAlive());
        }
    }

    @Test
    void aStepWhoseDeadlinePassedRunsNothing() throws Exception {
        List<String> ran = new ArrayList<>();
        Object a = enqueue("a", ran, 0);
        Object b = enqueue("b", ran, 0);
        IslandCommands.drainRoutedBatchUntil(System.nanoTime() - 1);
        assertEquals(List.of(), ran);
        assertEquals(2, routed.size());
        assertFalse(done(a) || done(b));
    }

    @Test
    void theBodiesRunInQueueOrderAndCompleteAfterTheStep() throws Exception {
        List<String> ran = new ArrayList<>();
        Object a = enqueue("a", ran, 0);
        Object b = enqueue("b", ran, 0);
        Object c = enqueue("c", ran, 0);
        long executed = IslandCommands.BOUNDED_EXECUTED.sum();
        IslandCommands.drainRoutedBatchUntil(System.nanoTime() + 1_000 * MS);
        assertEquals(List.of("a", "b", "c"), ran);
        assertTrue(routed.isEmpty());
        assertTrue(done(a) && done(b) && done(c), "every waiter's future completes");
        assertEquals(executed + 3, IslandCommands.BOUNDED_EXECUTED.sum());
    }

    @Test
    void aBodyThatRunsPastTheDeadlineIsTheLastOfTheStep() throws Exception {
        // The first body starts before the deadline and ends after it; the step overshoots by that
        // body only, and the rest stay queued for the next drain.
        List<String> ran = new ArrayList<>();
        Object slow = enqueue("slow", ran, 5 * MS);
        Object next = enqueue("next", ran, 0);
        Object last = enqueue("last", ran, 0);
        long stops = IslandCommands.BOUNDED_DEADLINE_STOPS.sum();
        long start = System.nanoTime();
        long deadline = start + 2 * MS;
        IslandCommands.drainRoutedBatchUntil(deadline);
        long end = System.nanoTime();
        assertEquals(List.of("slow"), ran);
        assertTrue(done(slow));
        assertFalse(done(next) || done(last));
        assertEquals(2, routed.size());
        assertEquals(stops + 1, IslandCommands.BOUNDED_DEADLINE_STOPS.sum(), "counted");
        assertTrue(end - start >= 5 * MS, "the started body ran to its end");
        // The next step runs the rest, in order.
        IslandCommands.drainRoutedBatchUntil(System.nanoTime() + 1_000 * MS);
        assertEquals(List.of("slow", "next", "last"), ran);
        assertTrue(done(next) && done(last));
    }

    @Test
    void anEmptyQueueReturnsAtOnce() {
        long executed = IslandCommands.BOUNDED_EXECUTED.sum();
        long stops = IslandCommands.BOUNDED_DEADLINE_STOPS.sum();
        IslandCommands.drainRoutedBatchUntil(System.nanoTime() + 1_000 * MS);
        assertEquals(executed, IslandCommands.BOUNDED_EXECUTED.sum());
        assertEquals(stops, IslandCommands.BOUNDED_DEADLINE_STOPS.sum());
    }
}
