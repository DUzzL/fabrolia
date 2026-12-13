package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 item 4: a ridden-tree body runs under its parked island's lent claim instead of the
 * all-island fence. Pins where Main lends (both routed drains, before their fence), when it does not
 * (it holds a fence, a lease, a claim or a per-level window), that the body still goes through
 * {@code execute} (routed owner time, d12's block-event capture), that the lend never releases the
 * claim, that the future completes only after the hand-back, and the receipt's handshake: Main takes
 * a receipt before it leaves the queue, and the coordinator closes it (or waits) before it leaves.
 */
class RiddenTreeLendWiringTest {

    @Test
    void bothDrainsLendBeforeTheirFence() throws Exception {
        String commands = source("IslandCommands.java");
        String batch = section(commands, "private static void fabrolia$drainRoutedBatchEntered(",
                "private static void execute(");
        int lend = batch.indexOf("runLentRiddenBodies(Long.MAX_VALUE);");
        int fence = batch.indexOf("boolean took = acquireRoutedFence(Long.MAX_VALUE);");
        assertTrue(lend > 0 && fence > lend, "the unbounded drain lends before its fence");
        String bounded = section(commands, "private static void fabrolia$drainRoutedBatchBounded(",
                "private static boolean inBatch;");
        int boundedLend = bounded.indexOf("runLentRiddenBodies(deadline);");
        int boundedFence = bounded.indexOf("took = acquireRoutedFence(deadline);");
        assertTrue(boundedLend > 0 && boundedFence > boundedLend, "the bounded drain lends before its fence");
        assertEquals(2, count(commands, "runLentRiddenBodies(") - 1, "two callers and the definition");
    }

    @Test
    void mainLendsOnlyWhileItHoldsNothingElse() throws Exception {
        String runner = section(source("IslandCommands.java"), "private static void runLentRiddenBodies(",
                "private static boolean lendableQueued()");
        int fence = runner.indexOf("if (ACTIVE_FENCE != null) {");
        int lease = runner.indexOf("if (LEASE != null) {", fence);
        int held = runner.indexOf("if (inBatch || !MAIN_HELD.isEmpty() || mainHoldsAnyLevel()) {", lease);
        int loop = runner.indexOf("java.util.Iterator<RoutedCmd> queued = ROUTED.iterator();", held);
        int deadline = runner.indexOf("System.nanoTime() >= deadlineNanos", loop);
        int take = runner.indexOf("if (!tryOpenLend(next.inv.lend)) continue;", deadline);
        int remove = runner.indexOf("queued.remove();", take);
        int lend = runner.indexOf("lendAndExecute(next);", remove);
        int complete = runner.indexOf("next.fut.completeSuccessInHealthyCut(result);", lend);
        assertTrue(fence > 0 && lease > fence && held > lease && loop > held && deadline > loop
                        && take > deadline && remove > take && lend > remove && complete > lend,
                "checks before the loop; a body starts before the deadline; Main takes the receipt before "
                        + "it leaves the queue (a closed one stays queued); the future completes after the lend");
        assertTrue(runner.contains("failure = failAcceptedRouted(next, failure);")
                        && runner.contains("while ((pending = ROUTED.poll()) != null)"),
                "a failed lend terminalizes its own and every queued receipt");
    }

    @Test
    void theLendRunsTheBodyThroughExecuteAndNeverReleasesTheClaim() throws Exception {
        String commands = source("IslandCommands.java");
        String lend = section(commands, "private static void lendAndExecute(", "static void runUnderLentClaim(");
        assertTrue(lend.contains("runUnderLentClaim(rc.owner(), rc.waiter(), rc.inv.lend,\n")
                        && lend.contains("() -> RegionScheduler.runSuccessBodyIfHealthy(() -> execute(rc)));"),
                "the lent body is the routed command's execute (owner time, d12 capture) in the success cut");
        String hand = section(commands, "static void runUnderLentClaim(", "static void closeLend(");
        int taken = hand.indexOf("if (lend.get() != LEND_LENT) {");
        int check = hand.indexOf("owner.claimHolder != waiter", taken);
        int mark = hand.indexOf("owner.riddenLend = lend;", check);
        int note = hand.indexOf("owner.noteClaim(\"ridden lend\");", mark);
        int add = hand.indexOf("MAIN_HELD.add(owner);", note);
        int body = hand.indexOf("body.run();", add);
        int remove = hand.indexOf("MAIN_HELD.remove(owner);", body);
        int back = hand.indexOf("owner.claimHolder = waiter;", remove);
        int clear = hand.indexOf("if (marked) owner.riddenLend = null;", back);
        int returned = hand.indexOf("lend.set(LEND_RETURNED);", clear);
        assertTrue(taken > 0 && check > taken && mark > check && note > mark && add > note && body > add
                        && remove > body && back > remove && clear > back && returned > clear,
                "taken receipt, check, mark, name Main, body, remove, hand back, clear the mark, return the receipt");
        assertFalse(hand.contains("unitClaim.set(") || hand.contains("clearClaim(")
                        || hand.contains("releaseMainClaim(") || hand.contains("unitClaim.compareAndSet("),
                "the lend moves only the ledger, never the claim flag");
    }

    @Test
    void theCoordinatorWaitsForTheHandBackBeforeItLeavesItsPark() throws Exception {
        String commands = source("IslandCommands.java");
        String park = section(commands, "private static boolean routeAndPark(",
                "private static boolean parkCommandWaiterForGlobalFence(");
        int loop = park.indexOf("while (!fut.isDone() && RegionScheduler.poolRunning()) {");
        int wait = park.indexOf("closeLend(inv.lend);", loop);
        int clear = park.indexOf("owner.waitingOnRoutedCommand = false;", wait);
        assertTrue(loop > 0 && wait > loop && clear > wait, "the close (or wait) is in the park's finally, before its exit");
        String close = section(commands, "static void closeLend(", "private static void fabrolia$drainRoutedBatchEntered(");
        assertTrue(close.contains("if (lend.compareAndSet(LEND_OPEN, LEND_CLOSED) || lend.get() != LEND_LENT) return;")
                        && close.contains("while (lend.get() == LEND_LENT) {"),
                "one CAS decides: a closed receipt is never lent; a lent one is waited for");
        assertTrue(commands.contains("return lend.compareAndSet(LEND_OPEN, LEND_LENT);"), "Main takes a receipt by CAS");
    }

    @Test
    void theLendIsOnByDefaultAndMarkedOnlyOnRiddenTrees() throws Exception {
        String commands = source("IslandCommands.java");
        assertTrue(commands.contains("System.getProperty(\"fabrolia.riddenLend\", \"true\")"));
        // A unit that holds a copper container window keeps the fence (FenceParkLendWiringTest).
        assertEquals(1, count(commands, "inv.riddenLend = RIDDEN_LEND && !window;"));
        assertEquals(1, count(commands, "inv.riddenLend = "));
        String route = section(commands, "static boolean routeEntityOrdinal(", "static final boolean RIDDEN_LEND =");
        assertTrue(route.contains("inv.riddenLend = RIDDEN_LEND && !window;"), "only routeEntityOrdinal marks a body lendable");
    }

    private static String section(String text, String from, String to) {
        int start = text.indexOf(from);
        int end = text.indexOf(to, start + from.length());
        assertTrue(start >= 0 && end > start, "section " + from);
        return text.substring(start, end);
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String source(String file) throws Exception {
        return Files.readString(Path.of("src/main/java/com/axalotl/fabrolia/common/regions", file));
    }
}
