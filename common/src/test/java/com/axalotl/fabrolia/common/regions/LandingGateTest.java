package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * FIX10 write landing: every wait (W1 head hold, W2 landing sync, W3 hold during a landing, W4
 * detector sample hold, P pulled start) with its bound, its counter and its timeout, which falls
 * back to the FIX8 behaviour. The gate runs against a fake server: the test thread is Main, and
 * the pacer's visits are explicit {@code admit} calls.
 */
@org.junit.jupiter.api.parallel.ResourceLock("fabrolia.landingGate.active")
class LandingGateTest {
    private static final long MS = 1_000_000L;
    private static final long TICK = 50 * MS;
    private static final long CAP = LandingGate.HOLD_CAP_NANOS;

    /** One paced island as the scan sees it. */
    private static final class Paced {
        final LandingGate.Island gate = new LandingGate.Island();
        long next;
        boolean running;
        boolean blocked;
        boolean hopeless;
    }

    static final class FakeEnv implements LandingGate.Env {
        long now = 1_000 * TICK; // On the grid.
        long step = MS;
        int wakes;
        int scans;
        long scannedTick;
        boolean fenceWindow;
        boolean inCallback;
        long nextTrigger = LandingGate.NO_TICK;
        final List<Paced> islands = new ArrayList<>();
        Runnable pacer = () -> { };

        @Override
        public long nanoTime() {
            return now;
        }

        @Override
        public long boundaryAfter(long instant) {
            return (Math.floorDiv(instant, TICK) + 1) * TICK;
        }

        @Override
        public long boundaryAtOrBefore(long instant) {
            return Math.floorDiv(instant, TICK) * TICK;
        }

        @Override
        public void scan(long tick, long boundary, boolean fenced, LandingGate.Scan out) {
            scans++;
            scannedTick = tick;
            for (Paced p : islands) {
                out.add(fenced ? LandingGate.classify(p.gate, p.next, false, false, boundary)
                        : LandingGate.classify(p.gate, p.next, p.running, p.blocked, boundary));
                if (p.hopeless && !fenced) out.hopeless++;
            }
            // The pacer and the workers act while Main waits for the next scan.
            if (!fenced) pacer.run();
        }

        long lastLimit;

        @Override
        public void waitStep(long limitNanos) {
            lastLimit = limitNanos;
            now += step;
        }

        @Override
        public void wakePacer() {
            wakes++;
        }

        @Override
        public boolean fenceWindowHeld() {
            return fenceWindow;
        }

        @Override
        public boolean inScheduledFunctionCallback() {
            return inCallback;
        }

        @Override
        public long nextMainResidentTrigger() {
            return nextTrigger;
        }
    }

    private final FakeEnv env = new FakeEnv();
    private final LandingGate gate = new LandingGate(env);

    @AfterEach
    void uninstall() {
        LandingGate.uninstall(gate);
    }

    private static long stat(LandingGate gate, String name) {
        Matcher m = Pattern.compile(" " + name + "=(-?\\d+)").matcher(gate.describe());
        assertTrue(m.find(), name);
        return Long.parseLong(m.group(1));
    }

    /** Main starts the frame of game tick {@code tick}, scheduled at {@code env.now}. */
    private void frame(long tick) {
        gate.beginMainFrame(true, TICK, tick - 1, env.now + TICK);
    }

    /**
     * Main runs tick 100 and a Main-resident function is due in tick 101: after the timer queue
     * and the overworld's publication the ceiling is the boundary of tick 101 (look-ahead).
     */
    private long armHead() {
        env.nextTrigger = 101;
        frame(100);
        gate.beginTimerTick();
        gate.endTimerTick(100);
        gate.afterWorldClock();
        long boundary = env.now + TICK;
        assertEquals(1, stat(gate, "landHeadArms"));
        return boundary;
    }

    /** Pacer visits until the gate lets the unit start; returns the number of visits. */
    private int holdUntilStart(LandingGate.Island island, long deadline, long levelTick) {
        int visits = 0;
        while (true) {
            long decision = gate.admit(island, LandingGate.OWN_PACE, deadline, env.now, levelTick);
            visits++;
            if (decision <= 0) return visits;
            assertTrue(decision <= LandingGate.HOLD_RETRY_NANOS, "a hold retries within 250 us");
            env.now += decision;
            assertTrue(visits < 10_000);
        }
    }

    // ---- no write, no wait

