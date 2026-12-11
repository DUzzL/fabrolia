package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * FIX10: the cross-slot carry keeps vanilla's step. One global tick loop runs every record of a
 * slot before every record of the next slot, in rank order inside each slot. Each test states
 * that order and asserts the step it gives. Covers the review 8 carry findings (reviewer A: non-item
 * tail, failed unit, expiry at use; reviewer B: foreign allocation, L1) and the interleaving of two
 * slots in native time (review 6).
 */
class OrderIdFix10CarryTest {
    private final OrderIdResolver resolver = new OrderIdResolver(2);
    private final OrderIdResolver.LevelToken level = resolver.levelToken();
    private final OrderIdResolver.Lane lane = resolver.register(Thread.currentThread());

    private OrderIdResolver.Unit admit(long slot, long island, long sequence) {
        var unit = new OrderIdResolver.Unit(slot, 0, island, sequence, level);
        resolver.admit(lane, unit);
        return unit;
    }

    private OrderIdResolver.Record item(OrderIdResolver.Unit unit, int id, long order) {
        return record(unit, id, order, true);
    }

    private OrderIdResolver.Record record(OrderIdResolver.Unit unit, int id, long order, boolean item) {
        var record = new OrderIdResolver.Record(unit, item ? new ItemOrderPhase(unit) : null, id,
                new OrderIdResolver.Key(1, 0, false, order), null);
        lane.append(record);
        return record;
    }

    private static int operand(OrderIdResolver.Record record) {
        assertEquals(OrderIdResolver.State.RANKED, record.unit.state());
        return (int) record.item.read(record.realId, 10);
    }

    private static int published(OrderIdResolver.Record record) {
        return record.orderId + record.phaseOffset;
    }

    private static int gap(OrderIdResolver.Record from, OrderIdResolver.Record to) {
        return Math.floorMod(operand(to) - operand(from), 4);
    }

    private void advance(long from, long to) {
        for (long wall = from; wall <= to; wall++) resolver.advance(wall);
    }

    /**
     * Island 2's T ranks between island 1's R1 and R2 in slot 10 but was allocated after both
     * (native 100, 101, 102). T keeps its native ID, one above its place in the order R1, T, R2,
     * so island 2 carries 1. Returns T.
     */
    private OrderIdResolver.Record transmitterCarriesOne(long transmitterSequence) {
        var receiver = admit(10, 1, 1);
        var transmitter = admit(10, 2, transmitterSequence);
        item(receiver, 100, 1);
        item(receiver, 101, 3);
        var t = item(transmitter, 102, 2);
        resolver.seal(receiver);
        resolver.seal(transmitter);
        return t;
    }

    // Reviewer B L1: a foreign allocation that ranks before the island's tail leaves later IDs.

    /** Global order R1, T, R2, X, ..., N: the step from R2 to N omits T, which ranks before R2. */
    @Test
    void aForeignRecordRankedBeforeTheTailIsNotCountedAgainInTheNextSlot() {
        var receiver = admit(10, 1, 1);
        var transmitter = admit(10, 2, 1);
        var r1 = item(receiver, 100, 1);
        var r2 = item(receiver, 101, 3);
        item(transmitter, 103, 2);
        resolver.seal(receiver);
        resolver.seal(transmitter);
        var n = item(admit(11, 1, 2), 110, 1);
        resolver.seal(n.unit);
        advance(13, 15);
        assertEquals(2, gap(r1, r2));
        assertEquals(110 - 101 - 1, operand(n) - operand(r2), "native 9 less T");
        assertEquals(0, resolver.stats().phaseConflicts());
    }

