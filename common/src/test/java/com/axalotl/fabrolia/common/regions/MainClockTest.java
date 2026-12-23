package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * FIX11 c3 (A): Main's game time bounds the island clocks. An island never starts a unit of a tick
 * Main has not published, its deadlines lie on Main's tick grid (also while it is behind), and a
 * landing boundary is the deadline of the write's tick on that grid.
 */
class MainClockTest {
    private static final long MS = 1_000_000L;
    private static final long P = 50 * MS;
    /** Main's due time of tick 101 at the publish of tick 100. */
    private static final long DUE_101 = 5_000_000 * MS;

    @BeforeEach
    void enabled() {
        assumeTrue(MainClock.ENABLED, "Main clock on (default)");
        MainClock.resetForTest();
    }

    @AfterEach
    void reset() {
        MainClock.resetForTest();
    }

    private static IslandRegistry.PIsland island(long completed) {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(7L, 0L);
        island.logicalTick = completed;
        return island;
    }

    @Test
    void beforeTheFirstPublishNothingIsGatedAndTheWallRuleApplies() {
        IslandRegistry.PIsland island = island(500);
        assertTrue(MainClock.open(island));
        assertFalse(MainClock.holds(island));
        assertEquals(0L, MainClock.gate(island, 1L));
        assertEquals(42L, MainClock.deadlineAfter(500, 42L), "fallback: the wall-grid deadline");
        assertEquals(0L, MainClock.boundaryOf(501), "no boundary on Main's grid yet");
        assertFalse(OrderIds.islandsOnMainClock(), "catch-up keeps the c2 wall rule");
        assertFalse(IslandTickUnit.catchUp(2_000 * MS + 1, P));
    }

    @Test
    void anIslandNeverStartsAUnitOfATickMainHasNotPublished() {
        MainClock.publishForTest(100, DUE_101, P);
        IslandRegistry.PIsland done99 = island(99);
        IslandRegistry.PIsland done100 = island(100);
        assertTrue(MainClock.open(done99), "unit 100 of published tick 100 may run");
        assertFalse(MainClock.open(done100), "unit 101 waits for Main's tick 101");
        assertTrue(MainClock.holds(done100));
        long gated0 = MainClock.GATED.sum();
        long waits0 = MainClock.WAITS.sum();
        long now = 9 * MS;
        assertEquals(MainClock.RETRY_NANOS, MainClock.gate(done100, now));
        assertEquals(now, done100.mainClockWaitSince);
        assertEquals(MainClock.RETRY_NANOS, MainClock.gate(done100, now + MS), "still waiting");
        assertEquals(now, done100.mainClockWaitSince, "the wait keeps its start");
        assertEquals(gated0 + 2, MainClock.GATED.sum());
        MainClock.publishForTest(101, DUE_101 + P, P);
        assertEquals(0L, MainClock.gate(done100, now + 3 * MS));
        assertEquals(0L, done100.mainClockWaitSince);
        assertEquals(waits0 + 1, MainClock.WAITS.sum(), "one wait, timed once");
        assertTrue(MainClock.WAIT_MAX_NANOS.get() >= 3 * MS);
    }

    @Test
    void deadlinesLieOnMainsGridAndKeepTheTickAlsoWhenBehind() {
        MainClock.publishForTest(100, DUE_101, P);
        assertTrue(OrderIds.islandsOnMainClock() || !OrderIds.ENABLED);
        assertEquals(DUE_101, MainClock.deadlineAfter(100, -1L), "after unit 100: Main's due time of 101");
        long catchUp0 = MainClock.CATCH_UP_UNITS.sum();
        // Behind Main's tick: the deadline is the due time of the island's next tick, in the past
        // (due at once), never "now" ("now" can lie at or past a landing boundary of a later tick).
        assertEquals(DUE_101 - P, MainClock.deadlineAfter(99, -1L));
        assertEquals(DUE_101 - 4 * P, MainClock.deadlineAfter(96, -1L));
        assertEquals(catchUp0 + 2, MainClock.CATCH_UP_UNITS.sum());
        assertTrue(MainClock.BEHIND_MAX.get() >= 4);
        for (long tick = 90; tick <= 105; tick++) {
            assertEquals(MainClock.deadlineAfter(tick - 1, -1L), MainClock.boundaryOf(tick),
                    "the landing boundary of a tick is the deadline its unit carries");
        }
    }

