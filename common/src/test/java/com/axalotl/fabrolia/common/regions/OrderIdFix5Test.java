package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the findings of review 4. Each test states the value the base build
 * (native IDs) or vanilla (one global order) produces and asserts it.
 */
class OrderIdFix5Test {
    private static OrderIdResolver.Unit admit(OrderIdResolver resolver, OrderIdResolver.Lane lane,
                                               long slot, long island, long sequence) {
        var unit = new OrderIdResolver.Unit(slot, 0, island, sequence, resolver.levelToken());
        resolver.admit(lane, unit);
        return unit;
    }

    private static void append(OrderIdResolver.Lane lane, OrderIdResolver.Unit unit, ItemOrderPhase item,
                               int realId, long order) {
        lane.append(new OrderIdResolver.Record(unit, item, realId,
                new OrderIdResolver.Key(OrderIds.BLOCK_TICKS, 0, true, order), null));
    }

    private static ItemOrderPhase item(OrderIdResolver.Lane lane, OrderIdResolver.Unit unit, int id, long order) {
        var item = new ItemOrderPhase(unit);
        append(lane, unit, item, id, order);
        return item;
    }

    /** The vanilla gate of a resting item: does it move in this tick? */
    private static boolean moves(ItemOrderPhase item, int realId, int tick) {
        return (tick + (int) item.read(realId, tick)) % 4 == 0;
    }

    private static List<Integer> moveTicks(OrderIdResolver resolver, ItemOrderPhase item, int realId,
                                           int rankBeforeTick) {
        List<Integer> observed = new ArrayList<>();
        for (int tick = 1; tick <= 14; tick++) {
            if (tick == rankBeforeTick) resolver.advance(7);
            if (moves(item, realId, tick)) observed.add(tick);
        }
        return observed;
    }

    /** Finding 4: a lone island's resting item moves on the ticks its native ID gives, whenever its unit ranks. */
    @Test
    void loneIslandItemKeepsItsNativeMoveTicksWheneverItsUnitRanks() {
        for (int rankBeforeTick = 2; rankBeforeTick <= 8; rankBeforeTick++) {
            var resolver = new OrderIdResolver(2);
            var lane = resolver.register(Thread.currentThread());
            var unit = admit(resolver, lane, 4, 1, 0);
            append(lane, unit, null, 99, 1);
            var item = item(lane, unit, 100, 2);
            resolver.seal(unit);
            assertEquals(List.of(4, 8, 12), moveTicks(resolver, item, 100, rankBeforeTick),
                    "rank visible before item tick " + rankBeforeTick);
            assertEquals(OrderIdResolver.State.RANKED, unit.state());
        }
    }

    /** Finding 3: an expired unit and a ranked unit of one island stay in one number space. */
    @Test
    void consecutiveItemsOfOneIslandKeepTheirGapWhenOnlyOneUnitRanks() {
        var resolver = new OrderIdResolver(2);
        var lane = resolver.register(Thread.currentThread());
        var first = admit(resolver, lane, 4, 1, 0);
        var r1 = item(lane, first, 1002, 1);
        resolver.seal(first);
        var second = admit(resolver, lane, 5, 1, 1);
        var r2 = item(lane, second, 1003, 1);
        resolver.seal(second);
        for (int tick = 1; tick <= 9; tick++) r1.read(1002, tick);   // Main did not run for nine item ticks
        for (int tick = 1; tick <= 8; tick++) r2.read(1003, tick);
        resolver.advance(8);
        resolver.advance(9);
        assertEquals(OrderIdResolver.State.FAILED, first.state());
        assertEquals(OrderIdResolver.State.RANKED, second.state());
        assertEquals(1, (int) r2.read(1003, 10) - (int) r1.read(1002, 10));
    }

    /** The purpose: another island's record that vanilla orders between two items is counted between them. */
    @Test
    void foreignRecordOrderedBetweenTwoItemsIsCountedOnceWhereverItWasAllocated() {
        for (int transmitterId : new int[] {39, 43}) {              // allocated before both, or after both
            var resolver = new OrderIdResolver(2);
            var a = resolver.register(Thread.currentThread());
            var b = resolver.register(Thread.currentThread());
            var receiver = admit(resolver, a, 4, 1, 0);
            var transmitter = admit(resolver, b, 4, 2, 0);
            var r1 = item(a, receiver, 40, 1);
            // Native ID 41 belongs to an allocation without a record (Main, a load, a failed unit).
            var r2 = item(a, receiver, 42, 3);
            var t = item(b, transmitter, transmitterId, 2);
            resolver.seal(receiver);
            resolver.seal(transmitter);
            resolver.advance(7);
            assertEquals(40, (int) r1.read(40, 5));
            assertEquals(3, (int) r2.read(42, 5) - (int) r1.read(40, 5), "transmitter id " + transmitterId);
            assertEquals(transmitterId, (int) t.read(transmitterId, 5));
        }
    }

