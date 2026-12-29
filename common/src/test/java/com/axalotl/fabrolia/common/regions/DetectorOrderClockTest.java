package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DetectorOrderClockTest {
    @Test
    void steadyFramesUseVanillaGameTimeModuloTwenty() {
        var clock = new DetectorOrderClock();
        var sample = new DetectorOrderClock.Sample(0, 0f, 0);
        clock.publish(7, 7, 211, sample);
        for (long slot = 8; slot <= 50; slot++) {
            boolean vanillaRefresh = (slot + 204) % 20 == 0;
            assertEquals(vanillaRefresh, clock.epochAt(slot) != clock.epochAt(slot - 1));
        }
    }

    /**
     * W2 odd fixture on FIX6: a Main function started a load clock at odd world time W in
     * Main's frame, and its island work runs from the next slot on. FIX6 r2 put the detector
     * boundary in Main's frame slot with W divisible by 20 (the wall-epoch daylight gate), so
     * the circuit shared the load's slots. FIX8 put the boundary in the slot after that frame.
     * FIX10 (write landing with the detector hold, on by default): a Main function's write lands
     * before the island units of its tick, so the boundary returns to Main's frame with W
     * divisible by 20, and detector islands wait for that frame's sample (W4).
     */
    @Test
    void mainFrameBoundaryFollowsTheWriteLanding() {
        var sample = new DetectorOrderClock.Sample(0, 0f, 0);
        for (long loadedAt : new long[] {0, 90_590, 211}) {
            var clock = new DetectorOrderClock();
            clock.publishMainFrame(0, 0, loadedAt + 1, sample);
            for (long slot = 1; slot <= 60; slot++) {
                long mainWorldTime = loadedAt + slot + 1;
                clock.publishMainFrame(slot, slot, mainWorldTime, sample);
                long frameWorldTime = LandingGate.DETECTORS ? mainWorldTime : mainWorldTime - 1;
                boolean boundary = frameWorldTime % 20 == 0;
                assertEquals(boundary, clock.epochAt(slot) != clock.epochAt(slot - 1),
                        "world loaded at " + loadedAt + ", slot " + slot);
            }
        }
        // Fresh world (slot s runs Main's frame with world time s + 1). FIX8: the circuit's
        // refresh slot is even, and the load a Main function started at odd world time W lands in
        // slot W (odd). FIX10: the refresh is in the frame with W divisible by 20 (slot W - 1),
        // and the load lands at that frame's boundary as well, as in one global tick loop.
        var fresh = new DetectorOrderClock();
        fresh.publishMainFrame(0, 0, 1, sample);
        for (long slot = 1; slot <= 40; slot++) {
            fresh.publishMainFrame(slot, slot, slot + 1, sample);
            if (fresh.epochAt(slot) != fresh.epochAt(slot - 1)) {
                assertEquals(LandingGate.DETECTORS ? 19 : 0, slot % (LandingGate.DETECTORS ? 20 : 2), "slot " + slot);
            }
        }
    }

    /**
     * W4 fallback: a detector island that read the boundary epoch before Main's frame with world
     * time divisible by 20 published (its wait timed out, or it held no detector when the landing
     * began) seals the epoch with the live input, i.e. the previous frame's. Main keeps that seal,
     * so a held peer that reads after Main's frame sees the same sample. Without an early reader
     * the epoch takes the boundary frame's own input.
     */
    @Test
    void anEarlyDetectorReaderSealsTheBoundaryWithThePreviousFrameAndMainKeepsIt() {
        org.junit.jupiter.api.Assumptions.assumeTrue(LandingGate.DETECTORS);
        var before = new DetectorOrderClock.Sample(1_000, 10f, 0);
        var own = new DetectorOrderClock.Sample(1_020, 11f, 1);
        for (boolean earlyReader : new boolean[] {false, true}) {
            var clock = new DetectorOrderClock();
            // Fresh world: slot s runs Main's frame with world time s + 1; slot 19 is the boundary.
            for (long slot = 0; slot <= 18; slot++) clock.publishMainFrame(slot, slot, slot + 1, before);
            long boundary = clock.epochAt(19);
            assertEquals(clock.epochAt(18) + 1, boundary);
            if (earlyReader) assertSame(before, clock.sample(boundary), "the early reader seals with the live input");
            clock.publishMainFrame(19, 19, 20, own);
            assertSame(earlyReader ? before : own, clock.sample(boundary), "early reader " + earlyReader);
            clock.publishMainFrame(20, 20, 21, own);
            assertSame(earlyReader ? before : own, clock.sample(boundary), "a later peer, early reader " + earlyReader);
        }
    }

    @Test
    void timeSetTimeAddSleepAndGameruleChangesReachTheFirstAvailableBoundary() {
        var clock = new DetectorOrderClock();
        var midnight = new DetectorOrderClock.Sample(18_000, 180f, 11);
        var noon = new DetectorOrderClock.Sample(6_000, 0f, 0);
        var afternoon = new DetectorOrderClock.Sample(9_000, 45f, 0);
        var morning = new DetectorOrderClock.Sample(24_000, 90f, 2);
        var weather = new DetectorOrderClock.Sample(24_000, 90f, 7);
        clock.publish(10, 10, 10, midnight);
        clock.publish(19, 19, 19, noon); // Time set.
        assertSame(noon, clock.sample(1));
        clock.publish(20, 20, 20, afternoon); // A change after epoch 1 starts cannot undo an update.
        assertSame(noon, clock.sample(1));
        assertSame(afternoon, clock.sample(2));
        clock.publish(40, 40, 40, morning); // Sleep moves the clock.
        clock.publish(59, 59, 59, weather); // Time stays put and the sampled light changes.
        assertSame(afternoon, clock.sample(2));
        assertSame(weather, clock.sample(3));
        assertNotEquals(DetectorOrderClock.memo(3), 3);
        assertNotEquals(DetectorOrderClock.memo(3), Long.MIN_VALUE);
    }

    @Test
    void aStallDoesNotLeaveHolesWithinTheRetainedHistory() {
        var clock = new DetectorOrderClock();
        var before = new DetectorOrderClock.Sample(0, 0f, 0);
        var after = new DetectorOrderClock.Sample(6000, 90f, 7);
        assertNull(clock.sample(0));
        clock.publish(0, 0, 0, before);
        clock.publish(201, 201, 201, after);
        assertSame(after, clock.sample(2), "beyond the history a detector reads the sky of now");
        for (int epoch = 3; epoch <= 10; epoch++) assertSame(before, clock.sample(epoch));
        assertSame(after, clock.sample(11));
    }

    /** Slowed down or overloaded, an island falls behind without end; its detectors keep vanilla's beat of 20 ticks. */
    @Test
    void aDetectorOnAnIslandFarBehindMainStillFollowsTheSky() {
        var clock = new DetectorOrderClock();
        long last = Long.MIN_VALUE;
        for (long tick = 0, main = 0; tick < 2_000; tick++) {
            DetectorOrderClock.Sample sky = null;
            for (int i = 0; i < 2; i++) {
                sky = new DetectorOrderClock.Sample(main, 0f, 0);
                clock.publishGameTick(main++, sky);
            }
            long epoch = clock.epochAt(tick);
            long memo = DetectorOrderClock.memo(epoch);
            assertEquals(tick % 20 == 0, DetectorOrderClock.due(last, memo, clock.opensEpoch(tick)), "tick " + tick);
            last = memo;
            if (tick % 20 == 0 && main - tick > 200) assertSame(sky, clock.sample(epoch), "tick " + tick);
        }
    }

    /** Placed or loaded in every phase of the 20 ticks, a detector updates in vanilla's ticks and in no other. */
    @Test
    void aDetectorWaitsForVanillasTickAfterItWasPlacedOrLoaded() {
        var sample = new DetectorOrderClock.Sample(0, 0f, 0);
        for (long placed = 4_000; placed < 4_020; placed++) {
            var clock = new DetectorOrderClock();
            for (long tick = 3_990; tick < placed; tick++) clock.publishGameTick(tick, sample);
            long order = Long.MIN_VALUE;
            long wall = Long.MIN_VALUE;
            for (long tick = placed; tick < placed + 60; tick++) {
                clock.publishGameTick(tick, sample);
                boolean vanilla = tick % 20 == 0;
                long memo = DetectorOrderClock.memo(clock.epochAt(tick));
                assertEquals(vanilla, DetectorOrderClock.due(order, memo, clock.opensEpoch(tick)), "order gate, tick " + tick);
                order = memo;
                assertEquals(vanilla, DetectorOrderClock.due(wall, tick / 20, vanilla), "wall gate, tick " + tick);
                wall = tick / 20;
            }
        }
    }

    @Test
    void aDetectorThatMissedATickOrChangedItsGateKeepsTheBeat() {
        // Its island did not run the tick that opened the epoch: it updates in the next one that runs.
        assertTrue(DetectorOrderClock.due(DetectorOrderClock.memo(7), DetectorOrderClock.memo(8), false));
        assertTrue(DetectorOrderClock.due(7, 8, false));
        // Main's gate served it before the island's, and the other way round.
        assertFalse(DetectorOrderClock.due(7, DetectorOrderClock.memo(7), false));
        assertFalse(DetectorOrderClock.due(DetectorOrderClock.memo(0), 0, false));
        assertTrue(DetectorOrderClock.due(7, DetectorOrderClock.memo(8), true));
        assertTrue(DetectorOrderClock.due(DetectorOrderClock.memo(7), 8, true));
        // The tick that opens an epoch runs once per detector, also when units share it.
        assertFalse(DetectorOrderClock.due(DetectorOrderClock.memo(8), DetectorOrderClock.memo(8), true));
    }

    @Test
    void residentDetectorWaitsForANewBoundaryAfterItsChunkResumes() {
        var clock = new DetectorOrderClock();
        clock.publishGameTick(1000, new DetectorOrderClock.Sample(6000, 0f, 0));
        long prior = DetectorOrderClock.memo(clock.epochAt(1034));
        // The island served tick 1080 while this detector's chunk was suspended.
        assertFalse(clock.dueInUnit(prior, clock.epochAt(1081), 1081, 1080));
        assertTrue(clock.dueInUnit(prior, clock.epochAt(1100), 1100, 1099));
        assertFalse(clock.dueInUnit(DetectorOrderClock.memo(55), 55, 1100, 1100));
    }

    @Test
    void islandSkippingABoundaryStillGetsItsFirstSample() {
        var clock = new DetectorOrderClock();
        clock.publishGameTick(1000, new DetectorOrderClock.Sample(6000, 0f, 0));
        long prior = DetectorOrderClock.memo(clock.epochAt(1079));
        assertTrue(clock.dueInUnit(prior, clock.epochAt(1081), 1081, 1079));
        assertTrue(clock.dueInUnit(prior, clock.epochAt(1081), 1081, Long.MIN_VALUE));
        assertFalse(clock.dueInUnit(Long.MIN_VALUE, clock.epochAt(1081), 1081, 1079));
    }

    @Test
    void chunkOnlySuspensionsKeepVanillaPhaseEvenWithAnOffsetClock() {
        for (long shift = 0; shift < 20; shift++) {
            var clock = new DetectorOrderClock();
            clock.publish(1000, 1000, 1000 + shift, new DetectorOrderClock.Sample(6000, 0f, 0));
            for (long from = 1000; from < 1020; from++) {
                long prior = DetectorOrderClock.memo(clock.epochAt(from));
                for (long now = from + 1; now <= from + 160; now++) {
                    assertEquals((now + shift) % 20 == 0, clock.dueInUnit(prior, clock.epochAt(now), now, now - 1));
                }
            }
        }
    }
}
