package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The five probes of review 6 (reviewer A). Three keep the reviewer's assertions: one passes since FIX7,
 * two since FIX8. Two pin accepted limits instead: the deadline straddle (limit 2) with
 * inverted assertions, and the chosen detector placement (limit 7).
 */
class OrderIdReview6ProbeTest {
    private final OrderIdResolver resolver = new OrderIdResolver(2);
    private final OrderIdResolver.LevelToken level = resolver.levelToken();
    private final OrderIdResolver.Lane lane = resolver.register(Thread.currentThread());

    private OrderIdResolver.Unit admit(long slot, long island, long sequence) {
        var unit = new OrderIdResolver.Unit(slot, 0, island, sequence, level);
        resolver.admit(lane, unit);
        return unit;
    }

    private OrderIdResolver.Record record(OrderIdResolver.Unit unit, int id, long order) {
        var record = new OrderIdResolver.Record(unit, new ItemOrderPhase(unit), id,
                new OrderIdResolver.Key(1, 0, false, order), null);
        lane.append(record);
        return record;
    }

    private static int operand(OrderIdResolver.Record record) {
        return (int) record.item.read(record.realId, 10);
    }

    @Test
    void detectorUsesSameInputForTwoAdmittedUnitsInOneEpoch() {
        var slotClock = new OrderSlotClock();
        long period = OrderSlotClock.SLOT_NANOS;
        slotClock.publish(0, false, 0);
        var detector = new DetectorOrderClock();
        var night = new DetectorOrderClock.Sample(18_000, 180f, 11);
        var noon = new DetectorOrderClock.Sample(6_000, 0f, 0);
        detector.publishMainFrame(0, 0, 1, night);
        detector.publishMainFrame(18, 18, 19, night);
        long earlySlot = slotClock.frame().islandSlot(19, 20 * period, 20 * period - 1);
        long earlyEpoch = detector.epochAt(earlySlot);
        var early = detector.sample(earlyEpoch);
        detector.publishMainFrame(19, 19, 20, noon);
        detector.publishMainFrame(20, 20, 21, noon);
        long lateSlot = slotClock.frame().islandSlot(19, 20 * period, 20 * period + 1);
        long lateEpoch = detector.epochAt(lateSlot);
        var late = detector.sample(lateEpoch);
        assertEquals(20, earlySlot);
        assertEquals(earlySlot, lateSlot);
        assertEquals(earlyEpoch, lateEpoch);
        System.out.printf("slot=%d epoch=%d earlyDarken=%d lateDarken=%d%n",
                earlySlot, earlyEpoch, early.skyDarken(), late.skyDarken());
        assertSame(early, late, "the same detector epoch needs one sky sample");
    }

    /**
     * The reviewer asked for the boundary in Main's frame with world time 20 (vanilla's
     * wall-epoch gate). FIX8 placed it in the slot after that frame (limit 7). With the write
     * landing's detector hold (FIX10, on by default) the boundary is the reviewer's: islands wait
     * at the landing ceiling for that frame's sample. Without it the FIX8 placement remains.
     */
    @Test
    void steadyPublishedFramesRefreshInMainsFrameWithWorldTimeDivisibleByTwenty() {
        var clock = new DetectorOrderClock();
        var sample = new DetectorOrderClock.Sample(0, 0f, 0);
        for (long slot = 0; slot <= 19; slot++) {
            clock.publishMainFrame(slot, slot, slot + 1, sample);
        }
        // Main's frame in slot 19 has world time 20.
        if (LandingGate.DETECTORS) {
            assertEquals(clock.epochAt(18) + 1, clock.epochAt(19), "the refresh is in the frame with world time 20");
            assertEquals(clock.epochAt(19), clock.epochAt(20));
        } else {
            assertEquals(clock.epochAt(18), clock.epochAt(19), "no refresh in the frame with world time 20");
            assertEquals(clock.epochAt(19) + 1, clock.epochAt(20), "the refresh is in the slot after it");
        }
    }

    @Test
    void correctedTailDoesNotCollideWithFollowingSlotOnSameIsland() {
        var receiver = admit(10, 1, 1);
        var transmitter = admit(10, 2, 1);
        var next = admit(11, 1, 2);
        var head = record(receiver, 100, 1);
        var tail = record(receiver, 101, 3);
        var following = record(next, 102, 1);
        record(transmitter, 103, 2);
        resolver.seal(receiver);
        resolver.seal(transmitter);
        resolver.seal(next);
        resolver.advance(13);
        resolver.advance(14);
        assertEquals(2, operand(tail) - operand(head));
        assertEquals(0, resolver.stats().phaseConflicts());
        assertEquals(0, resolver.stats().dropped());
        System.out.printf("native=%d,%d,%d effective=%d,%d,%d%n", head.realId, tail.realId,
                following.realId, operand(head), operand(tail), operand(following));
        assertEquals(1, operand(following) - operand(tail), "retain the next-unit native spacing");
    }

    /**
     * Limit 2 (slot membership). Two deadlines one nanosecond apart, read at the same wall time,
     * take slots 9 and 10: every record ranks and none drops, but no rank can put the
     * transmitter between the receiver pair, and the receiver reads the transmitter-off gap.
     */
    @Test
    void nearSimultaneousAllocationsSplitByReanchoredDeadlinesDecodeTheTransmitterOffGap() {
        var clock = new OrderSlotClock();
        long period = OrderSlotClock.SLOT_NANOS;
        clock.publish(0, false, 0);
        long boundary = 10 * period;
        long rxSlot = clock.frame().islandSlot(8, boundary - 1, boundary + 1);
        long txSlot = clock.frame().islandSlot(8, boundary, boundary + 1);
        var receiver = admit(rxSlot, 1, 1);
        var transmitter = admit(txSlot, 2, 1);
        var head = record(receiver, 100, 1);
        var tail = record(receiver, 101, 3);
        record(transmitter, 102, 2);
        resolver.seal(receiver);
        resolver.seal(transmitter);
        resolver.advance(14);
        assertEquals(0, resolver.stats().dropped());
        assertEquals(3, resolver.rankedLastAdvance());
        assertEquals(9, rxSlot);
        assertEquals(10, txSlot);
        assertEquals(1, operand(tail) - operand(head), "the split trio decodes the transmitter-off gap");
    }

    @Test
    void firstSprintFrameSharesOneSlotWithAnIslandThatWasOneSlotAhead() {
        var clock = new OrderSlotClock();
        long period = OrderSlotClock.SLOT_NANOS;
        clock.publish(0, false, 0);
        long wall = 10 * period;
        long ahead = clock.frame().islandSlot(9, wall + period, wall);
        clock.publish(wall, true, 1, period, wall);
        long first = clock.frame().islandSlot(ahead, wall, wall);
        long second = clock.frame().islandSlot(9, wall, wall);
        System.out.printf("first sprint Main=%d islandA=%d islandB=%d%n", clock.frame().slot(), first, second);
        assertEquals(first, second, "first lockstep sprint frame needs one shared slot");
    }
}
