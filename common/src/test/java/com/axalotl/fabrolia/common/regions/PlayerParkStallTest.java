package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 26.4 (item 2): the stall rule of the player park ({@link IslandCommands.ParkStalls}), executed
 * with synthetic clock reads: owner question 9's rule for the order token, applied to the park. A gap
 * between two reads beyond the threshold moves the deadline by the gap less one park; ordinary reads do
 * not; a frame moves the cap and is no stall; the hard cap ends the park with stalls included.
 */
class PlayerParkStallTest {
    private static final long MS = 1_000_000L;
    private static final long US = 1_000L;

    /** Clock reads every 50 us (the park's cadence plus the loop) from {@code t[0]} to {@code until}. */
    private static long readUntil(IslandCommands.ParkStalls s, long[] t, long until, long due) {
        while (t[0] + 50 * US <= until) {
            t[0] += 50 * US;
            due = s.read(t[0], due);
        }
        return due;
    }

    @Test
    void readsAtTheParkCadenceDoNotMoveTheDeadline() {
        long t = 1_000 * MS;
        IslandCommands.ParkStalls s = new IslandCommands.ParkStalls(t, 140 * MS, 1 * MS);
        long due = t + 50 * MS;
        for (int i = 0; i < 1000; i++) {
            t += 50 * US;
            due = s.read(t, due);
        }
        assertEquals(1_000 * MS + 50 * MS, due);
        assertEquals(0, s.stalls);
        assertEquals(0, s.excludedNanos);
    }

    @Test
    void aGcPauseInsideTheParkMovesTheDeadlineByThePause() {
        // f264-d2t-f11_player-r2, L=122: a 44.6 ms G1 pause 5.8 ms into the park.
        long start = 1_000 * MS;
        IslandCommands.ParkStalls s = new IslandCommands.ParkStalls(start, 140 * MS, 1 * MS);
        long[] clock = {start};
        long due = readUntil(s, clock, start + 5_800 * US, start + 50 * MS);
        assertEquals(start + 50 * MS, due, "reads at the park's cadence are waiting");
        long t = clock[0] + 44_600 * US;
        due = s.read(t, due);
        assertEquals(1, s.stalls);
        assertEquals(44_600 * US - IslandCommands.ParkStalls.PARK_NANOS, s.excludedNanos);
        assertEquals(start + 50 * MS + s.excludedNanos, due);
        assertTrue(t - due < 0, "the park goes on after the pause");
        assertFalse(s.capPassed(t));
        assertEquals(s.excludedNanos, s.maxNanos);
    }

    @Test
    void aFrameMovesTheCapAndIsNoStall() {
        long start = 1_000 * MS;
        IslandCommands.ParkStalls s = new IslandCommands.ParkStalls(start, 140 * MS, 1 * MS);
        long[] clock = {start};
        long due = readUntil(s, clock, start + 1 * MS, start + 50 * MS);
        long t = clock[0];
        // A 30 ms global-fence frame: the park loop moves due itself and tells the stall rule.
        t += 30 * MS;
        due += 30 * MS;
        s.frame(30 * MS, t);
        due = s.read(t + 20 * US, due);
        assertEquals(0, s.stalls, "the frame's time is accounted by the frame, not as a stall");
        assertEquals(start + 80 * MS, due);
        assertFalse(s.capPassed(start + 160 * MS), "the cap moved by the frame");
        assertTrue(s.capPassed(start + 171 * MS));
        assertTrue(s.capped);
    }

    @Test
    void theHardCapEndsAParkThatStallsTooLong() {
        long start = 1_000 * MS;
        IslandCommands.ParkStalls s = new IslandCommands.ParkStalls(start, 140 * MS, 1 * MS);
        long[] clock = {start};
        long due = readUntil(s, clock, start + 10 * MS, start + 50 * MS);
        long t = clock[0] + 135 * MS;
        due = s.read(t, due);
        assertEquals(1, s.stalls);
        assertTrue(t - due < 0, "the budget alone would wait on");
        assertTrue(s.capPassed(t), "the cap counts the stall");
        assertTrue(s.capped);
    }
}
