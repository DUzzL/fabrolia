package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exactly-once pins for the autonomous island pacer's pure ticket authority. */
class AutonomousPacerTicketStateTest {

    @Test
    void nonBodyAttemptsUseTheClaimRetryCadence() {
        assertEquals(2_000_000L, TemporalControl.Pacer.retryDelayNanos(
                IslandTickUnit.AttemptOutcome.NO_BODY));
        assertEquals(2_000_000L, TemporalControl.Pacer.retryDelayNanos(
                IslandTickUnit.AttemptOutcome.RETIRED));
        assertEquals(50_000_000L, TemporalControl.Pacer.retryDelayNanos(
                IslandTickUnit.AttemptOutcome.HOLD),
                "a readiness hold retries at vanilla's 20 Hz tick cadence");
    }

    @Test
    void terminalReceiptWakesItsRegisteredPacer() throws Exception {
        var constructor = IslandTickUnit.AttemptReceipt.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        IslandTickUnit.AttemptReceipt receipt = constructor.newInstance();
        TemporalControl.Pacer pacer = new TemporalControl.Pacer();
        java.util.concurrent.CountDownLatch registered = new java.util.concurrent.CountDownLatch(1);
        // The pacer's shape: register, then park until terminal. A lost wake-up
        // leaves it parked for the whole (here: one minute) park bound.
        Thread watcher = new Thread(() -> {
            receipt.wakeOnTerminal(pacer);
            registered.countDown();
            while (!receipt.isDone()) {
                java.util.concurrent.locks.LockSupport.parkNanos(60_000_000_000L);
            }
        }, "receipt-watcher");
        watcher.setDaemon(true);
        pacerThread(pacer, watcher);
        watcher.start();
        assertTrue(registered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        receipt.commitOutcome(IslandTickUnit.AttemptOutcome.ADVANCED, 4L, 5L);
        receipt.finishSuccessfully();
        watcher.join(5_000L);
        assertFalse(watcher.isAlive(), "the terminal edge must wake the watching pacer");
    }

    @Test
    void aWakeWhoseUnparkAnotherParkAbsorbedStillCutsTheIdleParkShort() throws Exception {
        TemporalControl.Pacer pacer = new TemporalControl.Pacer();
        pacerThread(pacer, Thread.currentThread());
        Thread waker = new Thread(pacer::wake, "receipt-terminal");
        waker.start();
        waker.join(5_000L);
        assertFalse(waker.isAlive());
        // The daemon parks inside the DelayQueue lock or a scheduler monitor
        // between its isDone sweep and its idle park; such a park returns on
        // (and so consumes) the wake's permit.
        java.util.concurrent.locks.LockSupport.parkNanos(5_000_000_000L);
        long start = System.nanoTime();
        pacer.parkUntilDue();
        long parkedNanos = System.nanoTime() - start;
        assertTrue(parkedNanos < 10_000_000L,
                "a signalled wake must not wait out the 25 ms idle park: " + parkedNanos + " ns");
    }

    private static void pacerThread(TemporalControl.Pacer pacer, Thread owner) throws Exception {
        var field = TemporalControl.Pacer.class.getDeclaredField("thread");
        field.setAccessible(true);
        field.set(pacer, owner);
    }

    @Test
    void duplicateOrLaterArmCannotCreateASecondQueuedAuthority() {
        TemporalControl.Pacer.TicketState state = new TemporalControl.Pacer.TicketState();
        var first = state.arm(7, 1_000, 1_000, false);

        assertNotNull(first);
        assertNull(state.arm(7, 1_000, 1_000, false));
        assertNull(state.arm(7, 1_000, 1_100, false));

        // Main's watchdog cannot preempt the exact queued frontier.
        var earlier = state.arm(7, 1_000, 900, false);
        assertNull(earlier);
        assertTrue(state.begin(first));
        assertNull(state.arm(7, 1_000, 800, false),
                "same-generation watchdogs cannot overlap an in-flight attempt");
    }

    @Test
    void aReleaseRecalculatesOnlyTheRemainingDelayWithoutShiftingTheTick() {
        for (long now : new long[]{100, 8_000, 32_020_374_012_000L}) {
            var state = new TemporalControl.Pacer.TicketState();
            var queued = state.arm(1, 8_000, now + 5_000, false);
            var early = state.prepareEarlier(queued, 1, now, 7_000);
            assertEquals(now + 1_000, early.fireAtNanos());
            assertEquals(8_000, early.deadlineNanos());
            var afterDrift = state.prepareEarlier(queued, 1, now + 100, 7_125);
            assertEquals(now + 975, afterDrift.fireAtNanos());
            assertEquals(8_000, afterDrift.deadlineNanos());
            assertEquals(now, state.prepareEarlier(queued, 1, now, 8_001).fireAtNanos());
        }
    }

    @Test
    void aSignalQueuedBeforeCancellationCannotPullAnIdenticallyNumberedReplacement() {
        var first = new TemporalControl.Pacer.TicketState();
        var stale = first.arm(4, 600, 2_000, false);
        first.cancel();
        var replacement = new TemporalControl.Pacer.TicketState();
        var live = replacement.arm(4, 600, 2_000, false);
        assertEquals(stale, live, "a restarted ticket sequence can reuse every numeric field");
        assertNull(replacement.prepareEarlier(stale, 4, 900, 700));
        assertEquals(900, replacement.prepareEarlier(live, 4, 900, 700).fireAtNanos());
    }

    @Test
    void generationTransitionInvalidatesAnInFlightAttempt() {
        TemporalControl.Pacer.TicketState state = new TemporalControl.Pacer.TicketState();
        var oldRate = state.arm(11, 2_000, 2_000, false);
        assertTrue(state.begin(oldRate));

        var newRate = state.arm(12, 2_000, 2_000, false);
        assertNotNull(newRate, "a new pacing generation must reseed immediately");
        assertFalse(state.finish(oldRate.id()),
                "the old attempt receipt cannot re-arm over the transition");
        assertTrue(state.begin(newRate));
        assertTrue(state.finish(newRate.id()));
    }

    @Test
    void unitBoundaryReplacesAttemptBeforeItsReceiptIsPolled() {
        TemporalControl.Pacer.TicketState state = new TemporalControl.Pacer.TicketState();
        var attempt = state.arm(21, 3_000, 3_000, false);
        assertTrue(state.begin(attempt));

        var successor = state.arm(21, 4_000, 4_000, true);
        assertNotNull(successor);
        assertFalse(state.finish(attempt.id()),
                "completion publication, not the stale receipt, owns the successor");
        assertTrue(state.begin(successor));
    }

    @Test
    void refusalFinishHandsAuthorityBackAndCancelMakesEveryTicketStale() {
        TemporalControl.Pacer.TicketState state = new TemporalControl.Pacer.TicketState();
        var refused = state.arm(31, 5_000, 5_000, false);
        assertTrue(state.begin(refused));
        assertTrue(state.finish(refused.id()));

        var retry = state.arm(31, 5_000, 5_100, false);
        assertNotNull(retry);
        state.cancel();
        assertFalse(state.begin(retry));
        assertFalse(state.finish(retry.id()));
    }

    @Test
    void claimReleasePullsExactlyTheRefusedRetryAndNeverBeforeTheDeadline() {
        TemporalControl.Pacer.TicketState state = new TemporalControl.Pacer.TicketState();
        var refused = state.arm(41, 5_000, 5_000, false);
        assertTrue(state.begin(refused));
        assertNull(state.prepareEarlier(refused, 41, 6_000, 6_000),
                "an in-flight attempt is not a queued retry");
        assertTrue(state.finish(refused.id()));
        var claimRetry = state.arm(41, 5_000, 8_000, false);

        assertNull(state.prepareEarlier(refused, 41, 6_000, 6_000),
                "only the exact refused retry is pulled, not whatever is queued now");
        var pulled = state.prepareEarlier(claimRetry, 41, 6_000, 6_000);
        assertNotNull(pulled);
        assertEquals(6_000, pulled.fireAtNanos(), "a released claim fires at release");
        assertEquals(5_000, pulled.deadlineNanos());
        assertTrue(pulled.id() > claimRetry.id(), "the pulled ticket supersedes the queued retry");

        var future = state.arm(42, 10_000, 10_000, false);
        assertNull(state.prepareEarlier(future, 42, 6_000, 6_000),
                "a ticket already at its deadline is not pulled earlier");
        assertNull(state.prepareEarlier(claimRetry, 41, 6_000, 6_000),
                "a replaced retry is not resurrected");
        assertTrue(state.begin(future));
    }

    /** FIX10 write landing, P: a landing pulls a queued ticket below its boundary to now. */
    @Test
    void aLandingPullsOnlyAQueuedTicketBelowItsBoundaryAndKeepsItsDeadline() {
        TemporalControl.Pacer.TicketState state = new TemporalControl.Pacer.TicketState();
        var queued = state.arm(51, 5_000, 5_000, false);
        assertNull(state.prepareLandingPull(52, 1_000, 6_000), "another pacing generation");
        assertNull(state.prepareLandingPull(51, 1_000, 5_000), "a deadline at the boundary waits for it");
        assertNull(state.prepareLandingPull(51, 5_000, 6_000), "a ticket already due fires anyway");
        var pulled = state.prepareLandingPull(51, 1_000, 6_000);
        assertNotNull(pulled);
        assertEquals(1_000, pulled.fireAtNanos(), "it fires now");
        assertEquals(5_000, pulled.deadlineNanos(), "and keeps its deadline");
        assertTrue(pulled.id() > queued.id(), "the pull supersedes the queued ticket once accepted");
        assertTrue(state.begin(queued), "preparing a pull changes nothing until it is accepted");
        assertNull(state.prepareLandingPull(51, 1_000, 6_000), "an in-flight attempt is not queued");
        assertTrue(state.finish(queued.id()));
        var unpaced = state.arm(51, 0, 2_000, false);
        assertNotNull(unpaced);
        assertNull(state.prepareLandingPull(51, 1_000, 6_000), "a ticket without a deadline is not pulled");
    }

    @Test
    void normalStopRetiresTheExactDaemonAndAllowsAFreshOwner() throws Exception {
        TemporalControl.Pacer pacer = new TemporalControl.Pacer();
        Thread first = null;
        Thread second = null;
        try {
            pacer.ensureStarted();
            first = pacer.ownerThreadForTest();
            assertNotNull(first);
            assertTrue(first.isAlive());

            Thread.currentThread().interrupt();
            pacer.shutdownNormally();
            assertTrue(Thread.currentThread().isInterrupted(),
                    "joining the old daemon must preserve Main's interrupt status");
            Thread.interrupted(); // do not leak the deliberate flag into JUnit
            first.join(2_000L);
            assertFalse(first.isAlive());
            assertNull(pacer.ownerThreadForTest(),
                    "a terminal daemon identity must not suppress the next start");

            pacer.ensureStarted();
            second = pacer.ownerThreadForTest();
            assertNotNull(second);
            assertNotSame(first, second);
            assertTrue(second.isAlive());
        } finally {
            Thread.interrupted();
            pacer.shutdownNormally();
            Thread owner = pacer.ownerThreadForTest();
            if (owner != null) owner.join(2_000L);
            if (second != null) second.join(2_000L);
        }
    }
}
