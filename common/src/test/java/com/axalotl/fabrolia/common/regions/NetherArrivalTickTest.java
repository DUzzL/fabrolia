package com.axalotl.fabrolia.common.regions;

import net.minecraft.util.TimeSource;
import net.minecraft.util.Util;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static com.axalotl.fabrolia.common.testsupport.TestSources.commonRegionsSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vanilla ticks the levels one after another and teleports inside the source's tick: a cart that
 * leaves the Nether in tick S enters an Overworld that has already run S. A Nether body waits until
 * its destination islands have run that tick, so a loader cart no longer crosses one tick early
 * (world eater report, 2026-12-18).
 */
@Isolated
class NetherArrivalTickTest {
    private static final int OVERWORLD = 0;
    private static final int NETHER = 1;

    @Test
    void netherToOverworldWaitsForTheSourceTick() {
        assertEquals(100L, NetherPortalTransfers.destinationRunsThrough(OVERWORLD, NETHER, 100L, 100L, false),
                "the Overworld has run S before the Nether's S: the cart first ticks there in S + 1");
    }

    @Test
    void overworldToNetherWaitsForTheTickBefore() {
        assertEquals(99L, NetherPortalTransfers.destinationRunsThrough(NETHER, OVERWORLD, 100L, 100L, false),
                "the Nether runs S after the Overworld's S: a lower bound, the arrival must not land before S - 1");
    }

    @Test
    void aPlayerCrossesAfterEveryLevel() {
        assertEquals(100L, NetherPortalTransfers.destinationRunsThrough(NETHER, OVERWORLD, 100L, 100L, true),
                "ServerPlayer.doTick runs in the connection tick after every level: the Nether has run S too");
        assertEquals(100L, NetherPortalTransfers.destinationRunsThrough(OVERWORLD, NETHER, 100L, 100L, true),
                "Nether to Overworld is the same for a player");
    }

    @Test
    void theFuseOfThePortalContactIsForACopyWithItsFirstTickStillAhead() {
        assertTrue(NetherPortalTransfers.keepsFuse(OVERWORLD, NETHER, 100L, 100L),
                "vanilla's Overworld has run S before the copy comes: its fuse goes down first in S + 1, as here");
        assertFalse(NetherPortalTransfers.keepsFuse(NETHER, OVERWORLD, 100L, 100L),
                "vanilla's copy ticks in the Nether in S, this one comes after that tick");
        assertTrue(NetherPortalTransfers.keepsFuse(NETHER, OVERWORLD, 99L, 100L), "the island runs S with the copy");
        assertFalse(NetherPortalTransfers.keepsFuse(NETHER, OVERWORLD, Long.MAX_VALUE, 100L), "nobody's chunk");
    }

    @Test
    void neverPastMainsTick() {
        assertEquals(99L, NetherPortalTransfers.destinationRunsThrough(OVERWORLD, NETHER, 100L, 99L, false),
                "an island cannot run past Main's tick, and Main holds its next tick for the queued cohort");
    }

