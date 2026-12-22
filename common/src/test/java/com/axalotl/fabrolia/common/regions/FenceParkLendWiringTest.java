package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;

/**
 * Who may borrow the claim of a parked coordinator, pinned where three designs meet: the
 * acknowledgement bound to the parked worker (also for the idle islands of its copper container
 * window), the fence lease and the player-order park, and the ridden-tree lend.
 *
 * <ul>
 *   <li>A coordinator parked inside a phase for its routed body lends to that batch's own fence
 *       only (the unbounded batch and the bounded drain); a unit parked before its entity phase
 *       for the player order lends to every fence.</li>
 *   <li>A fence that may not borrow gives its frame back and drains the routed batch, also while
 *       the player order defers the body, without a frame per attempt.</li>
 *   <li>A unit that holds a copper container window does not lend for a ridden tree.</li>
 *   <li>A routed body's block event for its own island joins that island's unit before any
 *       claim-owned Main rule is consulted.</li>
 * </ul>
 */
class FenceParkLendWiringTest {

    @Test
    void theAcknowledgementIsTheParkedWorkersOwnField() throws Exception {
        String commands = TestSources.commonRegionsSource("IslandCommands.java");
        assertFalse(commands.contains("GLOBAL_FENCE_PARK_ACKS"), "no per-island acknowledgement map is left");
        String waiter = section(commands, "private static boolean parkCommandWaiterForGlobalFence(",
                "/** Outcome of {@link #parkUnitUntil}. */");
        assertTrue(waiter.contains("|| !frame.routedBatch) return false;"),
                "a routed waiter acknowledges only the routed batch's own frame");
        int set = waiter.indexOf("worker.parkedCommandFence = frame;");
        int loop = waiter.indexOf("while (rs.globalFenceIntentMatches(frame) && !completedInLease(frame, owner, fut)) {");
        int clear = waiter.indexOf("worker.parkedCommandFence = null;");
        int fatal = waiter.indexOf("RegionScheduler.throwWorkerFailureIfAny();");
        assertTrue(set > 0 && loop > set && clear > loop && fatal > clear,
                "set, park without a fatal exit, clear in finally, then surface a worker failure");
        assertTrue(waiter.contains("return lease != null && lease.frame == frame && lease.owner == owner;"),
                "a finished body leaves the park early only into this frame's own lease");
        String unit = section(commands, "boolean yieldToMainClaim, boolean[] mainClaimSeen, ParkStalls stalls) {",
                "private static boolean commandWaiterParkedForGlobalFence(");
        int unitSet = unit.indexOf("worker.parkedUnitFence = receipt;");
        int unitLoop = unit.indexOf("while (rs.globalFenceIntentMatches(receipt)) LockSupport.parkNanos(50_000L);");
        int unitClear = unit.indexOf("worker.parkedUnitFence = null;");
        int unitFatal = unit.indexOf("RegionScheduler.throwWorkerFailureIfAny();", unitClear);
        assertTrue(unitSet > 0 && unitLoop > unitSet && unitClear > unitLoop && unitFatal > unitClear,
                "the unit park acknowledges with its own field and never leaves a frame it acknowledged");
        assertEquals(1, TestSources.overlappingOccurrences(commands, "worker.parkedUnitFence = receipt;"));
        assertEquals(1, TestSources.overlappingOccurrences(commands, "worker.parkedCommandFence = frame;"));
        // The lessee of a routed batch's lease acknowledges that lease's frame (a routed-batch
        // frame), from whichever worker carries its unit at that moment.
        assertEquals(1, TestSources.overlappingOccurrences(commands, "worker.parkedCommandFence = lease.frame;"));
        assertEquals(4, TestSources.overlappingOccurrences(commands, "worker.parkedCommandFence = "), "two acknowledgements, two clears");
    }

