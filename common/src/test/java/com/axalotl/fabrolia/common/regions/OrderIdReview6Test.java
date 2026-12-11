package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for review 6. L1 and L3 assert the fixed behaviour (the review asserted the
 * defect); L2 pins an accepted limit. The file compiles against the FIX6 and the FIX7 sources.
 */
class OrderIdReview6Test {
    private final OrderIdResolver resolver = new OrderIdResolver(2);
    private final OrderIdResolver.LevelToken level = resolver.levelToken();
    private final OrderIdResolver.Lane lane = resolver.register(Thread.currentThread());

    private OrderIdResolver.Unit admit(long slot, long island, long sequence) {
        var unit = new OrderIdResolver.Unit(slot, 0, island, sequence, level);
        resolver.admit(lane, unit);
        return unit;
    }

    private OrderIdResolver.Unit admit(long slot, long island, long sequence, long round) {
        var unit = new OrderIdResolver.Unit(slot, 0, island, sequence, level);
        unit.repeat = round;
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

    /**
     * FIX6 stamped a unit admitted in its topology cut slot with a topology generation that
     * outranked every round; FIX7 has no such key. Setting it here reproduces the FIX6 stamp
     * on the FIX6 sources and does nothing on builds without the field.
     */
    private static void stampTopologyGeneration(OrderIdResolver.Unit unit, long generation) throws Exception {
        try {
            var field = OrderIdResolver.Unit.class.getDeclaredField("topology");
            field.setAccessible(true);
            field.setLong(unit, generation);
        } catch (NoSuchFieldException absent) {
            // The unit's round alone places it.
        }
    }

    /**
     * L1, split fragment. A fragment's first unit after the cut slot (a new identity, sequence 0,
     * round 0) is an ordinary tick of an area that already ran: it interleaves with the
     * established island of its slot by phase key. Native order and keys both put T between
     * R1 and R2, so the receiver gap stays 2.
     */
    @Test
    void aSplitFragmentsFirstUnitInterleavesWithEstablishedIslandsByKey() {
        var receiver = admit(10, 1, 5);
        var fragment = admit(10, 2, 0);
        var r1 = record(receiver, 100, 1);
        var t = record(fragment, 101, 2);
        var r2 = record(receiver, 102, 3);
        resolver.seal(receiver);
        resolver.seal(fragment);
        resolver.advance(13);
        assertTrue(r1.rank < t.rank && t.rank < r2.rank, "T is ranked between R1 and R2");
        assertEquals(2, operand(r2) - operand(r1), "native gap 2 stays 2");
    }

    /** L1, the review's topology case: a stamp alone does not move a unit past an island of its round. */
    @Test
    void aTopologyStampDoesNotOutrankAnIslandOfTheSameRound() throws Exception {
        var receiver = admit(10, 1, 5);
        var survivor = new OrderIdResolver.Unit(10, 0, 3, 7, level);
        stampTopologyGeneration(survivor, 4);
        resolver.admit(lane, survivor);
        var r1 = record(receiver, 100, 1);
        var t = record(survivor, 101, 2);
        var r2 = record(receiver, 102, 3);
        resolver.seal(receiver);
        resolver.seal(survivor);
        resolver.advance(13);
        assertTrue(r1.rank < t.rank && t.rank < r2.rank);
        assertEquals(2, operand(r2) - operand(r1));
    }

    /**
     * L1, the production shape. A successor admitted in its cut slot shares that slot with its
     * predecessor's unit (round 0), so it is that area's second tick there: round 1, ranked
     * after round 0 of every island (as any second unit in a slot) and interleaved by key with
     * the units of round 1. FIX6 ranked it after round 1 as well.
     */
    @Test
    void aCutSuccessorInterleavesWithOtherIslandsOfItsRound() throws Exception {
        var predecessor = admit(10, 3, 6, 0);
        var unrelated = admit(10, 1, 4, 0);
        var unrelatedNext = admit(10, 1, 5, 1);
        var successor = new OrderIdResolver.Unit(10, 0, 3, 7, level);
        successor.repeat = 1;
        stampTopologyGeneration(successor, 1);
        resolver.admit(lane, successor);
        var before = record(predecessor, 96, 5);
        var unrelatedFirst = record(unrelated, 97, 4);
        var r1 = record(unrelatedNext, 100, 1);
        var t = record(successor, 101, 2);
        var r2 = record(unrelatedNext, 102, 3);
        for (var unit : new OrderIdResolver.Unit[] {predecessor, unrelated, unrelatedNext, successor}) {
            resolver.seal(unit);
        }
        resolver.advance(13);
        assertTrue(before.rank < t.rank && unrelatedFirst.rank < t.rank, "round 0 precedes the successor");
        assertTrue(r1.rank < t.rank && t.rank < r2.rank, "round 1 interleaves by key");
        assertEquals(2, operand(r2) - operand(r1));
    }

    /**
     * L2, accepted limit. R2 read its gate while pending at tick 3 with its native ID and moved,
     * which fixes its operand to 1 mod 4. The slot order R1, F, R2 needs R2 - R1 = 2, so R1 must
     * be 3 mod 4, away from its native phase 0. Keeping R1 native would need R2 = 2 mod 4 (a
     * phase flip) or a native R2 (the receiver decodes gap 1). The group rotation keeps the
     * in-slot gap and moves the unobserved anchor. FIX10: the next slot carries the rotation, so
     * the step from R1 to the next slot's item keeps vanilla's 3 (order R1, F, R2, after).
     */
    @Test
    void aRotatedGroupKeepsTheInSlotGapAndMovesItsUnobservedAnchor() {
        var receiver = admit(10, 1, 5);
        var foreign = admit(10, 2, 5);
        var r1 = record(receiver, 100, 1);
        var r2 = record(receiver, 101, 3);
        record(foreign, 102, 2);
        long pending = r2.item.read(101, 3);
        assertNotEquals(0, pending & ItemOrderPhase.PENDING);
        resolver.seal(receiver);
        resolver.seal(foreign);
        resolver.advance(13);
        var next = admit(11, 1, 6);
        var after = record(next, 103, 1);
        resolver.seal(next);
        resolver.advance(14);
        assertEquals(1, resolver.stats().phaseAlignedUnits());
        assertEquals(0, resolver.stats().phaseConflicts());
        assertEquals(2, operand(r2) - operand(r1), "the in-slot gap is kept");
        assertEquals(101 & 3, operand(r2) & 3, "the observed item keeps its phase");
        assertEquals(3, operand(r1) & 3, "the unobserved anchor moves from phase 0 to 3");
        assertEquals(106, operand(after));
        assertEquals(3, operand(after) - operand(r1), "vanilla step 3 from R1");
    }

    /**
     * L3. An island one slot ahead reads epoch 1 before Main published its last frame of epoch 0.
     * It must see the same input as every peer that refreshes in epoch 1 later.
     */
    @Test
    void anEarlyIslandAndItsPeersReadTheSameSampleForOneEpoch() {
        var clock = new DetectorOrderClock();
        var s18 = new DetectorOrderClock.Sample(18, 0.18f, 0);
        var s19 = new DetectorOrderClock.Sample(19, 0.19f, 0);
        var s20 = new DetectorOrderClock.Sample(20, 0.20f, 0);
        clock.publishMainFrame(18, 18, 19, s18);
        long epoch = clock.epochAt(20);
        assertEquals(1, epoch);
        var early = clock.sample(epoch);
        clock.publishMainFrame(19, 19, 20, s19);
        clock.publishMainFrame(20, 20, 21, s20);
        var late = clock.sample(epoch);
        assertSame(early, late);
        assertSame(s18, late);
        assertSame(s20, clock.sample(2), "the next epoch is unaffected");
    }

    /**
     * L3, the bound of the seal. An early read fixes its epoch to the live input at that read, so
     * a change Main publishes after it, still before the boundary, reaches the next boundary.
     * Without an early read the same change reaches this boundary.
     */
    @Test
    void aChangeAfterAnEarlyReadReachesTheFollowingBoundary() {
        var night = new DetectorOrderClock.Sample(18_000, 180f, 11);
        var noon = new DetectorOrderClock.Sample(6_000, 0f, 0);
        var sealed = new DetectorOrderClock();
        var open = new DetectorOrderClock();
        for (var clock : new DetectorOrderClock[] {sealed, open}) clock.publish(10, 10, 10, night);
        assertSame(night, sealed.sample(1)); // An island ahead of Main reads epoch 1.
        for (var clock : new DetectorOrderClock[] {sealed, open}) {
            clock.publish(19, 19, 19, noon); // Time set in the last frame of epoch 0.
            clock.publish(20, 20, 20, noon);
        }
        assertSame(night, sealed.sample(1));
        assertSame(noon, open.sample(1));
        assertSame(noon, sealed.sample(2));
    }

    /** L3. An early read after Main's last frame of the old epoch seals what Main stores anyway. */
    @Test
    void anEarlyReadAfterTheLastFrameOfTheOldEpochMatchesMainsStore() {
        var clock = new DetectorOrderClock();
        var s18 = new DetectorOrderClock.Sample(18, 0.18f, 0);
        var s19 = new DetectorOrderClock.Sample(19, 0.19f, 0);
        var s20 = new DetectorOrderClock.Sample(20, 0.20f, 0);
        clock.publish(18, 18, 18, s18);
        clock.publish(19, 19, 19, s19);
        assertSame(s19, clock.sample(1));
        clock.publish(20, 20, 20, s20);
        assertSame(s19, clock.sample(1));
        assertSame(s18, clock.sample(0));
    }
}