    @Test
    void withoutACeilingADueUnitStartsAndAFutureOneIsNotDue() {
        var island = new LandingGate.Island();
        assertEquals(0, gate.admit(island, LandingGate.OWN_PACE, env.now - MS, env.now, Long.MAX_VALUE));
        assertEquals(env.now - MS, island.started);
        assertEquals(0, island.admitting);
        assertEquals(LandingGate.NOT_DUE, gate.admit(island, LandingGate.OWN_PACE, env.now + MS, env.now, Long.MAX_VALUE));
        assertEquals(0, island.admitting);
        assertEquals(0, gate.admit(island, LandingGate.OWN_PACE, 0, env.now, Long.MAX_VALUE), "an unpaced unit");
        assertEquals(0, stat(gate, "holdW1") + stat(gate, "holdW3") + stat(gate, "holdW4"));
    }

    // ---- W1 head hold

    @Test
    void w1HoldsADueUnitAtOrBeyondTheCeilingAndReleasesItWhenTheCeilingMoves() {
        long boundary = armHead();
        var below = new LandingGate.Island();
        var beyond = new LandingGate.Island();
        env.now = boundary + MS;
        assertEquals(0, gate.admit(below, LandingGate.OWN_PACE, boundary - MS, env.now, Long.MAX_VALUE), "below the ceiling");
        long hold = gate.admit(beyond, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE);
        assertTrue(hold > 0 && hold <= LandingGate.HOLD_RETRY_NANOS);
        assertEquals(0, beyond.admitting, "a held unit is not admitting");
        assertEquals(1, stat(gate, "holdW1"));
        // Main reaches tick 101: the timer queue ran and the ceiling of tick 101 ends.
        env.now += 5 * MS;
        frame(101);
        gate.beginTimerTick();
        env.nextTrigger = LandingGate.NO_TICK;
        gate.endTimerTick(101);
        gate.afterWorldClock();
        assertEquals(0, gate.admit(beyond, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE));
        assertEquals(boundary, beyond.heldDeadline, "the held unit keeps its phase");
        assertEquals(0, stat(gate, "holdW1Timeouts"));
        assertEquals(5000, stat(gate, "holdW1WallMicros"));
        assertEquals(5000, stat(gate, "holdW1ChargedMicros"));
    }

