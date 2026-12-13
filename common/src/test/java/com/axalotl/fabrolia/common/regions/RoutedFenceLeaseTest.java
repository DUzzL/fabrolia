package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Design 12 p3: the routed-command fence lease of the coupled command island.
 *
 * <p>The slot protocol is tested directly; the wiring (who may grant, where the lease ends,
 * that Main runs nothing else while it is open) is pinned in the source.
 */
class RoutedFenceLeaseTest {

    @Test
    void slotServesAPostedItemBeforeItCanClose() {
        LeaseSlot<String> slot = new LeaseSlot<>();
        assertNull(slot.posted());
        assertTrue(slot.submit("a"));
        assertFalse(slot.submit("b"), "one posted item at a time");
        assertFalse(slot.close(), "a posted item blocks the close");
        assertEquals("a", slot.posted());
        slot.served("a");
        assertNull(slot.posted());
        assertTrue(slot.close());
        assertTrue(slot.closed());
        assertFalse(slot.submit("c"), "a closed slot refuses every later submit");
        assertFalse(slot.close(), "closed is terminal");
        assertNull(slot.forceClose());
    }

    @Test
    void servedRejectsAForeignItem() {
        LeaseSlot<String> slot = new LeaseSlot<>();
        assertTrue(slot.submit("a"));
        assertThrows(IllegalStateException.class, () -> slot.served("b"));
    }

    @Test
    void forceCloseReturnsAStrandedItem() {
        LeaseSlot<String> slot = new LeaseSlot<>();
        assertTrue(slot.submit("a"));
        assertEquals("a", slot.forceClose());
        assertTrue(slot.closed());
        assertFalse(slot.submit("b"));
    }

    @Test
    void submitAndCloseRaceHasExactlyOneWinner() throws Exception {
        for (int round = 0; round < 2_000; round++) {
            LeaseSlot<Integer> slot = new LeaseSlot<>();
            CountDownLatch go = new CountDownLatch(1);
            AtomicInteger submitted = new AtomicInteger();
            AtomicInteger closed = new AtomicInteger();
            Thread submitter = new Thread(() -> {
                await(go);
                if (slot.submit(1)) submitted.incrementAndGet();
            });
            Thread closer = new Thread(() -> {
                await(go);
                if (slot.close()) closed.incrementAndGet();
            });
            submitter.start();
            closer.start();
            go.countDown();
            submitter.join();
            closer.join();
            assertEquals(1, submitted.get() + closed.get(), "round " + round);
            assertEquals(submitted.get() == 1, slot.posted() != null);
        }
    }

    @Test
    void onlyAPlainBoundaryInsideTheTakenFrameMayGrantALease() throws Exception {
        String commands = source("common/regions/IslandCommands.java");
        String drain = section(commands, "private static void fabrolia$drainRoutedBatchEntered",
                "private static void execute");
        int fence = drain.indexOf("boolean took = acquireRoutedFence(Long.MAX_VALUE);");
        int bodies = drain.indexOf("() -> execute(command));");
        int grant = drain.indexOf("IslandRegistry.PIsland lessee = mayLease && took ? leaseCandidate(fenced) : null;");
        int run = drain.indexOf("runLease(lessee, done);");
        int release = drain.indexOf("releaseAllExcept();");
        int clear = drain.indexOf("if (leased) LEASE = null;");
        assertTrue(fence > 0 && bodies > fence && grant > bodies && run > grant
                        && release > run && clear > release,
                "the lease opens on the batch's own held frame, after its bodies, and is "
                        + "cleared only after the frame's release");
        assertEquals(1, count(commands, "runLease(lessee, done);"));

        // Plain boundaries only: the self-nudge task, the level drive head, the block-entity slot
        // and the post-tick drain. Main holds no island claim at any of them.
        assertEquals(1, count(commands, "scheduleRoutedDrain(sv, fut, true)"),
                "the routed self-nudge is the only lease-capable drain in IslandCommands");
        assertEquals(0, count(commands, "drainRoutedBatch(true)"), "no other drain of IslandCommands may lease");
        assertEquals(1, count(commands, "scheduleRoutedDrain(server, receipt, false)"),
                "a fenced continuation's nudge never grants a lease");
        String scheduler = source("common/regions/RegionScheduler.java");
        assertEquals(2, count(scheduler, "IslandCommands.drainRoutedBatch(true)"),
                "the two post-tick drains may grant a lease");
        assertEquals(1, count(source("common/regions/RegionizedServer.java"),
                "IslandCommands.drainRoutedBatch(true)"), "the level drive head may grant a lease");
        assertEquals(1, count(source("common/regions/IslandBlockEntityTicks.java"),
                "IslandCommands.drainRoutedBatch(true)"), "the block-entity slot may grant a lease");
        String claim = section(commands, "public static void mainClaim(IslandRegistry.PIsland owner)",
                "public static boolean tryMainClaim(IslandRegistry.PIsland owner)");
        assertTrue(claim.contains("drainRoutedBatch();") && !claim.contains("drainRoutedBatch(true)"),
                "a claim spin never grants a lease");

        String candidate = section(commands, "private static IslandRegistry.PIsland leaseCandidate",
                "private static void runLease");
        assertTrue(candidate.contains("!MAIN_HELD.isEmpty()")
                        && candidate.contains("!ROUTED.isEmpty()")
                        && candidate.contains("frame.phase != GlobalFencePhase.HELD")
                        && candidate.contains("command.owner() != owner")
                        && candidate.contains("command.trackedBody() != null")
                        && candidate.contains("CouplingGroups.holdsAllCommandCells(owner)"),
                "one coupled island, no queued entry, no Main-held claim, a frame this call holds");
        assertTrue(commands.contains("static final boolean LEASE_ENABLED = CouplingGroups.ENABLED\n"
                        + "            && Boolean.parseBoolean(System.getProperty(\"fabrolia.d12.lease\", \"true\"));"),
                "the lease is on by default with D12 and off with -Dfabrolia.d12.lease=false");
    }