    @Test
    void aPhaseParkLendsToTheRoutedBatchOnlyAndABoundaryParkToEveryFence() throws Exception {
        String commands = TestSources.commonRegionsSource("IslandCommands.java");
        String parked = section(commands, "private static boolean commandWaiterParkedForGlobalFence(",
                "/** Poll-only routed result.");
        assertTrue(parked.contains("IslandRegistry.PIsland source = owner.containerClaimSource;")
                        && parked.contains("!(source.claimHolder instanceof RegionWorkerThread coordinator)")
                        && parked.contains("coordinator.currentDomain != source.domain || owner.claimHolder != coordinator"),
                "the parked worker must be the claim holder of the island and of its window's source");
        assertTrue(parked.contains("return coordinator.parkedUnitFence == frame\n"
                        + "                || frame.routedBatch && coordinator.parkedCommandFence == frame;"),
                "a boundary park lends to every frame, a phase park to the routed batch's own");
        String fence = section(commands, "public static boolean quiesceAllExcept(IslandRegistry.PIsland except, long spinBudgetNanos) {",
                "public static boolean globalFenceTransitionInProgress()");
        assertTrue(fence.contains("&& !commandWaiterParkedForGlobalFence(rs, island, frame)) {"),
                "the claim spin asks the one predicate, which holds the rule");
        assertEquals(3, TestSources.overlappingOccurrences(commands, "commandWaiterParkedForGlobalFence("),
                "the definition, the claim spin and parkedForFrame");
        String owns = section(commands, "public static boolean mainFenceOwns(IslandRegistry.PIsland owner) {",
                "public static void mainRelease(");
        assertTrue(owns.contains("|| parkedForFrame(owner, frame));") && !owns.contains("frame.routedBatch"),
                "the fence's authority over a parked island is the predicate's, with no outer routed-batch guard");
        assertEquals(4, TestSources.overlappingOccurrences(commands, "parkedForFrame("),
                "the definition, mainFenceOwns and the lease's open and check");
    }

    @Test
    void bothRoutedDrainsMarkTheirFenceAsTheBatchsOwn() throws Exception {
        String commands = TestSources.commonRegionsSource("IslandCommands.java");
        String batch = section(commands, "private static void fabrolia$drainRoutedBatchEntered(",
                "private static void execute(");
        String bounded = section(commands, "private static void fabrolia$drainRoutedBatchBounded(",
                "private static boolean inBatch;");
        assertTrue(batch.contains("boolean took = acquireRoutedFence(Long.MAX_VALUE);"), "the unbounded batch");
        assertTrue(bounded.contains("took = acquireRoutedFence(deadline);"),
                "the bounded drain, with its absolute deadline");
        String acquire = section(commands, "private static boolean acquireRoutedFence(long deadline) {",
                "private static volatile GlobalFenceFrame ACTIVE_FENCE;");
        int mark = acquire.indexOf("routedBatchFenceRequest = true;");
        int take = acquire.indexOf("return quiesceAllExcept(null, deadline);", mark);
        int unmark = acquire.indexOf("routedBatchFenceRequest = false;", take);
        assertTrue(mark > 0 && take > mark && unmark > take, "mark, take the fence, unmark in finally");
        assertEquals(1, TestSources.overlappingOccurrences(commands, "routedBatchFenceRequest = true;"));
        String fence = section(commands, "public static boolean quiesceAllExcept(IslandRegistry.PIsland except, long spinBudgetNanos) {",
                "public static boolean globalFenceTransitionInProgress()");
        int consume = fence.indexOf("boolean routedBatch = routedBatchFenceRequest;");
        int reset = fence.indexOf("routedBatchFenceRequest = false;", consume);
        int frame = fence.indexOf("frame = new GlobalFenceFrame(Thread.currentThread(), except, routedBatch);", reset);
        assertTrue(consume > 0 && reset > consume && frame > reset,
                "the fence consumes the one-shot request before anything can pump a nested drain");
    }

    @Test
    void aForeignFenceGivesItsFrameBackAndWaitsOutADeferredBodyWithoutAFramePerAttempt() throws Exception {
        String commands = TestSources.commonRegionsSource("IslandCommands.java");
        String fence = section(commands, "public static boolean quiesceAllExcept(IslandRegistry.PIsland except, long spinBudgetNanos) {",
                "public static boolean globalFenceTransitionInProgress()");
        int leave = fence.indexOf("if (!frame.routedBatch && island.hasRoutedWaiter()");
        int release = fence.indexOf("Throwable cleanup = releaseGlobalFenceFrame(released, null);", leave);
        int drain = fence.indexOf("drainRoutedBatch();", release);
        int wait = fence.indexOf("while (island.hasRoutedWaiter() && hasRoutedPending()", drain);
        int again = fence.indexOf("drainRoutedBatch();", wait);
        int retry = fence.indexOf("continue retry;", again);
        assertTrue(leave > 0 && release > leave && drain > release && wait > drain && again > wait && retry > again,
                "leave the spin, give the frame back, drain, wait out a deferred body, then acquire again");
    }

