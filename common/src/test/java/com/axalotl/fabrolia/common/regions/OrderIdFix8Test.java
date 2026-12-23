package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * FIX8: the cross-slot carry of an island's phase shift (review 6 Medium 4, limit 5) and its
 * documented limits, and the detector seal guard (limit 6 corner). In every receiver fixture
 * below island 1 allocates R1 and R2 in slot 10 and island 2's T is ranked between them, so R2
 * leaves the slot one above its native phase.
 */
class OrderIdFix8Test {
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

    private static int step(OrderIdResolver.Record from, OrderIdResolver.Record to) {
        return Math.floorMod(operand(to) - operand(from), 4);
    }

    private OrderIdResolver.Record[] receiverSlot() {
        var receiver = admit(10, 1, 1);
        var transmitter = admit(10, 2, 1);
        var r1 = record(receiver, 100, 1);
        var r2 = record(receiver, 101, 3);
        record(transmitter, 103, 2);
        resolver.seal(receiver);
        resolver.seal(transmitter);
        return new OrderIdResolver.Record[] {r1, r2};
    }

    /**
     * Island 1 ticks in slots 11 and 12 without allocating; its next item is in slot 13. FIX10:
     * the global order R1, T, R2, ..., after puts T before R2, so the step from R2 is the native
     * 9 less one (FIX8 kept the native 9).
     */
    @Test
    void theCarryPassesThroughUnitsWithoutAllocations() {
        var trio = receiverSlot();
        resolver.seal(admit(11, 1, 2));
        resolver.seal(admit(12, 1, 3));
        var after = record(admit(13, 1, 4), 110, 1);
        resolver.seal(after.unit);
        for (long wall = 13; wall <= 16; wall++) resolver.advance(wall);
        assertEquals(2, operand(trio[1]) - operand(trio[0]));
        assertEquals(Math.floorMod(110 - 101 - 1, 4), step(trio[1], after), "vanilla step from R2");
        assertEquals(110, operand(after));
        assertEquals(0, resolver.stats().phaseAlignedUnits());
        assertEquals(0, resolver.stats().phaseConflicts());
    }

    /**
     * Limit 5 before FIX8. B read its gate while pending and fixes the group's rotation at 3;
     * the unobserved tail C leaves the slot one above its native phase (in-slot correction 2,
     * rotation 3). The next slot carries that shift. FIX10: the global order A, F1, B, F2, C, N
     * puts both foreign records before C, so the step C to N is 1 (FIX8 kept the native 3).
     */
    @Test
    void aRotatedUnobservedTailCarriesItsShiftToTheNextSlot() {
        var island = admit(10, 1, 1);
        var foreign = admit(10, 2, 1);
        var a = record(island, 100, 1);
        var b = record(island, 101, 3);
        var c = record(island, 102, 5);
        record(foreign, 103, 2);
        record(foreign, 104, 4);
        long pending = b.item.read(101, 3);
        assertNotEquals(0, pending & ItemOrderPhase.PENDING);
        resolver.seal(island);
        resolver.seal(foreign);
        var next = admit(11, 1, 2);
        var n = record(next, 105, 1);
        resolver.seal(next);
        resolver.advance(13);
        resolver.advance(14);
        assertEquals(101 & 3, operand(b) & 3, "the observed item keeps its phase");
        assertEquals(2, operand(b) - operand(a));
        assertEquals(2, operand(c) - operand(b));
        assertEquals(1, Math.floorMod(operand(c) - 102, 4));
        assertEquals(1, step(c, n), "vanilla step from the tail");
        assertEquals(1, resolver.stats().phaseAlignedUnits(), "only slot 10 rotates away from its carry");
        assertEquals(0, resolver.stats().phaseConflicts());
    }

    /**
     * Limit 5 remainder. The next slot's item read its gate before ranking, so its native phase
     * is fixed and the carry cannot apply: the group keeps the observed decision and the step
     * from R2 differs from the native one.
     */
    @Test
    void anEarlyReadInTheNextSlotKeepsItsNativePhaseOverTheCarry() {
        var trio = receiverSlot();
        var next = admit(11, 1, 2);
        var early = record(next, 102, 1);
        resolver.seal(next);
        long pending = early.item.read(102, 2); // (2 + 102) % 4 == 0: it moves on its native phase.
        assertNotEquals(0, pending & ItemOrderPhase.PENDING);
        resolver.advance(13);
        resolver.advance(14);
        assertEquals(102, operand(early));
        assertEquals(0, operand(early) - operand(trio[1]), "the carried step 1 is lost");
        assertEquals(1, resolver.stats().phaseAlignedUnits());
        assertEquals(0, resolver.stats().phaseConflicts());
    }

    /**
     * Out-of-order limit. Slot 10 waits for island 3's open unit while island 1's slot 11 ranks.
     * The carry chains only through ranked units in order, so slots 11 and 12 start at the
     * native phase; slot 10 keeps its in-slot gap.
     */
    @Test
    void aSlotThatRanksBeforeTheIslandsEarlierSlotRestartsAtTheNativePhase() {
        var trio = receiverSlot();
        var open = admit(10, 3, 1);
        var following = record(admit(11, 1, 2), 102, 1);
        resolver.seal(following.unit);
        var later = record(admit(12, 1, 3), 104, 1);
        resolver.seal(later.unit);
        resolver.advance(14);
        assertEquals(1, resolver.rankedLastAdvance(), "slot 11 ranked, slot 10 waits");
        resolver.seal(open);
        resolver.advance(15);
        assertEquals(2, operand(trio[1]) - operand(trio[0]));
        assertEquals(102, operand(following));
        assertEquals(104, operand(later));
        assertEquals(0, resolver.stats().phaseConflicts());
    }

    /** A unit that fails keeps its items native, so the island's next group starts native too. */
    @Test
    void aFailedUnitRestartsTheCarryAtTheNativePhase() {
        var trio = receiverSlot();
        var failed = admit(11, 1, 2);
        assertTrue(failed.fail());
        var after = record(admit(12, 1, 3), 102, 1);
        resolver.seal(after.unit);
        for (long wall = 13; wall <= 15; wall++) resolver.advance(wall);
        assertEquals(2, operand(trio[1]) - operand(trio[0]));
        assertEquals(102, operand(after));
    }

    /**
     * Limit 6 corner. Main is in epoch 0. A leading island sealed epoch 9; a lagging island then
     * reads epoch 1, which shares the history index. It must not replace the leading seal:
     * later detectors of epoch 9 read the sealed input, not their own live one.
     */
    @Test
    void aLaggingIslandKeepsALeadingIslandsDetectorSeal() {
        var clock = new DetectorOrderClock();
        var sealed = new DetectorOrderClock.Sample(18_000, 180f, 11);
        var later = new DetectorOrderClock.Sample(6_000, 0f, 0);
        clock.publish(0, 0, 0, sealed);
        assertEquals(0, clock.epochAt(0));
        assertSame(sealed, clock.sample(9));
        clock.publish(5, 5, 5, later);
        assertSame(later, clock.sample(1), "the lagging reader uses the live input");
        assertSame(sealed, clock.sample(9), "the leading seal stays");
        // Main crossing into epoch 1 never replaces the later epoch either. Epoch 1 is beyond the
        // retained history, so its detectors go on with the live input.
        clock.publish(20, 20, 20, later);
        assertSame(later, clock.sample(1));
        assertSame(sealed, clock.sample(9));
    }
}