    /** Reviewer B probe: T ranks after R1, the island's last record of slot 10, but was allocated before it. */
    @Test
    void aTransmitterRankedAfterTheReceiversLastItemOfASlotReachesItsNextSlot() {
        var receiver = admit(10, 1, 1);
        var transmitter = admit(10, 2, 1);
        var r1 = item(receiver, 101, 1);
        item(transmitter, 100, 2);
        resolver.seal(receiver);
        resolver.seal(transmitter);
        var next = admit(11, 1, 2);
        var r2 = item(next, 102, 1);
        resolver.seal(next);
        advance(13, 15);
        assertEquals(0, resolver.stats().dropped());
        assertEquals(0, resolver.stats().phaseConflicts());
        assertEquals(2, gap(r1, r2), "global order R1, T, R2");
    }

    /** Reviewer B probe, mirrored: T ranks before R2 in R2's slot but was allocated after it. */
    @Test
    void aTransmitterRankedBeforeTheReceiversFirstItemOfASlotShiftsThatItem() {
        var first = admit(10, 1, 1);
        var r1 = item(first, 100, 1);
        resolver.seal(first);
        var second = admit(11, 1, 2);
        var transmitter = admit(11, 2, 1);
        var r2 = item(second, 101, 2);
        item(transmitter, 102, 1);
        resolver.seal(second);
        resolver.seal(transmitter);
        advance(13, 15);
        assertEquals(0, resolver.stats().phaseConflicts());
        assertEquals(2, gap(r1, r2), "global order R1, T, R2");
    }

    /** Reviewer B probe: T fell between R1 and R2 natively and ranks after both: R1, R2, T, R3. */
    @Test
    void aForeignAllocationRankedBehindTheIslandsTailStaysBeforeItsNextSlot() {
        var receiver = admit(10, 1, 1);
        var transmitter = admit(10, 2, 1);
        var r1 = item(receiver, 100, 1);
        var r2 = item(receiver, 102, 2);
        item(transmitter, 101, 3);
        resolver.seal(receiver);
        resolver.seal(transmitter);
        var r3 = item(admit(11, 1, 2), 103, 1);
        resolver.seal(r3.unit);
        advance(13, 15);
        assertEquals(1, gap(r1, r2), "global order R1, R2, T");
        assertEquals(3, gap(r1, r3), "global order R1, R2, T, R3");
    }

    /** Reviewer B control: a skipped sequence number breaks the chain; the native distance applies. */
    @Test
    void withoutTheCarryTheNextSlotStartsAtItsNativePhase() {
        var receiver = admit(10, 1, 1);
        var transmitter = admit(10, 2, 1);
        var r1 = item(receiver, 100, 1);
        item(receiver, 102, 2);
        item(transmitter, 101, 3);
        resolver.seal(receiver);
        resolver.seal(transmitter);
        var r3 = item(admit(11, 1, 3), 103, 1);
        resolver.seal(r3.unit);
        advance(13, 15);
        assertEquals(103, operand(r3));
        assertEquals(3, gap(r1, r3));
    }

    // Two slots that interleave in native time (review 6).

    /**
     * Island 1 ran its slot 11 unit before island 2's slot 10 unit allocated T. Global order R1,
     * T, R2, F: T lies between R1 and R2 and not between R2 and F, so R2 to F keeps step 1.
     */
    @Test
    void aRecordOfTheTailSlotAllocatedAfterTheNextItemIsCountedBeforeIt() {
        var receiver = admit(10, 1, 1);
        var transmitter = admit(10, 2, 1);
        var r1 = item(receiver, 100, 1);
        var r2 = item(receiver, 101, 3);
        var next = admit(11, 1, 2);
        var f = item(next, 102, 1);
        item(transmitter, 103, 2);
        resolver.seal(receiver);
        resolver.seal(transmitter);
        resolver.seal(next);
        advance(13, 14);
        assertEquals(2, gap(r1, r2));
        assertEquals(1, operand(f) - operand(r2));
        assertEquals(0, resolver.stats().phaseConflicts());
    }