    @Test
    void aBehindIslandIsIncompleteNeverPassedAtALandingOfMainsTick() {
        MainClock.publishForTest(100, DUE_101, P);
        // A tail write between Main's ticks 100 and 101 lands at the boundary of tick 101.
        long boundary = MainClock.boundaryOf(101);
        LandingGate.Island behind = new LandingGate.Island();
        long next = MainClock.deadlineAfter(97, -1L);
        behind.started = MainClock.boundaryOf(97);
        assertEquals(LandingGate.INCOMPLETE, LandingGate.classify(behind, next, false, false, boundary),
                "Main waits for units 98..100 of a behind island");
        LandingGate.Island current = new LandingGate.Island();
        current.started = MainClock.boundaryOf(100);
        assertEquals(LandingGate.COMPLETE,
                LandingGate.classify(current, MainClock.deadlineAfter(100, -1L), false, false, boundary));
        // A head write of tick 101 (before Main publishes it) lands at the same boundary; unit 101
        // cannot have started, so no island is ever PASSED by the Main clock's own pacing.
        assertFalse(MainClock.open(island(100)));
    }

    @Test
    void anOverloadedIslandCatchesUpTowardMainsTickNotTheWallClock() {
        MainClock.publishForTest(100, DUE_101, P);
        assertTrue(IslandTickUnit.catchUp(10_000 * MS, P) || !OrderIds.ENABLED,
                "no skip to the wall clock on Main's clock");
        assertTrue(IslandTickUnit.wallCatchUp(2_000 * MS, P));
        assertFalse(IslandTickUnit.wallCatchUp(2_000 * MS + 1, P), "the c2 rule stays for the fallback");
        // Catch-up ends at Main's tick: unit 101 is gated until Main publishes it.
        assertFalse(MainClock.open(island(100)));
    }

    @Test
    void independentRatesKeepTheirOwnDeadlinesEvenWhenMainIsAhead() {
        MainClock.publishForTest(100, DUE_101, P);
        var slow = island(50);
        var fast = island(100);
        assertEquals(DUE_101 + P, OrderIds.completionDeadline(slow, 50, DUE_101 + P, DUE_101, 2 * P, false));
        assertFalse(IslandTickUnit.catchUp(60_000 * MS, 2 * P), "a long freeze is not a backlog on a slower grid");
        assertFalse(MainClock.open(fast), "a shorter period must not run a tick before Main publishes it");
        assertEquals(DUE_101, OrderIds.completionDeadline(fast, 100, DUE_101 + P / 2, DUE_101, P / 2, false));
        assertEquals(DUE_101, OrderIds.completionDeadline(island(100), 100, DUE_101 + P, DUE_101, P, false));
    }

    @Test
    void wiring() throws Exception {
        String gate = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/LandingGate.java"));
        int published = gate.indexOf("public static void levelPublished(ServerLevel level)");
        assertTrue(published > 0);
        String body = gate.substring(published, gate.indexOf("\n    }", published));
        assertTrue(body.indexOf("gate.afterWorldClock();") < body.indexOf("MainClock.publish(level.getServer(), time);"),
                "Main publishes its tick at the level's tickPending, after the head writes");
        assertTrue(gate.contains("long onMain = MainClock.boundaryOf(tick);"), "landing on Main's grid");
        assertTrue(gate.contains("boolean onMainsClock = MainClock.paces(rs, island);"), "and by its ticks");
        assertTrue(gate.contains("IslandTickUnit.wallCatchUp(end - kept, tickNanos)"), "keepPhase: wall rule");
        String pacer = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/TemporalControl.java"));
        int fire = pacer.indexOf("private IslandTickUnit.AttemptReceipt fireLanding(Entry e)");
        int clock = pacer.indexOf("long wait = MainClock.gate(e.island, now);", fire);
        int admit = pacer.indexOf("gate.admit(OrderIds.landing(e.island)", fire);
        assertTrue(fire > 0 && clock > fire && admit > clock, "the Main clock gates before admission");
        String landing = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/mixin/orderid/IslandUnitLandingMixin.java"));
        assertTrue(landing.contains("OrderIds.completionDeadline(island, nextLogicalTick, next, end, tickNanos, chain)"));
        String clockSrc = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/MainClock.java"));
        int publish = clockSrc.indexOf("static void publish(MinecraftServer server, long gameTime)");
        int handOff = clockSrc.indexOf("IslandBlockEvents.handOffAtPublish(server, gameTime);", publish);
        int set = clockSrc.indexOf("published = new Published(gameTime", publish);
        assertTrue(publish > 0 && handOff > publish && set > handOff,
                "queued island block events reach their islands before any island may start the tick");
        int fold = clockSrc.indexOf("IslandBlockEntityTicks.foldAtPublish(server);", publish);
        assertTrue(fold > publish && set > fold,
                "block entities Main registered reach the island cell index before any island may start the tick");
        String events = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/IslandBlockEvents.java"));
        int handOffAt = events.indexOf("static void handOffAtPublish(");
        String handOffBody = events.substring(handOffAt, events.indexOf("\n    }\n", handOffAt));
        assertTrue(handOffBody.contains("owner.logicalTick != tick - 1") && handOffBody.contains("owner.unitClaim.get()"),
                "only to an idle island that completed the tick before");
    }
}
