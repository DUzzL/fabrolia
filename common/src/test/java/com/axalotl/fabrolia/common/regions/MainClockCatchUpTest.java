package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.testsupport.TestSources.commonRegionsSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.commonSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
    private static final long MS = 1_000_000L;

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
    void anIslandPacedSlowerThanMainIsNotWaitedFor() {
        assertTrue(MainClock.keepsPace(2 * MS, PERIOD, PERIOD), "the global target is Main's period");
        assertFalse(MainClock.keepsPace(PERIOD, PERIOD, PERIOD), "its last two units each took a period");
        assertFalse(MainClock.keepsPace(2 * MS, 2 * PERIOD, PERIOD),
                "a rate session at 10 TPS keeps the island on a slower grid for good: waiting for it would "
                        + "end every tick at the bound");
        assertTrue(MainClock.keepsPace(2 * MS, PERIOD / 2, PERIOD),
                "a faster target than Main's period is still paced by Main's clock");
    }

    @Test
    void oneStalledUnitDoesNotExemptAnIsland() throws Exception {
        String unit = commonRegionsSource("IslandTickUnit.java");
        String plan = section(unit, "private static CompletionPlan prepareCompletion(IslandRegistry.PIsland island,",
                "return new CompletionPlan(island, rsT, temporal, chain, nextLogicalTick,");
        assertTrue(plan.contains("long nextPaceCost = Math.min(cost, island.costNanos);"),
                "the pace cost is the shorter of this unit and the one before it: a unit stretched by a stall "
                        + "(a routed body Main served late, a GC pause) is not the island's pace");
        // The section ends where the commit publishes L, its final publication token.
        String commit = section(unit, "// Fixed-object atomic/field writes only: no allocation, logging,",
                "// Logical completion is the final publication token.");
        int cost = commit.indexOf("island.costNanos = cost;");
        int pace = commit.indexOf("island.paceCostNanos = nextPaceCost;", cost);
        assertTrue(cost > 0 && pace > cost, "written with the unit's cost in the completion commit, before L");
    }

    @Test
    void theBoundFollowsTheSchedule() {
        long due = 1_000 * MS;
        assertEquals(due, MainClock.leadBound(due - PERIOD, due, PERIOD, 0L, false),
                "on time: the bound is the next tick's due time, which the wait never passes");
        assertEquals(due, MainClock.leadBound(due - 10 * MS, due, PERIOD, 0L, false),
                "less than a period late: still the due time, not one period after the late start");
        long start = due + 300 * MS;
        assertEquals(start + PERIOD, MainClock.leadBound(start, due, PERIOD, 0L, false),
                "a catch-up: at most one period after the tick's start");
        long previous = start - 40 * MS;
        assertEquals(previous + PERIOD,
                MainClock.leadBound(previous + 300_000L, due, PERIOD, previous, true),
                "after a wait that ran to its bound, the next bound is one period after that bound: the "
                        + "park overshoot and the loop head do not add up from tick to tick");
        assertEquals(start + PERIOD, MainClock.leadBound(start, due, PERIOD, start - 2 * PERIOD, true),
                "a tick that started a period or more after that bound (a held tick) counts from its start");
        assertEquals(start + PERIOD, MainClock.leadBound(start, due, PERIOD, start - 10 * MS, false),
                "a wait that ended early leaves no grid to keep");
    }

    @Test
    void theWaitIsBoundedByTheSchedule() throws Exception {
        String clock = commonRegionsSource("MainClock.java");
        String wait = section(clock, "public static boolean awaitsIslands(MinecraftServer server) {",
                "public static boolean awaitingIslands() {");
        int off = wait.indexOf("if (!ENABLED || p == null || p == leadTickPublished "
                + "|| TemporalControl.manuallyDriven(server)) {\n            return endLeadWait(now, false, false);");
        int gap = wait.indexOf("if (waiting) noteLeadGap(now - leadCheckedAt);", off);
        int bound = wait.indexOf("if (now - leadBound >= 0L) {\n"
                + "            boolean trailing = waiting && islandTrails(server, p.tick, p.period);\n"
                + "            return endLeadWait(now, trailing, trailing && crossedInNestedCall(leadCheckedAt, now, "
                + "leadBound));", gap);
        int trails = wait.indexOf("if (!islandTrails(server, p.tick, p.period)) return endLeadWait(now, false, false);",
                bound);
        int served = wait.indexOf("RegionScheduler.repeatPostTickBoundary(server);", trails);
        int booked = wait.indexOf("noteLeadService(served - now);", served);
        assertTrue(off > 0, "freeze, step and the sprint lockstep drive the islands themselves, and a tick that "
                + "published nothing (the empty-server pause) has no islands to wait for");
        assertTrue(gap > off, "the time since the last check is a park or a nested task, booked before the bound "
                + "decides");
        assertTrue(bound > gap, "at most until the bound noted at the tick's start (leadBound); past it, the wait "
                + "ended at the bound only if an island still trails, apart when a nested call ran past the bound");
        assertTrue(trails > bound && served > trails && booked > served,
                "while it waits, Main serves the post-tick boundary as a held tick does, and books that pass apart");
        assertTrue(wait.contains("long now = Util.getNanos();"), "vanilla's clock, as getNextTickTime");
        String end = section(clock, "private static boolean endLeadWait(long now, boolean atBound, boolean nestedBound) {",
                "private static boolean islandTrails(");
        assertTrue(end.contains("if (atBound) {\n"
                        + "                // Counted apart when Main's own call ran past the bound; the grid is kept "
                        + "either way.\n"
                        + "                if (nestedBound) LEAD_NESTED_BOUNDS.increment();\n"
                        + "                else LEAD_WAIT_BOUNDS.increment();\n"
                        + "                leadBoundReached = true;\n            }"),
                "only a wait that ran to its bound keeps the grid; one whose bound passed in Main's own call is "
                        + "counted apart but keeps it too (dropping the grid there brings back the drift)");
        int pure = end.indexOf("LEAD_WAIT_NANOS.add(waited - nested);");
        int nested = end.indexOf("LEAD_NESTED_NANOS.add(nested);", pure);
        assertTrue(pure > 0 && nested > pure, "the wait is booked without the calls nested in it, those apart");
        String gaps = section(clock, "private static void noteLeadGap(long gap) {",
                "static boolean crossedInNestedCall(long lastCheck, long now, long bound) {");
        assertTrue(gaps.contains("if (gap < LEAD_NESTED_GAP_NANOS) return;")
                        && gaps.contains("LEAD_GAP_MAX_NANOS.accumulateAndGet(gap, Math::max);")
                        && gaps.contains("LEAD_SERVICE_MAX_NANOS.accumulateAndGet(pass, Math::max);"),
                "a park is waiting; a longer gap is a nested task; the longest gap and pass tell the two apart");
        String islands = section(clock, "private static boolean islandTrails(", "static boolean trails(");
        assertTrue(islands.contains("rs.islandRegistry.identitySnapshot()"), "the committed island set");
        assertTrue(islands.contains("trails(island.logicalTick, island.paceCostNanos, tick, period)\n"
                        + "                        && !skipsHeldByMain(island.statusClaimWanted || heldForRebuild(rs, "
                        + "island),\n"
                        + "                                island.unitInFlight())\n"
                        + "                        && keepsPace(rs, island)"),
                "the cheap fields first, then the islands only Main can release (its entity-status claim, its "
                        + "pending rebuild) while no unit of them is in flight (the landing scan's running test), "
                        + "then the pacer check under the lifecycle lock");
        assertTrue(clock.contains("+ \" mainClockLeadNestedUs=\" + LEAD_NESTED_NANOS.sum() / 1_000")
                        && clock.contains("+ \" mainClockLeadServiceMaxUs=\" + LEAD_SERVICE_MAX_NANOS.get() / 1_000")
                        && clock.contains("+ \" mainClockLeadGapMaxUs=\" + LEAD_GAP_MAX_NANOS.get() / 1_000")
                        && clock.contains("+ \" mainClockLeadNestedBounds=\" + LEAD_NESTED_BOUNDS.sum()"),
                "the nested time, the longest pass and gap and the nested bounds are in the diagnostics");
    }

    @Test
    void mainWaitsForAUnitInFlightOfAnIslandItHolds() {
        assertTrue(MainClock.skipsHeldByMain(true, false),
                "held for Main's rebuild or yielding to its entity-status claim, and idle: only Main's next "
                        + "tick releases it, waiting would only run to the bound");
        assertFalse(MainClock.skipsHeldByMain(true, true),
                "the flags stop the next admission only: a unit in flight runs to its end and can finish Main's "
                        + "tick; skipping it lets Main run ahead without bound (review 1bba0ba, finding 1)");
        assertFalse(MainClock.skipsHeldByMain(false, true), "an island Main does not hold is waited for");
        assertFalse(MainClock.skipsHeldByMain(false, false), "an island Main does not hold is waited for");
    }

    @Test
    void aBoundPassedInsideANestedCallIsCountedApart() {
        long bound = 1_000 * MS;
        assertFalse(MainClock.crossedInNestedCall(bound - 300_000L, bound + 50_000L, bound),
                "a park of 350 µs across the bound: the islands had their period");
        assertTrue(MainClock.crossedInNestedCall(bound - 3 * MS, bound + 200 * MS, bound),
                "a task of 203 ms across the bound (a fenced RCON command in we4-tf1): Main's own call");
        assertTrue(MainClock.crossedInNestedCall(bound + 1 * MS, bound + 1 * MS + 80_000L, bound),
                "the last check ended past the bound: its boundary pass ran past it");
        assertFalse(MainClock.crossedInNestedCall(bound - 1 * MS, bound + 900_000L, bound),
                "a gap below the nested threshold counts as waiting");
    }

    @Test
    void mainDoesNotWaitForAnIslandItHoldsItself() throws Exception {
        String held = section(commonRegionsSource("MainClock.java"),
                "static boolean heldForRebuild(RegionizedServer rs, IslandRegistry.PIsland island) {",
                "/** True when the island may start its next unit");
        assertTrue(held.contains("island.frontierHeldTick == island.logicalTick")
                        && held.contains("island.frontierHeldRebuild == rs.topologyRebuilds"),
                "held at its current L, and no rebuild of its level ran since");
        String unit = commonRegionsSource("IslandTickUnit.java");
        String head = section(unit, "private boolean runHead(RegionWorkerThread me, EpochDomain d, boolean movable) {",
                "boolean scheduledHeadAdmitted = !frontierHold");
        int seen = head.indexOf("long rebuildsSeen = rs.topologyRebuilds;");
        int pending = head.indexOf("rs.topologyRebuildPending()", seen);
        assertTrue(seen > 0 && pending > seen && head.contains("frontierHeld = frontierHold;")
                        && head.contains("frontierHeldRebuild = rebuildsSeen;"),
                "the frontier hold names the rebuild count it waits for: the one read before the hold");
        String hold = section(unit, "RegionScheduler.commitSuccessIfHealthy(() -> {\n"
                + "                            sealCommit.commit();", "receipt.commitOutcome(AttemptOutcome.HOLD,");
        int ifFrontier = hold.indexOf("if (frontierHeld) {");
        int count = hold.indexOf("island.frontierHeldRebuild = frontierHeldRebuild;", ifFrontier);
        int tick = hold.indexOf("island.frontierHeldTick = lAtStart;", count);
        int receipt = hold.indexOf("receipt.noteFrontierHold(frontierHeldRebuild);", tick);
        assertTrue(ifFrontier > 0 && count > ifFrontier && tick > count,
                "only the frontier hold is recorded, in the HOLD commit, the count before the L it names");
        assertTrue(receipt > tick, "and on the attempt's receipt, before its outcome publishes it (the section "
                + "ends at commitOutcome): the pacer's pull decides from the attempt, not from the island");
        String server = commonRegionsSource("RegionizedServer.java");
        assertTrue(server.contains("islandsDirty = false;\n                topologyRebuilds++;"),
                "a rebuild moves the count");
        String scan = section(commonRegionsSource("LandingGate.java"),
                "public void scan(long tick, long boundary, boolean fenced, Scan out) {", "public void waitStep(long limitNanos) {");
        assertTrue(scan.contains("(!running && (island.mainInterest() || MainClock.heldForRebuild(rs, island)))"),
                "the landing sync takes such an island as Main's to hold, instead of waiting out its limit");
    }

    @Test
    void theRebuildPullsTheHeldIslandsRetryForward() throws Exception {
        String pacer = commonRegionsSource("TemporalControl.java");
        String finish = section(pacer, "private void finishAttempt(Entry e, IslandTickUnit.AttemptReceipt attempt) {",
                "private void stopPacerAfterFatal(");
        int hold = finish.indexOf("} else if (attempt.outcome() == IslandTickUnit.AttemptOutcome.HOLD\n"
                + "                            && retry.ticket != null && attempt.frontierHoldRebuild()\n"
                + "                                    != IslandTickUnit.AttemptReceipt.NO_FRONTIER_HOLD) {");
        int put = finish.indexOf("rebuildWaiters.put(e.island, waiter);", hold);
        int reread = finish.indexOf("if (e.rs.topologyRebuilds != attempt.frontierHoldRebuild()\n"
                + "                                && rebuildWaiters.remove(e.island, waiter)) {", put);
        int pulled = finish.indexOf("pullForward(waiter);", reread);
        assertTrue(hold > 0 && put > hold && reread > put && pulled > reread,
                "a committed frontier HOLD retry is registered with its ticket, then the count is compared with "
                        + "the one the attempt read: a rebuild that ran before the registration (even before this "
                        + "bookkeeping began) pulls it at once");
        assertFalse(finish.contains("MainClock.heldForRebuild("),
                "decided from the attempt, not from the island: a readiness HOLD at the same L registers nothing");
        String commit = section(pacer, "static void onTopologyCommitted(RegionizedServer rs) {", "}");
        int reconciled = commit.indexOf("PACER.reconcile(rs);");
        int drained = commit.indexOf("PACER.rebuildCommitted(rs);", reconciled);
        assertTrue(reconciled > 0 && drained > reconciled,
                "after the commit released its claims and the pacer reconciled the islands");
        String drain = section(pacer, "void rebuildCommitted(RegionizedServer rs) {", "static long retryDelayNanos(");
        assertTrue(drain.contains("each.getValue().rs() == rs && rebuildWaiters.remove(each.getKey(), each.getValue())")
                        && drain.contains("releasedClaims.add(each.getValue());")
                        && drain.contains("if (n > 0) wake();"),
                "Main only moves the level's waiters to the daemon and wakes it, as a released claim does");
        for (String cleanup : new String[] {
                "rebuildWaiters.keySet().removeIf(", "rebuildWaiters.values().removeIf(waiter -> waiter.rs() == rs);",
                "rebuildWaiters.remove(island);", "rebuildWaiters.clear();"}) {
            assertTrue(pacer.contains(cleanup), "the waiters are dropped with their island or level: " + cleanup);
        }
    }

    @Test
    void theTickStartIsNotedBeforeVanillasTick() throws Exception {
        String mixin = commonSource("mixin/server/MinecraftServerMixin.java");
        String tick = section(mixin, "private void fabrolia$drainDeferredLifecycleAfterTickServer(",
                "RegionScheduler.drainDeferredLifecycleTransitionsAtPostTickBoundary(server);");
        int noted = tick.indexOf("MainClock.noteTickStart(server);");
        int ran = tick.indexOf("original.call(server, haveTime);", noted);
        assertTrue(noted > 0 && ran > noted, "the bound is noted at the start of tickServer");
        String start = section(commonRegionsSource("MainClock.java"),
                "public static void notePackets() {", "public static void noteTickStart(MinecraftServer server) {");
        assertTrue(mixin.indexOf("MainClock.notePackets();") > 0 && start.contains("leadTickPublished = published;"),
                "with the publish the tick starts with: a tick that publishes nothing (the empty-server pause "
                        + "runs autosave and the connections only) has no islands to wait for");
    }
}
