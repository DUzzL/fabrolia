package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 26.4 (item 5): Main's park between ticks ends at the earliest bound of a deferred observing
 * body, and the mark is cleared once that bound has passed.
 */
class PlayerTickOrderDeferralBoundTest {
    private static final long MS = 1_000_000L;

    @AfterEach
    void reset() {
        PlayerTickOrder.DEFER_WAKE_AT.set(Long.MAX_VALUE);
    }

    @Test
    void withoutADeferralTheParkIsUnchanged() {
        assertEquals(40 * MS, PlayerTickOrder.clampTaskWait(40 * MS));
        assertEquals(100_000L, PlayerTickOrder.clampTaskWait(100_000L));
    }

    @Test
    void theParkEndsAtTheBound() {
        PlayerTickOrder.DEFER_WAKE_AT.set(System.nanoTime() + 5 * MS);
        long park = PlayerTickOrder.clampTaskWait(40 * MS);
        assertTrue(park > 0 && park <= 5 * MS, "park " + park);
        // A shorter park than the time left stays as it is.
        assertEquals(100_000L, PlayerTickOrder.clampTaskWait(100_000L));
    }

    @Test
    void aBoundInThePastParksNotAtAll() {
        PlayerTickOrder.DEFER_WAKE_AT.set(System.nanoTime() - MS);
        assertEquals(0L, PlayerTickOrder.clampTaskWait(40 * MS));
    }

    @Test
    void thePassedBoundIsClearedAfterThePark() {
        // No deferred body is left (the nudge drained it): the wake clears the mark and queues nothing.
        PlayerTickOrder.DEFER_WAKE_AT.set(System.nanoTime() - MS);
        long wakes = PlayerTickOrder.DEFER_BOUND_WAKES.sum();
        PlayerTickOrder.afterTaskWait(null);
        assertEquals(Long.MAX_VALUE, PlayerTickOrder.DEFER_WAKE_AT.get());
        assertEquals(wakes, PlayerTickOrder.DEFER_BOUND_WAKES.sum());
        assertEquals(40 * MS, PlayerTickOrder.clampTaskWait(40 * MS));
    }

    @Test
    void aBoundStillAheadIsKeptAfterAnEarlyWake() {
        long at = System.nanoTime() + 30 * MS;
        PlayerTickOrder.DEFER_WAKE_AT.set(at);
        PlayerTickOrder.afterTaskWait(null);
        assertEquals(at, PlayerTickOrder.DEFER_WAKE_AT.get());
    }
}