    /**
     * Island 2 ran its slot 11 unit (F) while island 1 was still in slot 10 between I and D.
     * Global order I, D, F, N. The carry anchors on the last item I, whose step to N is 3; an
     * anchor on the non-item D would count F twice.
     */
    @Test
    void theCarryAnchorsOnTheLastItemWhenANextSlotRecordFallsBehindIt() {
        var island = admit(10, 1, 1);
        var i = item(island, 100, 1);
        var d = record(island, 102, 2, false);
        resolver.seal(island);
        var foreign = admit(11, 2, 1);
        item(foreign, 101, 1);
        resolver.seal(foreign);
        var n = item(admit(11, 1, 2), 103, 2);
        resolver.seal(n.unit);
        advance(13, 15);
        assertEquals(102, published(d));
        assertEquals(3, operand(n) - operand(i), "global order I, D, F, N");
    }

    // Reviewer A medium: a non-item tail.

    /**
     * Reviewer A probe fixture. Global order first, T, tail, D, next: vanilla's step from the tail item
     * to the next item is 2. The reviewer asserted the native step 3, which was FIX8's contract;
     * under vanilla parity the carried step is 2.
     */
    @Test
    void aNonItemAfterTheTailKeepsTheVanillaStepFromTheLastItem() {
        var receiver = admit(10, 1, 0);
        var transmitter = admit(10, 2, 0);
        var first = item(receiver, 100, 1);
        var tail = item(receiver, 101, 3);
        record(transmitter, 102, 2, false);
        var nonItem = record(receiver, 103, 4, false);
        resolver.seal(receiver);
        resolver.seal(transmitter);
        var next = item(admit(11, 1, 1), 104, 1);
        resolver.seal(next.unit);
        advance(13, 14);
        assertEquals(2, operand(tail) - operand(first));
        assertEquals(103, published(nonItem));
        assertEquals(0, resolver.stats().phaseConflicts());
        assertEquals(2, gap(tail, next), "global order first, T, tail, D, next");
    }

    /**
     * A rotated group (B read its gate early) ends in a non-item D. The carry 3 comes from the
     * last item C; the next slot keeps vanilla's step 2 from C (order A, F1, B, F2, C, D, N).
     */
    @Test
    void aRotatedGroupEndingInANonItemCarriesTheItemsShift() {
        var island = admit(10, 1, 1);
        var foreign = admit(10, 2, 1);
        var a = item(island, 100, 1);
        var b = item(island, 101, 3);
        var c = item(island, 102, 5);
        var d = record(island, 105, 6, false);
        item(foreign, 103, 2);
        item(foreign, 104, 4);
        assertNotEquals(0, b.item.read(101, 3) & ItemOrderPhase.PENDING);
        resolver.seal(island);
        resolver.seal(foreign);
        var n = item(admit(11, 1, 2), 106, 1);
        resolver.seal(n.unit);
        advance(13, 14);
        assertEquals(101 & 3, operand(b) & 3);
        assertEquals(2, operand(b) - operand(a));
        assertEquals(2, operand(c) - operand(b));
        assertEquals(published(c) + 1, published(d));
        assertEquals(2, operand(n) - operand(c));
        assertEquals(1, resolver.stats().phaseAlignedUnits(), "only slot 10 rotates away from its carry");
        assertEquals(0, resolver.stats().phaseConflicts());
    }

    // The carried shift itself, with a nonzero carry.

    /** Island 2's next item keeps vanilla's step from T: order R1, T, R2, ..., N. */
    @Test
    void aNonzeroCarryKeepsTheVanillaStep() {
        var t = transmitterCarriesOne(1);
        var n = item(admit(11, 2, 2), 106, 1);
        resolver.seal(n.unit);
        advance(13, 15);
        assertEquals(102, operand(t));
        assertEquals(107, operand(n), "order R1, T, R2, 103, 104, 105, N: step 5 from T");
    }

    // Reviewer A medium: a failed unit.

