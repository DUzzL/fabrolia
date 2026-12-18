package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.testsupport.TestSources.commonRegionsSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.commonSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vanilla catches up a stall below its two-second skip by running the missed ticks back to back,
 * every level in each. Main's catch-up must not run ahead of the islands it paces: a Nether loader
 * cart otherwise crossed a dozen Main ticks late and the PORTAL ticket it renews ran out on Main's
 * clock (world eater report, 2026-12-18).
 */
class MainClockCatchUpTest {
    private static final long PERIOD = 50_000_000L;

    @Test
    void mainWaitsForEveryIslandThatKeepsPace() {
        assertTrue(MainClock.trails(99, 2_000_000L, 100, PERIOD), "one tick behind, cheap unit");
        assertTrue(MainClock.trails(90, 2_000_000L, 100, PERIOD),
                "an island behind for another reason runs its late units back to back; Main waits for them");
        assertTrue(MainClock.trails(99, 0L, 100, PERIOD), "a newborn island without a measured unit");
        assertFalse(MainClock.trails(100, 2_000_000L, 100, PERIOD), "finished Main's tick");
        assertFalse(MainClock.trails(101, 2_000_000L, 100, PERIOD), "ahead (a sprinting island)");
        assertFalse(MainClock.trails(99, PERIOD, 100, PERIOD),
                "a unit of a full period cannot keep pace on schedule either: it lags as before");
    }

    @Test
    void theWaitIsBoundedByOnePeriodFromTheTickStart() throws Exception {
        String clock = commonRegionsSource("MainClock.java");
        String wait = section(clock, "public static boolean awaitsIslands(MinecraftServer server) {",
                "public static boolean awaitingIslands() {");
        int off = wait.indexOf("if (!ENABLED || p == null || TemporalControl.manuallyDriven(server)) return endLeadWait(now);");
        int bound = wait.indexOf("if (now - (tickStartNanos + p.period) >= 0L) {", off);
        int trails = wait.indexOf("if (!islandTrails(server, p.tick, p.period)) return endLeadWait(now);", bound);
        int served = wait.indexOf("RegionScheduler.repeatPostTickBoundary(server);", trails);
        assertTrue(off > 0, "freeze, step and the sprint lockstep drive the islands themselves");
        assertTrue(bound > off,
                "at most one tick period from the tick's start: on schedule that is the due time, so Main never "
                        + "waits past its schedule");
        assertTrue(trails > bound && served > trails,
                "while it waits, Main serves the post-tick boundary as a held tick does");
        String islands = section(clock, "private static boolean islandTrails(", "static boolean trails(");
        assertTrue(islands.contains("rs.islandRegistry.identitySnapshot()"), "the committed island set");
        assertTrue(islands.contains("TemporalControl.pacedNormally(rs, island)"),
                "only islands Main's clock paces: no coherent pin, no local sprint, no retired island");
    }

    @Test
    void theTickStartIsNotedBeforeVanillasTick() throws Exception {
        String mixin = commonSource("mixin/server/MinecraftServerMixin.java");
        String tick = section(mixin, "private void fabrolia$drainDeferredLifecycleAfterTickServer(",
                "RegionScheduler.drainDeferredLifecycleTransitionsAtPostTickBoundary(server);");
        int noted = tick.indexOf("MainClock.noteTickStart();");
        int ran = tick.indexOf("original.call(server, haveTime);", noted);
        assertTrue(noted > 0 && ran > noted, "the bound counts from the start of tickServer");
    }
}
