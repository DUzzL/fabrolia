package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RideConnectionWindowTest {
    @Test
    void pairedListenersDoNotMakeAnIdleIslandLookClaimed() {
        var island = new IslandRegistry.PIsland(1, 0);
        var foreign = new IslandRegistry.PIsland(2, 0);
        RideConnectionWindow.note(island, 500L);
        assertFalse(island.mainInterest());
        assertFalse(island.unitClaim.get());
        assertEquals(0, RideConnectionWindow.remaining(foreign, 501L));
        assertTrue(RideConnectionWindow.remaining(island, 501L) > 0);
        RideConnectionWindow.note(island, 502L);
        assertEquals(0, RideConnectionWindow.remaining(island, 502L + TemporalControl.Pacer.CLAIM_RETRY_NANOS));
    }

    @Test
    void missingSecondListenerCannotStrandAnIslandAcrossFramesOrNanoTimeWrap() {
        var island = new IslandRegistry.PIsland(3, 0);
        long start = Long.MAX_VALUE - 1;
        RideConnectionWindow.note(island, start);
        assertEquals(1, RideConnectionWindow.remaining(island,
                start + TemporalControl.Pacer.CLAIM_RETRY_NANOS - 1));
        assertEquals(0, RideConnectionWindow.remaining(island, start + 50_000_000));
        RideConnectionWindow.note(island, start + 50_000_000);
        assertTrue(RideConnectionWindow.remaining(island, start + 50_000_001) > 0);
    }
}