    /** A failed unit between two units of the same slot restarts the carry at the native phase. */
    @Test
    void aFailedUnitBetweenTwoUnitsOfOneSlotClearsTheCarry() {
        var t = transmitterCarriesOne(1);
        resolver.seal(admit(11, 2, 2));
        var failed = item(admit(11, 2, 3), 104, 1);
        assertTrue(failed.item.expire());
        var next = item(admit(11, 2, 4), 106, 1);
        resolver.seal(next.unit);
        advance(13, 20);
        assertEquals(102, operand(t));
        assertEquals(104, failed.item.read(104, 10));
        assertEquals(1, resolver.stats().dropped());
        assertEquals(106, operand(next), "the first item after a failed unit restarts at the native phase");
    }

    /** A unit missing from the slot (a sequence hole) breaks the chain like a failed one. */
    @Test
    void aSequenceHoleInsideASlotClearsTheCarry() {
        var t = transmitterCarriesOne(1);
        resolver.seal(admit(11, 2, 2));
        var next = item(admit(11, 2, 4), 106, 1);
        resolver.seal(next.unit);
        advance(13, 15);
        assertEquals(102, operand(t));
        assertEquals(106, operand(next));
    }

    /** Control for the two tests above: the same units without the failure keep the carry. */
    @Test
    void consecutiveUnitsOfOneSlotKeepTheCarry() {
        transmitterCarriesOne(1);
        resolver.seal(admit(11, 2, 2));
        resolver.seal(admit(11, 2, 3));
        var next = item(admit(11, 2, 4), 106, 1);
        resolver.seal(next.unit);
        advance(13, 15);
        assertEquals(107, operand(next));
    }

    // Reviewer A low: expiry at use.

    /** An island back after more than the retention window restarts at the native phase. */
    @Test
    void theCarryExpiresAtUseAfterTheRetentionWindow() {
        var t = transmitterCarriesOne(1);
        resolver.advance(13);
        long back = 10 + OrderIdResolver.ISLAND_ORDER_RETENTION + 1;
        var next = item(admit(back, 2, 2), 106, 1);
        resolver.seal(next.unit);
        resolver.advance(back + 3);
        assertEquals(102, operand(t));
        assertEquals(106, operand(next), "no ranked unit of the island for 1201 slots");
    }

    /** Within the window the carry still applies. */
    @Test
    void theCarryHoldsUntilTheEndOfTheRetentionWindow() {
        transmitterCarriesOne(1);
        resolver.advance(13);
        long back = 10 + OrderIdResolver.ISLAND_ORDER_RETENTION;
        var next = item(admit(back, 2, 2), 106, 1);
        resolver.seal(next.unit);
        resolver.advance(back + 3);
        assertEquals(107, operand(next));
    }

    // Documented limit 3: operands of different islands follow each island's own chain.

    /**
     * Reviewer A probe fixture. Each island keeps its own vanilla step: island 1 starts slot 11 at
     * carry 0, island 2 at carry 1. Their native gap 1 becomes 2.
     */
    @Test
    void crossIslandOperandsFollowEachIslandsOwnCarry() {
        transmitterCarriesOne(1);
        var local = item(admit(11, 1, 2), 104, 1);
        var remote = item(admit(11, 2, 2), 105, 2);
        resolver.seal(local.unit);
        resolver.seal(remote.unit);
        advance(13, 14);
        assertEquals(104, operand(local));
        assertEquals(106, operand(remote));
    }

    // Helpers.

    @Test
    void nativeIdCountsCompareRelativeToTheFirstId() {
        int[] ids = {Integer.MAX_VALUE - 1, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE + 2};
        assertEquals(2, OrderIdResolver.countAfter(ids, Integer.MAX_VALUE));
        assertEquals(1, OrderIdResolver.countBefore(ids, Integer.MAX_VALUE));
        assertEquals(4, OrderIdResolver.countAfter(ids, Integer.MAX_VALUE - 5));
        assertEquals(4, OrderIdResolver.countBefore(ids, Integer.MIN_VALUE + 3));
        assertEquals(0, OrderIdResolver.countAfter(null, 5));
        assertEquals(0, OrderIdResolver.countBefore(new int[0], 5));
    }
}
