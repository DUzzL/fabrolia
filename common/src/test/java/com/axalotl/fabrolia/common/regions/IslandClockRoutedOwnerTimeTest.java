package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The routed-island clock binding behind R4/R2 (night campaign 2026-11-18):
 * bound only for the body's duration, on the executing thread only, restored
 * on nesting and failure, and never a second {@link IslandClock#contextTime()}.
 */
class IslandClockRoutedOwnerTimeTest {

    @Test
    void bindingLastsExactlyForTheBodyAndRestoresTheOuterBinding() {
        assertEquals(-1L, IslandClock.routedOwnerTime());
        AtomicLong inner = new AtomicLong();
        AtomicLong outerAfterInner = new AtomicLong();
        assertTrue(IslandClock.callWithRoutedOwnerTime(101L, () -> {
            assertEquals(101L, IslandClock.routedOwnerTime());
            assertFalse(IslandClock.callWithRoutedOwnerTime(102L, () -> {
                inner.set(IslandClock.routedOwnerTime());
                return false;
            }));
            outerAfterInner.set(IslandClock.routedOwnerTime());
            return true;
        }));
        assertEquals(102L, inner.get());
        assertEquals(101L, outerAfterInner.get());
        assertEquals(-1L, IslandClock.routedOwnerTime(), "no binding survives its body");
    }

    @Test
    void aWallClockRouterBindsNothing() {
        assertTrue(IslandClock.callWithRoutedOwnerTime(-1L, () -> {
            assertEquals(-1L, IslandClock.routedOwnerTime());
            return true;
        }));
        IslandClock.callWithRoutedOwnerTime(7L, () -> {
            IslandClock.callWithRoutedOwnerTime(-1L, () -> {
                assertEquals(7L, IslandClock.routedOwnerTime(),
                        "an unbound nested body keeps the enclosing routed clock");
                return true;
            });
            return true;
        });
    }

    @Test
    void bodyFailureEscapesUnchangedAndClearsTheBinding() {
        IllegalStateException failure = new IllegalStateException("body");
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> IslandClock.callWithRoutedOwnerTime(55L, () -> {
                    throw failure;
                })));
        assertEquals(-1L, IslandClock.routedOwnerTime());
    }

    @Test
    void bindingIsConfinedToTheExecutingThreadAndIsNotAContextClock() throws Exception {
        AtomicLong other = new AtomicLong(Long.MIN_VALUE);
        IslandClock.callWithRoutedOwnerTime(900L, () -> {
            // Main's world effects keep W: the caller-clock resolvers stay global.
            assertEquals(-1L, IslandClock.contextTime());
            assertNull(TimerClocks.currentBasis());
            Thread reader = new Thread(() -> other.set(IslandClock.routedOwnerTime()));
            reader.start();
            try {
                reader.join();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return true;
        });
        assertEquals(-1L, other.get(), "another thread never sees Main's routed binding");
    }

    /** A packet or a tick function at the head of unit 200: vanilla has not advanced its game time yet. */
    @Test
    void aBodyFromAheadOfTheTickReadsAndCountsFromTheTickBefore() {
        assertTrue(IslandClock.callWithRoutedOwnerTime(200L, true, () -> {
            assertEquals(199L, IslandClock.routedOwnerTime());
            assertEquals(200L, IslandClock.routedOwnerTick());
            assertTrue(IslandClock.mainBeforeTick());
            assertEquals(199L, IslandClock.delayBase(200L), "the routing island is in that unit, others can have run it");
            assertEquals(199L, IslandClock.delayBase(201L));
            assertEquals(199L, IslandClock.delayBase(199L), "an island that enters the tick next");
            assertEquals(196L, IslandClock.delayBase(196L), "an island that is behind");
            assertEquals(5_000L, IslandClock.delayBase(5_000L), "a timeline of its own");
            return true;
        }));
        IslandClock.callWithRoutedOwnerTime(200L, () -> {
            assertFalse(IslandClock.mainBeforeTick());
            assertEquals(200L, IslandClock.delayBase(200L), "a command block belongs into its tick");
            return true;
        });
        assertEquals(200L, IslandClock.delayBase(200L), "Main's own work");
    }

    @Test
    void theTickFunctionsOfAnotherTickRunOnTheirOwnTime() throws Exception {
        IslandClock.callWithRoutedOwnerTime(200L, () -> {
            assertEquals("199 true", IslandClock.callBeforeTick(null,
                    () -> IslandClock.routedOwnerTime() + " " + IslandClock.mainBeforeTick()));
            assertEquals(200L, IslandClock.routedOwnerTime(), "the timer queue's loops come after the clock");
            assertThrows(IllegalStateException.class, () -> IslandClock.callBeforeTick(null, () -> {
                throw new IllegalStateException("line");
            }));
            assertFalse(IslandClock.mainBeforeTick());
            return true;
        });

        EpochDomain domain = new EpochDomain();
        domain.unitGameTime = 200L;
        AtomicReference<String> seen = new AtomicReference<>();
        RegionWorkerThread worker = new RegionWorkerThread(() -> {
            ((RegionWorkerThread) Thread.currentThread()).currentDomain = domain;
            String inside = IslandClock.callBeforeTick(null, () -> IslandClock.gameTime() + " " + IslandClock.contextTime()
                    + " " + IslandClock.beforeTick());
            seen.set(inside + ", then " + IslandClock.gameTime() + " " + IslandClock.beforeTick());
        }, "clock-test");
        worker.start();
        worker.join(5_000L);
        assertEquals("199 200 1, then 200 0", seen.get());
    }

    /** {@code schedule} on Main, whose timers of tick {@code wall} have run. */
    @Test
    void aScheduledFunctionCountsFromTheTickOfTheIsland() {
        assertEquals(200L, IslandClock.scheduleBase(200L, 1), "no island's command");
        assertEquals(List.of(200L, 200L, 200L), bases(200L, false, 200L), "an island in Main's tick");
        assertEquals(List.of(201L, 200L, 200L), bases(200L, false, 201L), "due in 202 at the earliest, else as in vanilla");
        assertEquals(List.of(204L, 203L, 200L), bases(200L, false, 204L));
        assertEquals(List.of(205L, 205L, 205L), bases(200L, false, 205L), "overloaded: it does not catch up");
        assertEquals(List.of(150L, 150L, 150L), bases(200L, false, 150L), "ahead of Main");
        assertEquals(List.of(200L, 199L, 199L), bases(200L, true, 200L), "a function ahead of the tick");
    }

    /** The bases of delays 1, 2 and 10. */
    private static List<Long> bases(long island, boolean before, long wall) {
        List<Long> out = new ArrayList<>();
        IslandClock.callWithRoutedOwnerTime(island, before, () -> {
            for (int delay : new int[]{1, 2, 10}) out.add(IslandClock.scheduleBase(wall, delay));
            return true;
        });
        return out;
    }
}