    /** Finding 5 (i): a slot that another island shares does not shift against the island's next slot. */
    @Test
    void gapBetweenTwoSlotsOfOneIslandDoesNotDependOnAnotherIslandsEarlyItem() {
        var resolver = new OrderIdResolver(3);
        var a = resolver.register(Thread.currentThread());
        var b = resolver.register(Thread.currentThread());
        var c = resolver.register(Thread.currentThread());
        var a1 = admit(resolver, a, 10, 1, 0);
        var b1 = admit(resolver, b, 10, 2, 0);
        var r1 = item(a, a1, 100, 1);
        append(b, b1, null, 101, 2);
        resolver.seal(a1);
        resolver.seal(b1);
        var a2 = admit(resolver, a, 11, 1, 1);
        var c1 = admit(resolver, c, 11, 3, 0);
        var r2 = item(a, a2, 104, 1);
        var x = item(c, c1, 107, 2);
        resolver.seal(a2);
        resolver.seal(c1);
        assertTrue(moves(x, 107, 1));                               // C's item rests and moves while pending
        resolver.advance(13);
        resolver.advance(14);
        // Base: the native gap. Nothing of another island lies between the two in either slot's order.
        assertEquals(104 - 100, (int) r2.read(104, 9) - (int) r1.read(100, 9));
        assertEquals(107, (int) x.read(107, 9));
    }

    /** Finding 9: a slot that ranks before an earlier, waiting slot does not reorder anything across slots. */
    @Test
    void slotsRankedOutOfOrderLeaveGapsAcrossSlotsAsAllocated() {
        var resolver = new OrderIdResolver(3);
        var a = resolver.register(Thread.currentThread());
        var b = resolver.register(Thread.currentThread());
        var c = resolver.register(Thread.currentThread());
        var a1 = admit(resolver, a, 10, 1, 0);
        var c1 = admit(resolver, c, 10, 3, 0);                      // open: C's unit is still running
        var r1 = item(a, a1, 100, 1);
        resolver.seal(a1);
        var b1 = admit(resolver, b, 11, 2, 0);
        var t = item(b, b1, 101, 1);
        resolver.seal(b1);
        var a2 = admit(resolver, a, 12, 1, 1);
        var r2 = item(a, a2, 102, 1);
        resolver.seal(a2);
        resolver.advance(14);                                       // slot 11 ranks, slot 10 waits for C
        resolver.seal(c1);
        resolver.advance(15);
        assertEquals(100, (int) r1.read(100, 9));
        assertEquals(101, (int) t.read(101, 9));
        assertEquals(102, (int) r2.read(102, 9));
    }

    /** Two units of one island in one slot are separate rounds: each keeps its own native anchor. */
    @Test
    void everyUnitIsAnchoredAtItsFirstNativeId() {
        var resolver = new OrderIdResolver(2);
        var a = resolver.register(Thread.currentThread());
        var b = resolver.register(Thread.currentThread());
        var first = admit(resolver, a, 4, 1, 0);
        var other = admit(resolver, b, 4, 2, 0);
        var x1 = item(a, first, 500, 1);
        var x2 = item(a, first, 501, 5);
        append(b, other, null, 600, 2);
        append(b, other, null, 601, 3);
        var y = item(b, other, 602, 9);
        resolver.seal(first);
        resolver.seal(other);
        resolver.advance(7);
        assertEquals(500, (int) x1.read(500, 5));
        assertEquals(503, (int) x2.read(501, 5));                   // two foreign records ordered between
        assertEquals(603, (int) y.read(602, 5));                    // one foreign record ordered inside B's unit
    }

    private static OrderSlotClock.Frame frameAt(long[][] frames, long timeMs) {
        var clock = new OrderSlotClock();
        int tick = 0;
        for (long[] frame : frames) {
            if (frame[0] > timeMs) break;
            clock.publish(frame[1] * MS, false, tick++, OrderSlotClock.SLOT_NANOS, frame[0] * MS);
        }
        return clock.frame();
    }

    private static final long MS = 1_000_000L;

