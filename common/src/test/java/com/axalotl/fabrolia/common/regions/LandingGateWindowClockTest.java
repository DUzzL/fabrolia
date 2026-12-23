package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 c2, review finding I1: a landed command-state window holds islands at the boundary exactly
 * as a landed fence does, so its hold time must not be charged to the islands' budgets. Before the
 * fix the window charged it: a steady write per tick emptied the budget and the held unit started
 * during the write (hold timeouts, inexact landings) while the fence never timed out.
 */
@org.junit.jupiter.api.parallel.ResourceLock("fabrolia.landingGate.active")
class LandingGateWindowClockTest {
    private static final long MS = 1_000_000L;
    private static final long TICK = 50 * MS;

    /** Minimal fake server: the test thread is Main, admits are explicit. */
    private static final class FakeEnv implements LandingGate.Env {
        long now = 1_000 * TICK;
        final List<LandingGate.Island> islands = new ArrayList<>();
        final List<Long> next = new ArrayList<>();
        long nextTrigger = LandingGate.NO_TICK;

        @Override public long nanoTime() { return now; }
        @Override public long boundaryAfter(long instant) { return (Math.floorDiv(instant, TICK) + 1) * TICK; }
        @Override public long boundaryAtOrBefore(long instant) { return Math.floorDiv(instant, TICK) * TICK; }

        @Override
        public void scan(long tick, long boundary, boolean fenced, LandingGate.Scan out) {
            for (int i = 0; i < islands.size(); i++) {
                out.add(LandingGate.classify(islands.get(i), next.get(i), false, false, boundary));
            }
        }

        @Override public void waitStep(long limitNanos) { now += MS; }
        @Override public void wakePacer() { }
        @Override public boolean fenceWindowHeld() { return false; }
        @Override public boolean inScheduledFunctionCallback() { return false; }
        @Override public long nextMainResidentTrigger() { return nextTrigger; }
    }

    private LandingGate installed;

    @AfterEach
    void uninstall() {
        if (installed != null) LandingGate.uninstall(installed);
    }

    private static long stat(LandingGate gate, String name) {
        Matcher m = Pattern.compile(" " + name + "=(-?\\d+)").matcher(gate.describe());
        assertTrue(m.find(), name);
        return Long.parseLong(m.group(1));
    }

    /** TAIL write of 10 ms per tick starting 1 ms before the boundary: W3 holds. */
    @Test
    void windowW3HoldsAreNotChargedLikeTheFence() {
        assertEquals(0, w3Timeouts(false), "fence: no W3 timeout");
        assertEquals(0, w3Timeouts(true), "window: no W3 timeout (I1)");
    }

