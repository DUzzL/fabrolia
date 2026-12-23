package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 c2 (B): vanilla runs {@code ServerFunctionManager.tick} before any level ticks, so a
 * Main-resident {@code #tick} root writes before every block tick of its tick. Before c2 these
 * roots were not landed: a command island whose unit of tick T started before Main's function
 * tick of T ran its chain first (f11_fn_cb: about half of the ticks, two thirds once the island
 * ran at L = W). The gate now arms the look-ahead ceiling every tick while such roots exist, lands
 * their window or fence as a head write and moves the ceiling on right after the function tick.
 */
@org.junit.jupiter.api.parallel.ResourceLock("fabrolia.landingGate.active")
class LandingGateTickRootsTest {
    private static final long MS = 1_000_000L;
    private static final long TICK = 50 * MS;

    private static final class FakeEnv implements LandingGate.Env {
        long now = 1_000 * TICK;
        final List<LandingGate.Island> islands = new ArrayList<>();
        final List<Long> next = new ArrayList<>();
        long nextTrigger = LandingGate.NO_TICK;
        int waitSteps;

        @Override public long nanoTime() { return now; }
        @Override public long boundaryAfter(long instant) { return (Math.floorDiv(instant, TICK) + 1) * TICK; }
        @Override public long boundaryAtOrBefore(long instant) { return Math.floorDiv(instant, TICK) * TICK; }

        @Override
        public void scan(long tick, long boundary, boolean fenced, LandingGate.Scan out) {
            for (int i = 0; i < islands.size(); i++) {
                out.add(LandingGate.classify(islands.get(i), next.get(i), false, false, boundary));
            }
        }

        @Override public void waitStep(long limitNanos) { waitSteps++; now += MS; }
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

    /** One Main frame of tick {@code tick} starting at its boundary {@code frame}. */
    private static void frame(LandingGate gate, FakeEnv env, long tick, long frame, boolean roots, Runnable afterRoots) {
        env.now = frame;
        gate.beginMainFrame(true, TICK, tick - 1, frame + TICK);
        gate.beginFunctionTick(roots);
        if (roots) {
            // A single command-state root: its window is the function tick's only write.
            if (gate.windowBegins()) {
                gate.windowHeld();
                env.now += MS;
                gate.windowEnded();
            }
        }
        gate.endFunctionTick();
        afterRoots.run();
        gate.beginTimerTick();
        gate.endTimerTick(tick);
        gate.afterWorldClock();
    }

    @Test
    void theIslandsUnitOfATickWaitsForThatTicksRootsAndStartsRightAfterThem() {
        FakeEnv env = new FakeEnv();
        LandingGate gate = new LandingGate(env);
        installed = gate;
        LandingGate.Island island = new LandingGate.Island();
        env.islands.add(island);
        env.next.add(0L);
        long base = env.now;
        // Ticks 100 and 101 warm the gate up: the first landing has no ceiling to land at (it
        // takes the next boundary), the next function tick re-anchors on Main's grid.
        frame(gate, env, 100, base, true, () -> { });
        frame(gate, env, 101, base + TICK, true, () -> { });
        long exact0 = stat(gate, "landExact");
        for (int k = 0; k < 20; k++) {
            long tick = 102 + k;
            long boundary = base + (2 + k) * TICK;
            env.next.set(0, boundary);
            env.now = boundary;
            assertTrue(gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) > 0,
                    "tick " + tick + ": the unit waits for the function tick");
            long[] startedAt = {0};
            frame(gate, env, tick, boundary, true, () -> {
                // Released at the end of the function tick, before the timer queue.
                if (gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) <= 0) startedAt[0] = env.now;
            });
            assertEquals(boundary + MS, startedAt[0], "tick " + tick + ": starts right after the roots");
            env.next.set(0, boundary + TICK);
        }
        assertEquals(0, stat(gate, "holdW1Timeouts"));
        assertEquals(20, stat(gate, "landExact") - exact0, "every function tick lands exactly");
        assertEquals(0, stat(gate, "landInexact"));
        assertTrue(stat(gate, "landTickRootReleases") >= 20);
    }

    @Test
    void withoutMainResidentRootsTheUnitIsNotHeld() {
        FakeEnv env = new FakeEnv();
        LandingGate gate = new LandingGate(env);
        installed = gate;
        LandingGate.Island island = new LandingGate.Island();
        env.islands.add(island);
        env.next.add(0L);
        long base = env.now;
        frame(gate, env, 100, base, false, () -> { });
        for (int k = 0; k < 5; k++) {
            long boundary = base + (1 + k) * TICK;
            env.next.set(0, boundary);
            env.now = boundary;
            assertTrue(gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) <= 0, "no ceiling without roots");
            frame(gate, env, 101 + k, boundary, false, () -> { });
        }
        assertEquals(0, stat(gate, "holdW1"));
        assertEquals(0, stat(gate, "landTickRoots"));
    }

    /** A function-tick landing does not sync-wait (W2) for an island that lags its deadline. */
    @Test
    void aTickRootLandingDoesNotWaitForALaggingIsland() {
        FakeEnv env = new FakeEnv();
        LandingGate gate = new LandingGate(env);
        installed = gate;
        LandingGate.Island lagging = new LandingGate.Island();
        env.islands.add(lagging);
        long base = env.now;
        env.next.add(base - 5 * TICK);
        frame(gate, env, 100, base, true, () -> { });
        frame(gate, env, 101, base + TICK, true, () -> { });
        assertEquals(0, env.waitSteps, "Main did not wait");
        assertTrue(stat(gate, "landTickRootBehind") >= 2);
        assertEquals(0, stat(gate, "landSyncTimeouts"));

        // A tail write (a Main command) still waits for it, at most the sync bound (W2 as before).
        env.now = base + TICK + 30 * MS;
        gate.mark(LandingGate.Kind.TAIL);
        gate.beforeGlobalFence();
        gate.fenceHeld();
        gate.afterGlobalFence();
        assertTrue(env.waitSteps > 0, "the tail landing waited");
        assertEquals(1, stat(gate, "landSyncTimeouts"));
    }

    /** A Main-resident scheduled function due in the same tick keeps the ceiling until the timer queue. */
    @Test
    void aScheduledHeadWriteOfTheSameTickKeepsTheCeilingUntilTheTimerQueueRan() {
        FakeEnv env = new FakeEnv();
        LandingGate gate = new LandingGate(env);
        installed = gate;
        LandingGate.Island island = new LandingGate.Island();
        env.islands.add(island);
        env.next.add(0L);
        long base = env.now;
        frame(gate, env, 100, base, true, () -> { });
        frame(gate, env, 101, base + TICK, true, () -> { });
        long boundary = base + 2 * TICK;
        env.nextTrigger = 102;
        // The timer of tick 101 reported no trigger; a function scheduled for 102 arrives now.
        gate.scheduled(102);
        env.next.set(0, boundary);
        env.now = boundary;
        boolean[] atRoots = {false};
        env.now = boundary;
        assertTrue(gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) > 0, "held at the boundary");
        gate.beginMainFrame(true, TICK, 101, boundary + TICK);
        gate.beginFunctionTick(true);
        assertTrue(gate.windowBegins());
        gate.windowHeld();
        env.now += MS;
        gate.windowEnded();
        gate.endFunctionTick();
        atRoots[0] = gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) <= 0;
        assertEquals(false, atRoots[0], "held until the scheduled function of the tick ran");
        gate.beginTimerTick();
        env.nextTrigger = LandingGate.NO_TICK;
        gate.endTimerTick(102);
        gate.afterWorldClock();
        assertTrue(gate.admit(island, LandingGate.OWN_PACE, boundary, env.now, Long.MAX_VALUE) <= 0, "released after the timer queue");
    }

    @Test
    void theFunctionTickIsMarkedAroundTheTickTagWindow() throws IOException {
        String mixin = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/mixin/commands/ServerFunctionManagerMixin.java"));
        int begins = mixin.indexOf("OrderIds.functionTickBegins(");
        int window = mixin.indexOf(".AdvancementBuffer.beginTickHeadWindow(functionsQueued)");
        int original = mixin.indexOf("RegionScheduler.runSuccessBodyIfHealthy(() -> original.call());");
        int endWindow = mixin.indexOf(".AdvancementBuffer.endTickHeadWindow(failure);");
        int ends = mixin.indexOf("OrderIds.functionTickEnds();");
        assertTrue(begins > 0 && begins < window, "marked before the sticky fence can be taken");
        assertTrue(original < endWindow && endWindow < ends, "ended after the sticky fence was released");
    }
}