    /**
     * Finding 2, slot membership. Islands A and B tick every 50 ms and are never late; their
     * deadlines differ by 40 ms. Main: frames 0..2 on time, frame 3 starts 150 ms late, then
     * Main catches up back to back. Each island keeps one slot per tick, the same for both.
     */
    @Test
    void oneLongMainFrameLeavesPunctualIslandsOneSlotPerTick() {
        // {frame start, frame deadline} in ms
        long[][] frames = {{0, 0}, {50, 50}, {100, 100}, {300, 150}, {315, 200}, {330, 250}, {345, 300}, {350, 350},
                {400, 400}, {450, 450}};
        List<Long> slotsA = new ArrayList<>();
        List<Long> slotsB = new ArrayList<>();
        long previousA = -1;
        long previousB = -1;
        for (int n = 2; n <= 8; n++) {
            long deadlineA = (50L * n + 5) * MS;
            long deadlineB = (50L * n + 45) * MS;
            previousA = frameAt(frames, deadlineA / MS).islandSlot(previousA, deadlineA, deadlineA);
            previousB = frameAt(frames, deadlineB / MS).islandSlot(previousB, deadlineB, deadlineB);
            slotsA.add(previousA);
            slotsB.add(previousB);
        }
        assertEquals(List.of(2L, 3L, 4L, 5L, 6L, 7L, 8L), slotsA);
        assertEquals(slotsA, slotsB);
    }

    /**
     * Finding 2, slow Main. Main runs frames of {@code frameMs} (its deadline grid advances 50 ms
     * per frame), an island ticks every 50 ms and creates one item per tick. Returns how many of
     * the first 100 units failed (their items reached tick 9 before Main ranked the unit).
     */
    private static int failedUnitsWithMainFrames(int frameMs) {
        var resolver = new OrderIdResolver(2);
        var lane = resolver.register(Thread.currentThread());
        var clock = new OrderSlotClock();
        record Live(ItemOrderPhase item, OrderIdResolver.Unit unit, int id, long born) {}
        List<Live> items = new ArrayList<>();
        long previous = -1;
        int sequence = 0;
        int nextId = 5000;
        long mainFrame = -1;
        for (long now = 0; now < 8000; now += 5) {
            if (now % frameMs == 0) {
                mainFrame++;
                clock.publish(mainFrame * 50 * MS, false, (int) mainFrame, OrderSlotClock.SLOT_NANOS, now * MS);
            }
            if (now % 50 == 5) {
                previous = clock.frame().islandSlot(previous, now * MS, now * MS);
                var unit = admit(resolver, lane, previous, 1, sequence++);
                int id = nextId++;
                items.add(new Live(item(lane, unit, id, 1), unit, id, now));
                resolver.seal(unit);
                for (Live live : items) live.item().read(live.id(), (int) ((now - live.born()) / 50) + 1);
            }
            if (now % frameMs == frameMs - 5) resolver.advance(clock.frame().wallSlot(now * MS));
        }
        int failed = 0;
        for (Live live : items.subList(0, 100)) {
            if (live.unit().state() != OrderIdResolver.State.RANKED) failed++;
        }
        return failed;
    }

    @Test
    void mainAtTenAndAtFiveTpsStillRanksEveryUnitOfATwentyTpsIsland() {
        assertEquals(0, failedUnitsWithMainFrames(50));
        assertEquals(0, failedUnitsWithMainFrames(100));
        assertEquals(0, failedUnitsWithMainFrames(200));
    }

    /** The limit that remains: with Main frames above a quarter second, units expire and keep native IDs. */
    @Test
    void mainFramesAboveAQuarterSecondExpireUnits() {
        assertEquals(List.of(0, 0, 0, 0, 17, 50, 75), List.of(failedUnitsWithMainFrames(50),
                failedUnitsWithMainFrames(100), failedUnitsWithMainFrames(200), failedUnitsWithMainFrames(250),
                failedUnitsWithMainFrames(300), failedUnitsWithMainFrames(500), failedUnitsWithMainFrames(1000)));
    }

    /**
     * A frame that starts late at a rate change takes the wall slot of the old grid; a late
     * sprint start takes the slot after it, which an island may already hold.
     */
    @Test
    void lateFrameAtARateChangeOrSprintStartContinuesFromTheWallSlot() {
        var clock = new OrderSlotClock();
        clock.publish(0, false, 0, 50 * MS, 0);
        clock.publish(50 * MS, false, 1, 50 * MS, 50 * MS);
        clock.publish(100 * MS, false, 2, 100 * MS, 260 * MS);   // rate change, frame starts 160 ms late
        assertEquals(5, clock.frame().slot());
        assertEquals(5, clock.frame().islandSlot(4, 100 * MS, 260 * MS));
        var sprint = new OrderSlotClock();
        sprint.publish(0, false, 0, 50 * MS, 0);
        sprint.publish(50 * MS, true, 1, 50 * MS, 260 * MS);
        assertEquals(6, sprint.frame().slot());
    }