    @Test
    void w1TimesOutAfterTheCapAndThatUnitStartsAsInFix8() {
        long boundary = armHead();
        var island = new LandingGate.Island();
        env.now = boundary;
        long start = env.now;
        holdUntilStart(island, boundary, Long.MAX_VALUE);
        assertEquals(CAP, env.now - start, "released exactly at the cap");
        assertEquals(1, stat(gate, "holdW1Timeouts"));
        assertEquals(boundary, island.passDeadline);
        assertEquals(boundary, island.started);
        assertEquals(CAP / 1000, stat(gate, "holdW1ChargedMaxMicros"));
        // The passed unit is never held again, and the next landing takes a fresh boundary.
        assertEquals(0, gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE));
        assertEquals(1, stat(gate, "holdW1"));
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        assertEquals(0, stat(gate, "landAtHeld"), "a broken ceiling is no exact boundary");
        assertEquals(1, stat(gate, "landTail"));
        gate.afterGlobalFence();
    }

    @Test
    void aTailWriteBeforeTheHeadTickLandsAtTheHeldCeiling() {
        long boundary = armHead();
        long[] seen = new long[1];
        env.pacer = () -> seen[0] = gate.pullBoundary();
        env.islands.add(new Paced());
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        assertEquals(boundary, seen[0]);
        assertEquals(1, stat(gate, "landAtHeld"));
        gate.fenceHeld();
        gate.afterGlobalFence();
        assertEquals(1, stat(gate, "landExact"));
    }

    @Test
    void theBudgetRefillsAtATenthOfRealTime() {
        long boundary = armHead();
        var island = new LandingGate.Island();
        env.now = boundary;
        holdUntilStart(island, boundary, Long.MAX_VALUE);
        // 200 ms later the next unit is held again: the budget refilled by 20 ms only.
        env.now += 200 * MS;
        long start = env.now;
        holdUntilStart(island, boundary + TICK, Long.MAX_VALUE);
        assertEquals(20 * MS, env.now - start, 1_000);
        assertEquals(2, stat(gate, "holdW1Timeouts"));
        // After a quiet second the budget is full again.
        env.now += 1_000 * MS;
        start = env.now;
        holdUntilStart(island, boundary + 2 * TICK, Long.MAX_VALUE);
        assertEquals(CAP, env.now - start);
    }

    @Test
    void timeUnderAnAllIslandFenceIsNotCharged() {
        long boundary = armHead();
        var island = new LandingGate.Island();
        env.now = boundary;
        assertTrue(gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) > 0);
        env.now += 10 * MS;
        // A plain fence (no landing) holds every island for 300 ms.
        gate.beforeGlobalFence();
        env.now += 300 * MS;
        gate.afterGlobalFence();
        long start = env.now;
        holdUntilStart(island, boundary, Long.MAX_VALUE);
        assertEquals(CAP - 10 * MS, env.now - start, "only the 10 ms outside the fence were charged");
        assertEquals(CAP / 1000, stat(gate, "holdW1ChargedMaxMicros"));
        assertEquals(300_000, stat(gate, "holdW1FencedMicros"));
        assertEquals((CAP + 300 * MS) / 1000, stat(gate, "holdW1WallMaxMicros"));
        assertEquals(300_000, stat(gate, "holdW1WallMaxFencedMicros"));
    }

    /** The charge is the real time held: a pacer that comes back late is charged in full. */
    @Test
    void aLatePacerVisitIsChargedInFull() {
        long boundary = armHead();
        var island = new LandingGate.Island();
        env.now = boundary;
        assertTrue(gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) > 0);
        env.now += 400 * MS; // The pacer came back late.
        assertEquals(0, gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE));
        assertEquals(1, stat(gate, "holdW1Timeouts"));
        assertEquals(400_000, stat(gate, "holdW1ChargedMaxMicros"));
    }

    // ---- Main moved its schedule: a late server skipped ticks, or a paused game goes on

    @Test
    void theTickOfAUnitSaysWhetherItLiesBelowTheCeiling() {
        long boundary = armHead();
        env.now = boundary + 40 * TICK;
        assertEquals(0, gate.admit(new LandingGate.Island(), 100, env.now - MS, env.now, Long.MAX_VALUE),
                "due long after the ceiling was raised, but the unit is a tick below it");
        assertTrue(gate.admit(new LandingGate.Island(), 101, boundary - TICK, env.now, Long.MAX_VALUE) > 0);
        assertEquals(1, stat(gate, "holdW1"));
    }

    @Test
    void aLandingAsksTheIslandsForItsTick() {
        armHead();
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        assertEquals(101, env.scannedTick);
        env.scannedTick = 0;
        gate.fenceHeld();
        assertEquals(101, env.scannedTick);
        gate.afterGlobalFence();
    }

    @Test
    void onMainsClockTheLastTickOfAnIslandSaysWhatItOwes() {
        assertEquals(LandingGate.INCOMPLETE, LandingGate.classify(98, false, false, 100));
        assertEquals(LandingGate.BLOCKED, LandingGate.classify(98, false, true, 100));
        assertEquals(LandingGate.COMPLETE, LandingGate.classify(99, false, false, 100));
        assertEquals(LandingGate.INCOMPLETE, LandingGate.classify(99, true, false, 100), "its claim is still held");
        assertEquals(LandingGate.PASSED, LandingGate.classify(100, false, false, 100));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void theScanCountsTicksNotTimes() throws Exception {
        TickDomainsProductionPathTest.bootstrapMinecraft();
        var lifecycle = TestUnsafe.field(RegionScheduler.class, "lifecycleState");
        var accepting = TestUnsafe.field(RegionScheduler.class, "accepting");
        Object state = lifecycle.get(null);
        boolean accepted = accepting.getBoolean(null);
        try (var f = new RegionPreparationRoutedCommandTest.Fixture()) {
            lifecycle.set(null, Enum.valueOf((Class) lifecycle.getType(), "RUNNING"));
            accepting.setBoolean(null, true);
            TestUnsafe.set(RegionizedServer.class, f.runtime, "temporalSessions", List.of());
            MainClock.publishForTest(100, 1_000 * TICK, TICK);
            var server = new LandingGate.ServerEnv(null);
            // Main skipped 40 ticks since it raised the ceiling of tick 101; the island owes its units 98 to 100.
            long raised = MainClock.boundaryOf(101) - 40 * TICK;
            f.island.logicalTick = 97;
            f.island.nextDeadlineNanos = MainClock.boundaryOf(98);
            for (boolean fenced : new boolean[]{false, true}) {
                var scan = new LandingGate.Scan();
                server.scan(101, raised, fenced, scan);
                assertEquals(1, scan.incomplete, "fenced: " + fenced);
            }
            f.island.logicalTick = 100;
            f.island.nextDeadlineNanos = MainClock.boundaryOf(101);
            for (boolean fenced : new boolean[]{false, true}) {
                var scan = new LandingGate.Scan();
                server.scan(101, raised, fenced, scan);
                assertEquals(0, scan.incomplete + scan.passed + scan.blocked, "fenced: " + fenced);
            }
        } finally {
            lifecycle.set(null, state);
            accepting.setBoolean(null, accepted);
            MainClock.resetForTest();
        }
    }

    // ---- landing: W2, W3, P

    @Test
    void aTailWriteLandsAtTheNextBoundaryAndPullsUnitsBelowIt() {
        frame(100);
        env.now += 20 * MS;
        long boundary = env.boundaryAfter(env.now);
        var pulled = new Paced();
        pulled.next = boundary - 10 * MS; // Not due yet.
        env.islands.add(pulled);
        long[] early = new long[1];
        env.pacer = () -> {
            if (pulled.next == 0) return;
            assertEquals(boundary, gate.pullBoundary());
            long decision = gate.admit(pulled.gate, LandingGate.OWN_PACE, pulled.next, env.now, Long.MAX_VALUE);
            early[0] = -decision;
            pulled.next = 0; // It ran and completed.
        };
        LandingGate.install(gate);
        LandingGate.markTail();
        gate.beforeGlobalFence();
        assertEquals(20 * MS, early[0], "pulled 20 ms ahead of its deadline");
        assertEquals(boundary - 10 * MS, pulled.gate.pulledDeadline);
        assertEquals(0, gate.pullBoundary(), "the pull ends with the sync");
        gate.fenceHeld();
        gate.afterGlobalFence();
        assertEquals(1, stat(gate, "landTail"));
        assertEquals(1, stat(gate, "landExact"));
        assertEquals(1, stat(gate, "landPulled"));
        assertEquals(20_000, stat(gate, "landPulledMicros"));
        assertEquals(1, stat(gate, "landBehind"));
        assertEquals(0, stat(gate, "landSyncTimeouts"));
        assertTrue(env.wakes >= 2, "the pacer is woken for the pull and after the release");
    }

    /** An overloaded island cost Main 150 ms per command, and the command landed late there all the same. */
    @Test
    void w2DoesNotWaitForAnIslandThatCannotCatchUpInTime() {
        assertFalse(LandingGate.cannotCatchUp(95, 100, 200 * MS, TICK), "four ticks behind: only late");
        assertFalse(LandingGate.cannotCatchUp(94, 100, 44 * MS, TICK), "it catches up by itself");
        assertTrue(LandingGate.cannotCatchUp(94, 100, 51 * MS, TICK));
        assertFalse(LandingGate.cannotCatchUp(94, 100, 30 * MS, 10 * MS), "five short ticks fit into the wait");
        assertFalse(LandingGate.cannotCatchUp(99, 100, 400 * MS, TICK), "complete");

        frame(100);
        long boundary = env.boundaryAfter(env.now);
        var overloaded = new Paced();
        overloaded.running = true;
        overloaded.next = boundary - 6 * TICK;
        overloaded.hopeless = true;
        env.islands.add(overloaded);
        long start = env.now;
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        assertEquals(start, env.now);
        gate.fenceHeld();
        gate.afterGlobalFence();
        assertEquals(1, stat(gate, "landHopeless"));
        assertEquals(0, stat(gate, "landSyncTimeouts"));
        assertEquals(1, stat(gate, "landInexact"));

        // Beside it, one that is only late is waited for as before.
        var late = new Paced();
        late.running = true;
        late.next = boundary - TICK;
        env.islands.add(late);
        env.pacer = () -> {
            if (env.now >= start + 20 * MS) {
                late.running = false;
                late.next = boundary + TICK;
            }
        };
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        assertEquals(20 * MS, env.now - start, 2 * MS);
        assertEquals(2, stat(gate, "landHopeless"));
    }

    @Test
    void w2WaitsForARunningIslandAndTimesOutAfterTheSyncBound() {
        frame(100);
        long boundary = env.boundaryAfter(env.now);
        var stuck = new Paced();
        stuck.running = true;
        stuck.next = boundary - TICK;
        env.islands.add(stuck);
        long start = env.now;
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        assertEquals(LandingGate.SYNC_NANOS + MS, env.now - start, MS);
        assertEquals(1, stat(gate, "landSyncTimeouts"));
        assertTrue(stat(gate, "landWaitMaxMicros") >= LandingGate.SYNC_NANOS / 1000);
        // FIX11 26.4 (item 5): every step of the wait gets the sync bound, so its routed drain
        // starts no body past it.
        assertEquals(start + LandingGate.SYNC_NANOS, env.lastLimit);
        // Under the fence the island's unit below the boundary is still owed: inexact.
        gate.fenceHeld();
        gate.afterGlobalFence();
        assertEquals(1, stat(gate, "landInexact"));
        assertEquals(0, stat(gate, "landExact"));
    }

    @Test
    void w2EndsAsSoonAsEveryIslandCompletedBelowTheBoundary() {
        frame(100);
        long boundary = env.boundaryAfter(env.now);
        var busy = new Paced();
        busy.running = true;
        busy.next = boundary + TICK;
        env.islands.add(busy);
        env.pacer = () -> {
            if (env.scans == 4) busy.running = false;
        };
        long start = env.now;
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        assertEquals(4 * MS, env.now - start);
        assertEquals(0, stat(gate, "landSyncTimeouts"));
        assertEquals(4000, stat(gate, "landWaitMaxMicros"));
        gate.fenceHeld();
        gate.afterGlobalFence();
        assertEquals(1, stat(gate, "landExact"));
    }

    @Test
    void aBlockedIslandDoesNotDelayTheLandingBeyondItsBound() {
        frame(100);
        long boundary = env.boundaryAfter(env.now);
        var blocked = new Paced();
        blocked.blocked = true;
        blocked.next = boundary - TICK;
        env.islands.add(blocked);
        long start = env.now;
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        assertEquals(0, env.now - start, "Main itself keeps it from running: the fence takes it");
        assertEquals(1, stat(gate, "landBlocked"));
        gate.afterGlobalFence();
    }

    @Test
    void w3HoldsAnIslandThatReachesTheBoundaryWhileMainLands() {
        frame(100);
        env.now += 49 * MS;
        long boundary = env.boundaryAfter(env.now);
        var owed = new Paced();
        owed.running = true;
        owed.next = boundary - TICK;
        var ahead = new Paced();
        ahead.next = boundary;
        env.islands.add(owed);
        env.islands.add(ahead);
        long[] decision = new long[1];
        env.pacer = () -> {
            if (env.now >= boundary && decision[0] == 0) {
                decision[0] = gate.admit(ahead.gate, LandingGate.OWN_PACE, ahead.next, env.now, Long.MAX_VALUE);
                owed.running = false;
                owed.next = boundary + TICK;
            }
        };
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        assertTrue(decision[0] > 0, "held at the landing ceiling");
        assertEquals(1, stat(gate, "holdW3"));
        gate.fenceHeld();
        assertEquals(1, stat(gate, "landExact"), "nobody started at or beyond the boundary");
        env.now += 2 * MS;
        gate.afterGlobalFence();
        // The write belongs to tick 100: its ceiling holds until Main ran that tick's timer queue.
        assertTrue(gate.admit(ahead.gate, LandingGate.OWN_PACE, ahead.next, env.now, Long.MAX_VALUE) > 0);
        env.now += MS;
        gate.beginTimerTick();
        gate.endTimerTick(100);
        gate.afterWorldClock();
        assertEquals(0, gate.admit(ahead.gate, LandingGate.OWN_PACE, ahead.next, env.now, Long.MAX_VALUE));
        assertEquals(boundary, ahead.gate.heldDeadline);
        assertEquals(0, stat(gate, "holdW3Timeouts"));
    }

    @Test
    void w3TimesOutAfterTheCapAndCountsTheLandingAsInexact() {
        frame(100);
        env.now += 49 * MS;
        long boundary = env.boundaryAfter(env.now);
        var owed = new Paced();
        owed.running = true;
        owed.next = boundary - TICK;
        var ahead = new Paced();
        ahead.next = boundary;
        env.islands.add(owed);
        env.islands.add(ahead);
        env.step = 250_000L;
        env.pacer = () -> {
            if (env.now >= boundary && ahead.gate.passDeadline == 0) {
                if (gate.admit(ahead.gate, LandingGate.OWN_PACE, ahead.next, env.now, Long.MAX_VALUE) <= 0) {
                    ahead.next = boundary + TICK;
                }
            }
        };
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        // The owed island never completed: W2 ran into its bound, W3 into the cap before it.
        assertEquals(1, stat(gate, "landSyncTimeouts"));
        assertEquals(1, stat(gate, "holdW3Timeouts"));
        assertEquals(boundary, ahead.gate.passDeadline);
        gate.fenceHeld();
        assertEquals(1, stat(gate, "landInexact"));
        assertEquals(1, stat(gate, "landPassed"));
        gate.afterGlobalFence();
    }

    @Test
    void aFailingLandingClearsItsCeiling() {
        frame(100);
        var island = new Paced();
        island.running = true;
        env.islands.add(island);
        env.pacer = () -> {
            throw new IllegalStateException("worker failure");
        };
        gate.mark(LandingGate.Kind.TAIL);
        assertThrows(IllegalStateException.class, gate::beforeGlobalFence);
        env.pacer = () -> { };
        var late = new LandingGate.Island();
        env.now += 2 * TICK;
        assertEquals(0, gate.admit(late, LandingGate.OWN_PACE, env.now - MS, env.now, Long.MAX_VALUE), "no ceiling left");
    }

    @Test
    void aLandingWhoseFenceEndedWithoutItsReleaseIsAbandonedAtTheNextFrame() {
        frame(100);
        long boundary = env.boundaryAfter(env.now);
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        env.now += 2 * TICK;
        frame(101);
        assertEquals(1, stat(gate, "landAbandoned"));
        assertEquals(0, gate.admit(new LandingGate.Island(), LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE));
    }

    @Test
    void sprintingOrAFrozenGameNeverLands() {
        gate.beginMainFrame(false, TICK, 99, env.now + TICK);
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        gate.afterGlobalFence();
        assertEquals(0, stat(gate, "landTail"));
        assertEquals(0, env.scans);
    }

    // ---- W4 detector sample hold

    /** Main's next tick 120 has world time divisible by 20: islands with detectors wait for its sample. */
    private long armDetector() {
        frame(119);
        gate.beginTimerTick();
        gate.endTimerTick(119);
        gate.afterWorldClock();
        assertEquals(LandingGate.DETECTORS ? 1 : 0, stat(gate, "landDetArms"));
        return env.now + TICK;
    }

    @Test
    void w4HoldsOnlyIslandsWithARecentDaylightDetectorUntilTheirLevelPublishedTheTick() {
        if (!LandingGate.DETECTORS) return;
        long boundary = armDetector();
        env.now = boundary + MS;
        var detector = new LandingGate.Island();
        detector.detectorSeen = boundary - TICK;
        var plain = new LandingGate.Island();
        var stale = new LandingGate.Island();
        stale.detectorSeen = boundary - LandingGate.DETECTOR_RECENT_NANOS - 1;
        assertEquals(0, gate.admit(plain, LandingGate.OWN_PACE, boundary, env.now, 119), "no detector: no wait");
        assertEquals(0, gate.admit(stale, LandingGate.OWN_PACE, boundary, env.now, 119), "no detector in the last two seconds");
        assertTrue(gate.admit(detector, LandingGate.OWN_PACE, boundary, env.now, 119) > 0, "its level has not published tick 120");
        assertEquals(1, stat(gate, "holdW4"));
        env.now += MS;
        assertEquals(0, gate.admit(detector, LandingGate.OWN_PACE, boundary, env.now, 120), "the level published tick 120");
        assertEquals(boundary, detector.heldDeadline);
        assertEquals(0, gate.admit(new LandingGate.Island(), LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE));
        assertEquals(0, stat(gate, "holdW4Timeouts"));
    }

    @Test
    void w4TimesOutAfterTheCap() {
        if (!LandingGate.DETECTORS) return;
        long boundary = armDetector();
        env.now = boundary;
        var detector = new LandingGate.Island();
        detector.detectorSeen = boundary - TICK;
        long start = env.now;
        holdUntilStart(detector, boundary, 119);
        assertEquals(CAP, env.now - start);
        assertEquals(1, stat(gate, "holdW4Timeouts"));
        assertEquals(boundary, detector.passDeadline);
    }

    @Test
    void theDetectorHoldEndsWithItsTick() {
        if (!LandingGate.DETECTORS) return;
        long boundary = armDetector();
        env.now = boundary + 3 * TICK;
        frame(122);
        var detector = new LandingGate.Island();
        detector.detectorSeen = boundary;
        assertEquals(0, gate.admit(detector, LandingGate.OWN_PACE, boundary + 2 * TICK, env.now, 119));
    }

    // ---- the scan's view of one island

    @Test
    void classifyReadsAdmittingBeforeStarted() {
        long b = 100 * TICK;
        var g = new LandingGate.Island();
        assertEquals(LandingGate.COMPLETE, LandingGate.classify(g, b + TICK, false, false, b));
        assertEquals(LandingGate.INCOMPLETE, LandingGate.classify(g, b - TICK, false, false, b));
        assertEquals(LandingGate.BLOCKED, LandingGate.classify(g, b - TICK, false, true, b));
        assertEquals(LandingGate.INCOMPLETE, LandingGate.classify(g, b + TICK, true, false, b));
        g.admitting = b + TICK;
        assertEquals(LandingGate.INCOMPLETE, LandingGate.classify(g, b + TICK, false, false, b),
                "a unit between its ceiling check and its start");
        g.started = b;
        assertEquals(LandingGate.PASSED, LandingGate.classify(g, b + TICK, false, false, b));
    }

    // ---- delay bases, phase keeping, feature off

    @Test
    void aScheduledFunctionCountsItsDelaysFromTheIslandsNextTick() {
        LandingGate.install(gate);
        frame(100);
        assertEquals(500, LandingGate.delayBase(500));
        gate.beginTimerTick();
        assertEquals(501, LandingGate.delayBase(500), "a head write on Main's timer queue");
        gate.endTimerTick(100);
        assertEquals(500, LandingGate.delayBase(500));
        env.inCallback = true;
        assertEquals(501, LandingGate.delayBase(500), "a Main-resident scheduled function callback");
    }

    @Test
    void aHeldOrPulledUnitKeepsItsDeadlinePhase() {
        LandingGate.install(gate);
        var g = new LandingGate.Island();
        long d = 1_000 * TICK + 7 * MS;
        assertEquals(42, LandingGate.keepPhase(g, d, 42, d + 30 * MS, TICK, false), "not held");
        g.heldDeadline = d;
        assertEquals(d + TICK, LandingGate.keepPhase(g, d, 42, d + 30 * MS, TICK, false));
        // FIX11 c2 (A): a late held unit keeps its backlog within vanilla's catch-up bound (c1: d + 2 * TICK,
        // the past deadline was skipped and the tick lost); beyond the bound whole periods are skipped.
        assertEquals(d + TICK, LandingGate.keepPhase(g, d, 42, d + 130 * MS, TICK, false));
        assertEquals(d + 60 * TICK, LandingGate.keepPhase(g, d, 42, d + 3_000 * MS, TICK, false));
        assertEquals(42, LandingGate.keepPhase(g, d, 42, d + 30 * MS, TICK, true), "a chained unit");
        g.heldDeadline = 0;
        g.pulledDeadline = d;
        assertEquals(d + TICK, LandingGate.keepPhase(g, d, 42, d + 30 * MS, TICK, false));
    }

    @Test
    void withoutAnInstalledGateEveryFacadeIsANoOp() {
        LandingGate.uninstall(gate);
        assertEquals(" landing=0", LandingGate.diagnostics());
        assertEquals(7, LandingGate.delayBase(7));
        var g = new LandingGate.Island();
        g.heldDeadline = 5;
        assertEquals(9, LandingGate.keepPhase(g, 5, 9, 100, TICK, false));
        assertDoesNotThrow(() -> {
            LandingGate.markTail();
            LandingGate.clearMark();
            LandingGate.timerTickBegins();
            LandingGate.globalFenceBegins();
            LandingGate.globalFenceHeld();
            LandingGate.globalFenceReleased();
        });
    }

    @Test
    void marksAreMainOnly() throws Exception {
        frame(100);
        Thread other = new Thread(() -> gate.mark(LandingGate.Kind.TAIL));
        other.start();
        other.join();
        gate.beforeGlobalFence();
        gate.afterGlobalFence();
        assertEquals(0, stat(gate, "landTail"));
    }

    @Test
    void rearmAdvancesChainedCeilingByOneTickEvenDuringCatchUp() {
        long boundary = armHead();
        // Main runs late (150 ms behind wall time) with consecutive head writes on ticks 101 and 102.
        env.now = boundary + 3 * TICK;
        frame(101);
        gate.beginTimerTick();
        gate.beforeGlobalFence();
        gate.fenceHeld();
        gate.afterGlobalFence();
        env.nextTrigger = 102;
        gate.endTimerTick(101);
        gate.afterWorldClock();
        // The chained ceiling for tick 102 must sit at boundary + TICK, not collapse or skip to now.
        var island = new LandingGate.Island();
        assertEquals(0, gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE), "tick 101 unit runs");
        assertTrue(gate.admit(island, LandingGate.OWN_PACE, boundary + TICK, env.now, Long.MAX_VALUE) > 0,
                "tick 102 unit is held at the chained ceiling");
        assertEquals(2, stat(gate, "landHeadArms"));
    }

    @Test
    void w1TransitionsToW3WithoutDrainingW1BudgetAndRefillsOnW3() {
        long boundary = armHead();
        var owed = new Paced();
        owed.running = true;
        owed.next = boundary - TICK;
        var ahead = new Paced();
        ahead.next = boundary;
        env.islands.add(owed);
        env.islands.add(ahead);
        env.now = boundary;
        // Hold in W1 for 30 ms.
        assertTrue(gate.admit(ahead.gate, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) > 0);
        env.now += 30 * MS;
        assertTrue(gate.admit(ahead.gate, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) > 0);
        // Main starts a landing (W3) that waits 80 ms before owed finishes.
        env.step = MS;
        env.pacer = () -> {
            gate.admit(ahead.gate, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE);
            if (env.scans == 80) {
                owed.running = false;
                owed.next = boundary + TICK;
            }
        };
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        gate.fenceHeld();
        gate.afterGlobalFence();
        assertEquals(1, stat(gate, "holdW1"));
        assertEquals(1, stat(gate, "holdW3"));
        assertEquals(0, stat(gate, "holdW1Timeouts"));
        assertEquals(0, stat(gate, "holdW3Timeouts"));
        assertEquals(1, stat(gate, "landExact"));
        // Remaining W1 budget still reflects the 30 ms W1 hold plus 8 ms refilled during W3 (>= 75 ms).
        long start = env.now;
        holdUntilStart(ahead.gate, boundary, Long.MAX_VALUE);
        assertTrue(env.now - start >= 75 * MS, "W3 did not consume the W1 budget");
    }

    @Test
    void keepPhaseNeverSkipsPastAnActiveCeilingBoundary() {
        LandingGate.install(gate);
        long boundary = armHead();
        long end = boundary + 3 * TICK;
        var held = new LandingGate.Island();
        held.heldDeadline = boundary - TICK;
        assertEquals(boundary, LandingGate.keepPhase(held, boundary - TICK, end, end, TICK, false));
        // Even an unheld unit completing during catch-up must not jump past the armed ceiling slot.
        var plain = new LandingGate.Island();
        assertEquals(boundary, LandingGate.keepPhase(plain, boundary - TICK, end, end, TICK, false));
    }

    @Test
    void levelQuiesceExcludesFenceTimeAndNestsWithGlobalFence() {
        long boundary = armHead();
        var island = new LandingGate.Island();
        env.now = boundary;
        assertTrue(gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) > 0);
        env.now += 10 * MS;
        gate.beginLevelQuiesce();
        env.now += 100 * MS;
        // Nested global fence inside a level quiesce must not close the fence clock early.
        gate.beforeGlobalFence();
        env.now += 50 * MS;
        gate.afterGlobalFence();
        env.now += 100 * MS;
        gate.endLevelQuiesce();
        long start = env.now;
        holdUntilStart(island, boundary, Long.MAX_VALUE);
        assertEquals(CAP - 10 * MS, env.now - start);
        assertEquals(250_000, stat(gate, "holdW1FencedMicros"));
    }

    @Test
    void w1CatchUpCadenceFloorPreventsBudgetExhaustionWhenMainTicksUnderOneTick() {
        long boundary = armHead();
        var fast = new LandingGate.Island();
        // Catch-up: wall time is already 5 ticks ahead of the ceiling.
        env.now = boundary + 5 * TICK;
        long b = boundary;
        for (int i = 0; i < 8; i++) {
            // Island starts unit b - TICK and finishes in 1 ms, then hits W1 on b for 30 ms.
            assertEquals(0, gate.admit(fast, LandingGate.OWN_PACE, b - TICK, env.now, Long.MAX_VALUE));
            env.now += MS;
            for (int ms = 0; ms < 30; ms++) {
                assertTrue(gate.admit(fast, LandingGate.OWN_PACE, b, env.now, Long.MAX_VALUE) > 0);
                env.now += MS;
            }
            // Main advances tick 101 + i -> chained ceiling b + TICK.
            frame(101 + i);
            gate.beginTimerTick();
            env.nextTrigger = 102 + i;
            gate.endTimerTick(101 + i);
            gate.afterWorldClock();
            b += TICK;
        }
        assertEquals(0, stat(gate, "holdW1Timeouts"), "fast island stays paced at >20 TPS with 0 W1 timeouts");
        assertEquals(0, stat(gate, "holdW1ChargedMicros"), "sub-tick catch-up waits do not drain W1 budget");
        // A genuine Main stall still times out once 1 tick of cadence + HOLD_CAP_NANOS elapse.
        assertEquals(0, gate.admit(fast, LandingGate.OWN_PACE, b - TICK, env.now, Long.MAX_VALUE));
        long stallStart = env.now;
        env.now += MS;
        holdUntilStart(fast, b, Long.MAX_VALUE);
        assertEquals(TICK + CAP, env.now - stallStart, "cadence floor plus hold cap bounds a true stall");
        assertEquals(1, stat(gate, "holdW1Timeouts"));
    }
}
