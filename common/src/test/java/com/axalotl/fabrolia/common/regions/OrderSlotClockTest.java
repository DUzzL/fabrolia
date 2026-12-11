package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OrderSlotClockTest {
    private static final long GRID = OrderSlotClock.SLOT_NANOS;

    @Test
    void localSprintAndCatchUpRepeatSlotsWithoutAccumulatingLead() {
        var clock = new OrderSlotClock();
        clock.publish(0, false, 0);
        clock.publish(10 * GRID, false, 10);
        long g = 9;
        for (int unit = 0; unit < 200; unit++) {
            g = clock.frame().islandSlot(g, (10 + unit) * GRID, 10 * GRID + 1);
            assertTrue(g <= 11);
        }
        assertEquals(11, clock.frame().islandSlot(g, 9 * GRID, 10 * GRID + 1));
        clock.publish(12 * GRID, false, 11);
        assertEquals(12, clock.frame().islandSlot(g, 12 * GRID, 12 * GRID));
    }

    @Test
    void independentlyReanchoredDeadlinesCanStraddleTheSameWallBoundary() {
        var clock = new OrderSlotClock();
        clock.publish(0, false, 0);
        var frame = clock.frame();
        long boundary = 4 * GRID;
        assertEquals(3, frame.islandSlot(2, boundary - 1, boundary));
        assertEquals(4, frame.islandSlot(2, boundary + 1, boundary));
    }

    @Test
    void globalSprintUsesOneSharedSlotPerFrameThenRecoversPhysicalGrid() {
        var clock = new OrderSlotClock();
        clock.publish(0, false, 0);
        for (int i = 1; i <= 200; i++) {
            clock.publish(GRID + i, true, i);
            var sprint = clock.frame();
            // The first sprint frame follows wall slot 1, which an island may already hold.
            assertEquals(i + 1, sprint.islandSlot(i, 0, 400 * GRID));
            assertEquals(i + 1, sprint.islandSlot(i, 10 * GRID, 400 * GRID));
        }
        clock.publish(2 * GRID, false, 201);
        var restarted = clock.frame();
        assertEquals(202, restarted.slot());
        assertEquals(202, restarted.islandSlot(201, 2 * GRID + GRID / 2, 2 * GRID + GRID / 2));
        clock.publish(3 * GRID, false, 202);
        assertEquals(203, clock.frame().islandSlot(202, 3 * GRID, 3 * GRID));
        assertEquals(201, restarted.serverTick()); // The saved snapshot is coherent across publications.
    }

    @Test
    void thawClampsAnOldDeadlineAndRateChangesDoNotBankSyntheticTicks() {
        var clock = new OrderSlotClock();
        clock.publish(0, false, 0);
        long beforeFreeze = 9;
        clock.publish(120 * GRID, false, 120);
        var thaw = clock.frame();
        assertEquals(118, thaw.islandSlot(beforeFreeze, 10 * GRID, 120 * GRID));
        assertEquals(120, thaw.islandSlot(118, 120 * GRID, 120 * GRID));
        for (int i = 0; i < 100; i++) clock.publish(120 * GRID + i * (GRID / 2), false, 120 + i);
        assertEquals(169, clock.frame().slot());
        assertEquals(169, clock.frame().islandSlot(168, 169 * GRID, 169 * GRID));
        clock.publish(172 * GRID, false, 220);
        assertEquals(172, clock.frame().islandSlot(169, 172 * GRID, 172 * GRID));
    }
}