    /**
     * Finding 6. Island 3 has one long unit in slot 10 that stays open. Island 1 ticks on time in
     * slots 10 to 13. Its unit in slot 10 has to wait for the slot; its later units do not.
     */
    @Test
    void anOpenUnitDelaysOnlyItsOwnSlot() {
        var resolver = new OrderIdResolver(2);
        var healthy = resolver.register(Thread.currentThread());
        var slowLane = resolver.register(Thread.currentThread());
        var slow = admit(resolver, slowLane, 10, 3, 0);
        List<OrderIdResolver.Unit> units = new ArrayList<>();
        for (int slot = 10; slot <= 13; slot++) {
            var unit = admit(resolver, healthy, slot, 1, slot - 10);
            item(healthy, unit, 700 + slot, 1);
            resolver.seal(unit);
            units.add(unit);
        }
        resolver.advance(11 + OrderIdResolver.ADMISSION_DELAY);
        assertEquals(OrderIdResolver.State.PENDING, units.get(0).state());
        assertEquals(OrderIdResolver.State.RANKED, units.get(1).state(), "slot 11");
        resolver.advance(12 + OrderIdResolver.ADMISSION_DELAY);
        assertEquals(OrderIdResolver.State.PENDING, units.get(0).state());
        assertEquals(OrderIdResolver.State.RANKED, units.get(2).state(), "slot 12");
        resolver.seal(slow);
        resolver.advance(13 + OrderIdResolver.ADMISSION_DELAY);
        assertEquals(OrderIdResolver.State.RANKED, units.get(0).state());
        assertEquals(OrderIdResolver.State.RANKED, units.get(3).state());
        assertEquals(OrderIdResolver.State.RANKED, slow.state());
        assertEquals(0, resolver.stats().forcedCloses());
    }

    /**
     * Finding 7. An island splits between two of its ticks, and the fragment's first unit (a new
     * identity, sequence 0) lands in the slot of the old identity's last unit. The two units are
     * consecutive ticks of one build, so the later one is ordered after the earlier one, not
     * between its records. The topology cut stamps that unit with the round after the old
     * identity's (OrderIds.cutTopology; OrderIdFix7Test covers the stamp).
     */
    @Test
    void firstUnitOfANewIslandIdentityIsOrderedAfterTheUnitsAlreadyInItsSlot() {
        var resolver = new OrderIdResolver(2);
        var lane = resolver.register(Thread.currentThread());
        var other = resolver.register(Thread.currentThread());
        var lastOfOld = admit(resolver, lane, 10, 1, 7);
        var first = item(lane, lastOfOld, 500, 1);
        var second = item(lane, lastOfOld, 501, 3);
        resolver.seal(lastOfOld);
        var firstOfNew = new OrderIdResolver.Unit(10, 0, 2, 0, resolver.levelToken());
        firstOfNew.repeat = 1;
        resolver.admit(other, firstOfNew);
        var later = item(other, firstOfNew, 502, 2);
        resolver.seal(firstOfNew);
        resolver.advance(10 + OrderIdResolver.ADMISSION_DELAY);
        assertEquals(500, (int) first.read(500, 4));
        assertEquals(501, (int) second.read(501, 4));
        assertEquals(502, (int) later.read(502, 4));
        assertEquals(0, resolver.stats().movedRecords());
    }

    /** Two new identities in one slot (both fragments of a split) keep one common order. */
    @Test
    void twoNewIslandIdentitiesInOneSlotShareARound() {
        var resolver = new OrderIdResolver(2);
        var lane = resolver.register(Thread.currentThread());
        var other = resolver.register(Thread.currentThread());
        var left = admit(resolver, lane, 10, 1, 0);
        var first = item(lane, left, 500, 1);
        var third = item(lane, left, 501, 3);
        resolver.seal(left);
        var right = admit(resolver, other, 10, 2, 0);
        item(other, right, 502, 2);
        resolver.seal(right);
        resolver.advance(10 + OrderIdResolver.ADMISSION_DELAY);
        assertEquals(500, (int) first.read(500, 4));
        assertEquals(502, (int) third.read(501, 4));     // the other fragment's record is between
    }

    /** Finding 10: a unit that fails without sealing must not keep its island object reachable. */
    @Test
    void failedIslandUnitDropsItsIsland() throws Exception {
        var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) unsafeField.get(null);
        var island = (IslandRegistry.PIsland) unsafe.allocateInstance(IslandRegistry.PIsland.class);
        var resolver = new OrderIdResolver(1);
        var unit = new OrderIds.IslandUnit(4, 0, island, 0, resolver.levelToken());
        var held = OrderIds.IslandUnit.class.getDeclaredField("island");
        held.setAccessible(true);
        assertSame(island, held.get(unit));
        assertTrue(unit.fail());
        assertNull(held.get(unit));
    }
}