    @Test
    void aUnitWithACopperContainerWindowTakesTheFenceForARiddenTree() throws Exception {
        String commands = TestSources.commonRegionsSource("IslandCommands.java");
        String route = section(commands, "static boolean routeEntityOrdinal(", "static final boolean RIDDEN_LEND =");
        int window = route.indexOf("boolean window = RIDDEN_LEND && holdsContainerWindow(rs, owner);");
        int mark = route.indexOf("inv.riddenLend = RIDDEN_LEND && !window;");
        assertTrue(window > 0 && mark > window, "only a unit without a window marks its ridden body lendable");
        assertEquals(1, TestSources.overlappingOccurrences(commands, "inv.riddenLend = "), "routeEntityOrdinal alone marks a body lendable");
        String holds = section(commands, "private static boolean holdsContainerWindow(", "/** FIX11 item 4: coordinators that waited");
        assertTrue(holds.contains("if (islands.get(i).containerClaimSource == source) return true;"));
        String mainHolds = section(commands, "public static boolean mainHolds(IslandRegistry.PIsland owner) {",
                "public static boolean mainFenceOwns(");
        assertFalse(mainHolds.contains("owner.containerClaimSource"), "a lend never covers a window island's claim");
    }

    @Test
    void aRoutedBodysOwnBlockEventJoinsItsIslandBeforeTheClaimOwnedMainRule() throws Exception {
        String events = TestSources.commonRegionsSource("IslandBlockEvents.java");
        String capture = section(events, "private static boolean captureLocalEntered(", "public static void beginUnitCapture(");
        int routed = capture.indexOf("IslandRegistry.PIsland routedOwner = ROUTED_OWNER.get();");
        int own = capture.indexOf("if (rs != null && ownerIsland(rs, ev) == routedOwner) {", routed);
        int open = capture.indexOf("if (routedOwner.unitCaptureOpen) {", own);
        int join = capture.indexOf("routedOwner.captureUnitBlockEvent(ev);", open);
        int stash = capture.indexOf("routedOwner.stashNextUnitEvent(ev);", join);
        int mainRule = capture.indexOf("IslandCommands.mainHolds(target) || IslandCommands.mainFenceOwns(target)", stash);
        int copper = capture.indexOf("CopperIslandClaims.ownsExtra(target, ctx)", mainRule);
        assertTrue(routed > 0 && own > routed && open > own && join > open && stash > join
                        && mainRule > stash && copper > mainRule,
                "routed owner first (open capture, else next-unit stash), then the claim-owned Main rule, then the window");
    }

    @Test
    void mainsClaimWaitsReadAPlayerOrderParkThroughTheContainerWindow() throws Exception {
        String registry = TestSources.commonRegionsSource("IslandRegistry.java");
        String park = section(registry, "PIsland playerOrderPark() {", "/** Owning level");
        assertTrue(park.contains("if (playerOrderParked) return this;")
                        && park.contains("return source != null && source.playerOrderParked ? source : null;"),
                "the parked island itself, or the unit that reserved this island");
        String commands = TestSources.commonRegionsSource("IslandCommands.java");
        String claim = section(commands, "public static void mainClaim(IslandRegistry.PIsland owner)",
                "public static boolean tryMainClaim(IslandRegistry.PIsland owner)");
        assertTrue(claim.contains("if (hasRoutedPending() && (owner.hasRoutedWaiter() || owner.playerOrderPark() != null\n"
                        + "                        || RemoteLinks.linked(owner))"),
                "or the unit of an island whose storage a mod connects with this one");
        assertFalse(commands.contains(".playerOrderParked"), "IslandCommands reads the park through the window");
        assertFalse(TestSources.commonRegionsSource("RegionizedServer.java").contains(".playerOrderParked"));
        assertFalse(TestSources.commonRegionsSource("RegionScheduler.java").contains(".playerOrderParked"));
        assertFalse(TestSources.commonRegionsSource("CommandState.java").contains(".playerOrderParked"));
    }
}