    @Test
    void unknownInputsWaitForNothing() {
        assertEquals(Long.MIN_VALUE, NetherPortalTransfers.destinationRunsThrough(OVERWORLD, NETHER, 100L, Long.MIN_VALUE, false),
                "no published Main tick");
        assertEquals(Long.MIN_VALUE, NetherPortalTransfers.destinationRunsThrough(-1, NETHER, 100L, 100L, false),
                "a destination level the server does not tick");
        assertEquals(Long.MIN_VALUE, NetherPortalTransfers.destinationRunsThrough(OVERWORLD, -1, 100L, 100L, false),
                "a source level the server does not tick");
        assertEquals(Long.MIN_VALUE, NetherPortalTransfers.destinationRunsThrough(OVERWORLD, NETHER, -1L, 100L, false),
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
    void theIslandWaitedForRunsUpToTheTickUnderItsPrelude() throws Exception {
        String transfers = commonRegionsSource("NetherPortalTransfers.java");
        String prelude = section(transfers, "private static void publishPrelude(List<Transfer> items) {",
                "private static void clearPrelude(Transfer token) {");
        int through = prelude.indexOf("long through = transfer.dueThrough(now);");
        int every = prelude.indexOf("desired.put(owner, Boolean.TRUE);", through);
        int allowed = prelude.indexOf(
                "if (behind(owner, destination, through, false, true)) allowance.merge(owner, through, Math::min);", every);
        int published = prelude.indexOf("token.preludeAllowance =", allowed);
        int seen = prelude.indexOf("PRELUDES.computeIfAbsent(owner,", published);
        assertTrue(through > 0 && every > through && allowed > every && published > allowed && seen > published,
                "every owner gets the prelude; the island waited for may run up to the tick, and the token "
                        + "carries that before an owner can see it");
        String blocks = section(transfers, "static boolean blocksAutonomousUnit(IslandRegistry.PIsland owner) {",
                "private static void publishPrelude(");
        assertTrue(blocks.contains("long next = owner.logicalTick + 1L;")
                        && blocks.contains("Long through = token.preludeAllowance.get(owner);")
                        && blocks.contains("if (through == null || next > through) return true;"),
                "the unit after the tick waited for stays stopped until the body has added the arrival");
    }

    @Test
    void theWaitOutlastsTheRebuildThatMainRunsOnceItsNextTickIsDue() throws Exception {
        var originalClock = (TimeSource.NanoTimeSource) field(Util.class, "timeSource").get(null);
        AtomicLong schedule = new AtomicLong();
        try {
            MainClock.publishForTest(100L, 50_000L, 50_000L);
            Util.setTimeSource(schedule::get);
            assertWait(schedule, 1_000L, 1_000_000L, 99_000L, "schedule behind elapsed");
            assertWait(schedule, 49_000L, -1_000_000L, 51_000L, "schedule ahead of elapsed");
            assertWait(schedule, 70_000L, 1_000L, 50_000L, "Main is late already");
            schedule.set(-1_000_000L);
            var stalledClock = MainClock.rebuildWait(7L, () -> 1_000L);
            assertFalse(stalledClock.expired(100_999L));
            assertTrue(stalledClock.expired(101_000L), "a stalled schedule cannot extend the elapsed cap");
        } finally {
            Util.setTimeSource(originalClock);
            MainClock.resetForTest();
        }
        var noMainTick = MainClock.rebuildWait(7L, () -> 1_000L);
        assertFalse(noMainTick.expired(1_006L));
        assertTrue(noMainTick.expired(1_007L), "no Main tick published");
    }

    private static void assertWait(AtomicLong schedule, long scheduleStart, long elapsedStart,
                                   long delay, String description) {
        schedule.set(scheduleStart);
        var wait = MainClock.rebuildWait(7L, () -> elapsedStart);
        schedule.addAndGet(delay - 1);
        assertFalse(wait.expired(elapsedStart + delay - 1), description);
        schedule.incrementAndGet();
        assertTrue(wait.expired(elapsedStart + delay), description);
    }

    @Test
    void preemptionBetweenSameOriginSamplesCannotChangeTheBound() throws Exception {
        var originalClock = (TimeSource.NanoTimeSource) field(Util.class, "timeSource").get(null);
        long ms = 1_000_000L;
        // First sample and expected original deadline, in ms. Due time and period are both 50 ms.
        long[][] windows = {{-20, 80}, {0, 100}, {1, 100}, {49, 100}, {50, 100}, {51, 101}, {99, 149}};
        AtomicLong clock = new AtomicLong();
        AtomicLong afterFirstSample = new AtomicLong();
        LongSupplier sample = () -> clock.getAndAdd(afterFirstSample.getAndSet(0L));
        try {
            MainClock.publishForTest(100L, 50 * ms, 50 * ms);
            Util.setTimeSource(sample::getAsLong);
            for (long[] window : windows) {
                for (int pause = 0; pause <= 110; pause++) {
                    clock.set(window[0] * ms);
                    afterFirstSample.set(pause * ms);
                    var wait = MainClock.rebuildWait(7L, sample);
                    long resumed = clock.get();
                    long deadline = window[1] * ms;
                    String description = "started at " + window[0] + " ms, paused " + pause + " ms";
                    if (resumed < deadline) {
                        clock.set(deadline - 1);
                        assertFalse(wait.expired(deadline - 1), description);
                    }
                    long due = Math.max(resumed, deadline);
                    clock.set(due);
                    assertTrue(wait.expired(due), description);
                }
            }
        } finally {
            Util.setTimeSource(originalClock);
            MainClock.resetForTest();
        }
    }

    @Test
    void theWaitEndsAtItsBound() throws Exception {
        String transfers = commonRegionsSource("NetherPortalTransfers.java");
        String due = section(transfers, "long dueThrough(long now) {", "void noteDueWait() {");
        int first = due.indexOf("if (through == Long.MIN_VALUE || wait == null) return through;");
        int bound = due.indexOf("if (!wait.expired(now)) return through;", first);
        int counted = due.indexOf("DUE_WAIT_BOUNDS.increment();", bound);
        assertTrue(first > 0 && bound > first && counted > bound,
                "an island that cannot run the tick without Main's next one (Main holds it for the cohort) "
                        + "costs Main one period, not the hold's release: the body then lands as before the wait");
        String wait = section(transfers, "private static boolean awaitsDestinationTick(",
                "private static boolean tryCohort(");
        assertTrue(wait.contains("long through = transfer.dueThrough(now);"), "the wait honours the bound");
        assertTrue(wait.contains("behind(owner, destination, through, true, false)")
                        && wait.contains("behind(runtime.islandOwnerOfChunk(ref.chunkKey()), destination, through, false, false)"),
                "under the claims the full pace check; before them, with temporal sessions, no wait yet");
    }

    @Test
    void onlyIslandsThatRunOnTheirOwnAreWaitedFor() throws Exception {
        String transfers = commonRegionsSource("NetherPortalTransfers.java");
        String behind = section(transfers,
                "private static boolean behind(IslandRegistry.PIsland owner, ServerLevel destination, long through,",
                "private static boolean awaitsDestinationTick(");
        assertTrue(behind.contains("owner.domainLevel() != destination")
                        && behind.contains("owner.logicalTick >= through")
                        && behind.contains("return MainClock.keepsPace(runtime, owner);"),
                "only destination-level islands that keep Main's pace, as in Main's lead wait");
        assertTrue(behind.contains("if (!claimed && runtime != null && !runtime.temporalSessions.isEmpty()) "
                        + "return unclaimedAnswer;"),
                "without the claims a rebuild can rewrite the cells the session checks read");
        assertFalse(behind.contains("MainClock.heldForRebuild("),
                "unlike Main's lead wait, the body waits for an island held for the rebuild: the held tick runs it");
        String pace = section(commonRegionsSource("MainClock.java"),
                "static boolean keepsPace(RegionizedServer rs, IslandRegistry.PIsland island) {",
                "static boolean keepsPace(long paceCost, long target, long period) {");
        assertTrue(pace.contains("keepsPace(island.paceCostNanos, IslandMetrics.targetNanos(rs, island), p.period)")
                        && pace.contains("TemporalControl.pacedNormally(rs, island)"),
                "an island whose last two units took a tick period or more, or that is paced slower than Main, "
                        + "lags as before; so does one the pacer does not drive");
        String rule = section(transfers, "long destinationRunsThrough() {", "void noteDueWait() {");
        assertTrue(rule.contains("!MainClock.ENABLED") && rule.contains("sourceDomain.owner == null")
                        && rule.contains("TemporalControl.manuallyDriven(current)")
                        && rule.contains("!current.tickRateManager().runsNormally()")
                        && rule.contains("MainClock.tick(), root instanceof ServerPlayer)"),
                "no wait without the Main clock, for the wall lane, or while the tick manager drives the islands");
    }
}