    @Test
    void mainRunsOnlyLeasedBodiesWhileTheLeaseIsOpen() throws Exception {
        String commands = source("common/regions/IslandCommands.java");
        String loop = section(commands, "private static int serveLease(Lease lease)",
                "private static void completeExecuted");
        assertFalse(loop.contains("drainMainChunkServices") || loop.contains("pollTask")
                        || loop.contains("drainRoutedBatch"),
                "no pump and no nested drain between leased bodies");
        int body = loop.indexOf("RegionScheduler.runSuccessBodyIfHealthy(() -> execute(posted));");
        int served = loop.indexOf("lease.slot.served(posted);");
        int complete = loop.indexOf("completeExecuted(posted);");
        int resume = loop.indexOf("LockSupport.unpark(posted.waiter());");
        assertTrue(body > 0 && served > body && complete > served && resume > complete,
                "run, empty the slot, complete, then resume the waiter");
        // FIX11: the end decision moved into the pure leaseEndReason (tested below); the loop
        // feeds it the live pool state, the queue and the lease's clocks.
        assertTrue(loop.contains("leaseEndReason(RegionScheduler.poolRunning(), !ROUTED.isEmpty(), now,\n"
                        + "                    lease.lastResumeNanos, lease.openedNanos)"),
                "every lease end bound is checked in the loop");
        String decision = section(commands, "static int leaseEndReason(",
                "private static void completeExecuted");
        assertTrue(decision.contains("!poolRunning ? END_FAIL")
                        && decision.contains("queued ? END_QUEUE")
                        && decision.contains("LEASE_IDLE_NANOS ? END_IDLE")
                        && decision.contains("LEASE_MAX_NANOS ? END_MAX"),
                "every lease end bound is in the decision");
        // Exactly four routed execution sites: the fenced batch, the bounded drain of Main's
        // player-order waits (FIX11 c5), the leased loop, and FIX11 item 4's lend (a ridden-tree
        // body under its own island's lent claim, pinned by RiddenTreeLendWiringTest).
        assertEquals(3, count(commands, "execute(command)") + count(commands, "execute(posted)")
                + count(commands, "execute(owned)"));
        assertEquals(1, count(commands, "() -> execute(rc)"));
        assertEquals(4, count(commands, "() -> execute("));
    }

    @Test
    void theWaiterResumesInsideTheFrameOnlyOnItsOwnCompletedFuture() throws Exception {
        String commands = source("common/regions/IslandCommands.java");
        String park = section(commands, "private static boolean parkCommandWaiterForGlobalFence(",
                "private static boolean commandWaiterParkedForGlobalFence(");
        int wait = park.indexOf("while (rs.globalFenceIntentMatches(frame) && !completedInLease(frame, owner, fut))");
        assertTrue(wait > 0 && park.contains("if (fut == null || !fut.succeeded()) return false;")
                        && park.contains("lease.frame == frame && lease.owner == owner"),
                "only successful completion for this claimant in this exact lease permits early resume");
        assertTrue(park.indexOf("worker.parkedCommandFence = null;", wait) > wait,
                "the acknowledgement is removed before the waiter returns to its unit");
    }