    private long w3Timeouts(boolean window) {
        FakeEnv env = new FakeEnv();
        LandingGate gate = new LandingGate(env);
        installed = gate;
        LandingGate.Island island = new LandingGate.Island();
        env.islands.add(island);
        env.next.add(0L);
        for (int k = 0; k < 60; k++) {
            long tick = 100 + k;
            gate.beginMainFrame(true, TICK, tick - 1, env.now + TICK);
            env.now += 49 * MS;
            long boundary = env.boundaryAfter(env.now);
            env.next.set(0, boundary);
            gate.mark(LandingGate.Kind.TAIL);
            if (window) {
                assertTrue(gate.windowBegins(), "the window started a landing");
                gate.windowHeld();
            } else {
                gate.beforeGlobalFence();
                gate.fenceHeld();
            }
            boolean started = false;
            for (long t = 0; t < 10 * MS; t += 250_000L) {
                env.now += 250_000L;
                if (!started && env.now >= boundary) {
                    started = gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) <= 0;
                }
            }
            if (window) gate.windowEnded(); else gate.afterGlobalFence();
            gate.beginTimerTick();
            gate.endTimerTick(tick);
            gate.afterWorldClock();
            if (!started) assertTrue(gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) <= 0);
            env.now = boundary + 1;
        }
        LandingGate.uninstall(gate);
        installed = null;
        return stat(gate, "holdW3Timeouts");
    }

    /**
     * HEAD write (scheduled function) every tick: the look-ahead ceiling holds the island from the
     * frame start (W1); the window takes 8 ms to hold the write side, then a 2 ms body.
     */
    @Test
    void headWindowLandsExactlyLikeTheFence() {
        long[] fence = head(false);
        long[] window = head(true);
        assertEquals(0, fence[0], "fence: no hold timeout");
        assertEquals(0, window[0], "window: no hold timeout (I1)");
        assertEquals(fence[1], window[1], "exact landings equal");
        assertEquals(0, window[2], "window: no inexact landing");
    }

    private long[] head(boolean window) {
        FakeEnv env = new FakeEnv();
        LandingGate gate = new LandingGate(env);
        installed = gate;
        LandingGate.Island island = new LandingGate.Island();
        env.islands.add(island);
        env.next.add(0L);
        for (int k = 0; k < 60; k++) {
            long tick = 100 + k;
            long frame = env.now;
            gate.beginMainFrame(true, TICK, tick - 1, frame + TICK);
            env.next.set(0, frame);
            boolean[] started = {false};
            pace(gate, island, env, frame, 2 * MS, started);
            gate.beginTimerTick();
            if (window) assertTrue(gate.windowBegins(), "the window started a landing");
            else gate.beforeGlobalFence();
            pace(gate, island, env, frame, 8 * MS, started);
            if (window) gate.windowHeld(); else gate.fenceHeld();
            pace(gate, island, env, frame, 2 * MS, started);
            if (window) gate.windowEnded(); else gate.afterGlobalFence();
            env.nextTrigger = tick + 1;
            gate.endTimerTick(tick);
            gate.afterWorldClock();
            if (!started[0]) {
                assertTrue(gate.admit(island, LandingGate.OWN_PACE, frame, env.now, Long.MAX_VALUE) <= 0, "released after the write");
                env.next.set(0, frame + TICK);
            }
            env.now = frame + TICK;
        }
        LandingGate.uninstall(gate);
        installed = null;
        return new long[] {stat(gate, "holdW1Timeouts") + stat(gate, "holdW3Timeouts"),
                stat(gate, "landExact"), stat(gate, "landInexact")};
    }

    /**
     * A window whose body did not run leaves its landing (and its fence clock) to the fence that
     * follows; that fence's release must close both. An entered window closes it itself.
     */
    @Test
    void windowClockIsClosedByTheWindowOrByTheFollowingFence() {
        FakeEnv env = new FakeEnv();
        LandingGate gate = new LandingGate(env);
        installed = gate;
        env.islands.add(new LandingGate.Island());
        env.next.add(0L);
        for (boolean entered : new boolean[] {true, false}) {
            gate.beginMainFrame(true, TICK, 99, env.now + TICK);
            env.now += 49 * MS;
            env.next.set(0, env.boundaryAfter(env.now));
            gate.mark(LandingGate.Kind.TAIL);
            assertTrue(gate.windowBegins());
            assertTrue(gate.fenceClockOpen(), "a landed window opens the clock");
            if (entered) {
                gate.windowHeld();
                gate.windowEnded();
            } else {
                // The window gave up (claims or write side not taken); the caller fences.
                gate.beforeGlobalFence();
                gate.fenceHeld();
                assertTrue(gate.fenceClockOpen());
                gate.afterGlobalFence();
            }
            assertEquals(false, gate.fenceClockOpen(), "closed after " + (entered ? "the window" : "the fence"));
            env.now += 60 * MS;
        }
        assertEquals(2, stat(gate, "landExact"));
    }

    private static void pace(LandingGate gate, LandingGate.Island island, FakeEnv env, long deadline, long nanos,
                             boolean[] started) {
        for (long t = 0; t < nanos; t += 250_000L) {
            if (!started[0] && env.now >= deadline && gate.admit(island, LandingGate.OWN_PACE, deadline, env.now, Long.MAX_VALUE) <= 0) {
                started[0] = true;
                env.next.set(0, deadline + TICK);
            }
            env.now += 250_000L;
        }
    }
}
