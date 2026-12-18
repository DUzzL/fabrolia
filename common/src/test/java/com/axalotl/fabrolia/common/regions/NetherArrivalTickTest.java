package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.testsupport.TestSources.commonRegionsSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vanilla ticks the levels one after another and teleports inside the source's tick: a cart that
 * leaves the Nether in tick S enters an Overworld that has already run S. A Nether body waits until
 * its destination islands have run that tick, so a loader cart no longer crosses one tick early
 * (world eater report, 2026-12-18).
 */
class NetherArrivalTickTest {
    private static final int OVERWORLD = 0;
    private static final int NETHER = 1;

    @Test
    void netherToOverworldWaitsForTheSourceTick() {
        assertEquals(100L, NetherPortalTransfers.destinationRunsThrough(OVERWORLD, NETHER, 100L, 100L),
                "the Overworld has run S before the Nether's S: the cart first ticks there in S + 1");
    }

    @Test
    void overworldToNetherWaitsForTheTickBefore() {
        assertEquals(99L, NetherPortalTransfers.destinationRunsThrough(NETHER, OVERWORLD, 100L, 100L),
                "the Nether runs S after the Overworld's S: the cart already ticks there in S");
    }

    @Test
    void neverPastMainsTick() {
        assertEquals(99L, NetherPortalTransfers.destinationRunsThrough(OVERWORLD, NETHER, 100L, 99L),
                "an island cannot run past Main's tick, and Main holds its next tick for the queued cohort");
    }

    @Test
    void unknownInputsWaitForNothing() {
        assertEquals(Long.MIN_VALUE, NetherPortalTransfers.destinationRunsThrough(OVERWORLD, NETHER, 100L, Long.MIN_VALUE),
                "no published Main tick");
        assertEquals(Long.MIN_VALUE, NetherPortalTransfers.destinationRunsThrough(-1, NETHER, 100L, 100L),
                "a destination level the server does not tick");
        assertEquals(Long.MIN_VALUE, NetherPortalTransfers.destinationRunsThrough(OVERWORLD, -1, 100L, 100L),
                "a source level the server does not tick");
        assertEquals(Long.MIN_VALUE, NetherPortalTransfers.destinationRunsThrough(OVERWORLD, NETHER, -1L, 100L),
                "an unknown source tick");
    }

    @Test
    void aBodyChecksBeforeAndUnderItsClaims() throws Exception {
        String transfers = commonRegionsSource("NetherPortalTransfers.java");
        String attempt = section(transfers,
                "private static boolean tryCohort(NetherSourceCohorts.Cohort<Transfer> cohort, boolean quiescent) {",
                "private static final class Transfer {");
        int before = attempt.indexOf("if (awaitsDestinationTick(live, footprint, null)) return false;");
        int claims = attempt.indexOf("claims = Claims.tryAcquire(footprint, quiescent);", before);
        int under = attempt.indexOf("if (!quiescent && awaitsDestinationTick(live, footprint, claims)) return false;", claims);
        int body = attempt.indexOf("transfer.execute(scope);", under);
        assertTrue(before > 0 && claims > before && under > claims && body > under,
                "the first check spares the claim of the island the body waits for; the second runs on "
                        + "settled owners; only then does the body add the arrival");
        int quiescentOnly = attempt.lastIndexOf("if (!quiescent) {", before);
        assertTrue(quiescentOnly > 0 && quiescentOnly < before,
                "Main's quiescent and compatibility attempts own every island: nothing runs to wait for");
    }

    @Test
    void theIslandWaitedForGetsNoPrelude() throws Exception {
        String transfers = commonRegionsSource("NetherPortalTransfers.java");
        String prelude = section(transfers, "private static void publishPrelude(List<Transfer> items) {",
                "private static void clearPrelude(Transfer token) {");
        assertTrue(prelude.contains("long through = transfer.destinationRunsThrough();")
                        && prelude.contains("if (owner != null && !owner.retired && !behind(owner, destination, through))"),
                "a prelude stops its owner's next unit, which is the unit the body waits for");
    }

    @Test
    void onlyIslandsThatRunOnTheirOwnAreWaitedFor() throws Exception {
        String transfers = commonRegionsSource("NetherPortalTransfers.java");
        String behind = section(transfers,
                "private static boolean behind(IslandRegistry.PIsland owner, ServerLevel destination, long through) {",
                "private static boolean awaitsDestinationTick(");
        assertTrue(behind.contains("owner.domainLevel() != destination")
                        && behind.contains("owner.logicalTick >= through")
                        && behind.contains("MainClock.keepsPace(owner)")
                        && behind.contains("TemporalControl.pacedNormally(RegionScheduler.forLevel(destination), owner)"),
                "only destination-level islands the pacer drives and that keep Main's pace, as Main's lead wait");
        String pace = section(commonRegionsSource("MainClock.java"),
                "static boolean keepsPace(IslandRegistry.PIsland island) {", "static boolean open(");
        assertTrue(pace.contains("p != null && island.costNanos < p.period"),
                "an island whose units take a tick period or more lags as before");
        String rule = section(transfers, "long destinationRunsThrough() {", "void noteDueWait() {");
        assertTrue(rule.contains("!MainClock.ENABLED") && rule.contains("sourceDomain.owner == null")
                        && rule.contains("TemporalControl.manuallyDriven(current)")
                        && rule.contains("!current.tickRateManager().runsNormally()")
                        && rule.contains("MainClock.tick()"),
                "no wait without the Main clock, for the wall lane, or while the tick manager drives the islands");
    }
}