    @Test
    void theLeaseEndsBeforeTheUnitTailAndCompletion() throws Exception {
        String unit = source("common/regions/IslandTickUnit.java");
        String phases = section(unit, "private Throwable completePhases(", "private Throwable finishAndRetire(");
        int end = phases.indexOf("IslandCommands.endLeaseAtUnitEnd(rs, island);");
        int tail = phases.indexOf("island logical clock changed mid-unit: ");
        int completion = phases.indexOf("CompletionPlan completion = prepareCompletion(island, start);");
        String finish = section(unit, "private Throwable finishAttempt(", "island.clearClaim();");
        assertTrue(end > 0 && tail > end && completion > tail
                        && finish.indexOf("completePhases(failure)") < finish.indexOf("containerClaims.close();")
                        && finish.contains("completePhases(failure)"),
                "close the lease before committing the logical unit or returning its claims");
        assertEquals(1, count(unit, "IslandCommands.endLeaseAtUnitEnd("));
    }

    /** FIX11: the fail end wins over every other end once the pool has stopped. */
    @Test
    void aStoppedPoolEndsTheLeaseWithTheFailEnd() {
        long t = 1_000_000_000L;
        assertEquals(IslandCommands.END_FAIL, IslandCommands.leaseEndReason(false, false, t, t, t));
        assertEquals(IslandCommands.END_FAIL, IslandCommands.leaseEndReason(false, true, t, t, t));
        assertEquals(IslandCommands.END_FAIL, IslandCommands.leaseEndReason(false, true,
                t + IslandCommands.LEASE_MAX_NANOS + IslandCommands.LEASE_IDLE_NANOS, t, t));
        assertEquals(IslandCommands.END_QUEUE, IslandCommands.leaseEndReason(true, true, t, t, t));
        assertEquals(IslandCommands.END_IDLE, IslandCommands.leaseEndReason(true, false,
                t + IslandCommands.LEASE_IDLE_NANOS, t, t));
        assertEquals(IslandCommands.END_MAX, IslandCommands.leaseEndReason(true, false,
                t + IslandCommands.LEASE_MAX_NANOS, t + IslandCommands.LEASE_MAX_NANOS, t));
        assertEquals(0, IslandCommands.leaseEndReason(true, false, t, t, t));
    }

    /**
     * FIX11: the fail end, driven on the slot. The owner fails while a lessee posts: every item is
     * either served, refused (the lessee takes the routed path) or handed back by forceClose as
     * stranded (the owner fails its future), never lost and never served twice.
     */
    @Test
    void failEndHandsBackOrRefusesEveryConcurrentPost() throws Exception {
        for (int round = 0; round < 2_000; round++) {
            LeaseSlot<Integer> slot = new LeaseSlot<>();
            int served = 0;
            CountDownLatch start = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger posted = new java.util.concurrent.atomic.AtomicInteger();
            Thread lessee = new Thread(() -> {
                await(start);
                for (int i = 1; i <= 4; i++) {
                    if (slot.submit(i)) {
                        posted.incrementAndGet();
                        while (slot.posted() != null && !slot.closed()) Thread.onSpinWait();
                    } else {
                        refused.incrementAndGet();
                        if (slot.closed()) {
                            refused.addAndGet(4 - i);
                            return;
                        }
                    }
                }
            });
            lessee.start();
            start.countDown();
            // Owner: serve a little, then fail (the pool stopped or a body threw).
            for (int spins = 0; spins < round % 7; spins++) {
                Integer item = slot.posted();
                if (item != null) {
                    slot.served(item);
                    served++;
                }
            }
            Integer stranded = slot.forceClose();
            lessee.join();
            assertTrue(slot.closed());
            assertFalse(slot.submit(99), "a closed slot refuses every later post");
            int handedBack = stranded == null ? 0 : 1;
            assertEquals(posted.get(), served + handedBack, "every accepted post is served or handed back");
            assertEquals(4, posted.get() + refused.get(), "every post is accepted or refused");
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String section(String text, String startNeedle, String endNeedle) {
        int start = text.indexOf(startNeedle);
        int end = text.indexOf(endNeedle, Math.max(0, start + startNeedle.length()));
        assertTrue(start >= 0 && end > start,
                () -> "source section not found: " + startNeedle + " .. " + endNeedle);
        return text.substring(start, end);
    }

    private static int count(String text, String needle) {
        int matches = 0;
        for (int at = 0; (at = text.indexOf(needle, at)) >= 0; at += needle.length()) {
            matches++;
        }
        return matches;
    }

    private static String source(String relative) throws Exception {
        Path root = Path.of("").toAbsolutePath();
        while (root != null) {
            Path direct = root.resolve("src/main/java/com/axalotl/fabrolia").resolve(relative);
            Path common = root.resolve("common/src/main/java/com/axalotl/fabrolia")
                    .resolve(relative);
            if (Files.isRegularFile(direct)) return Files.readString(direct);
            if (Files.isRegularFile(common)) return Files.readString(common);
            root = root.getParent();
        }
        throw new IllegalStateException("cannot locate source: " + relative);
    }
}
