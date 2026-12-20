package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OrderIdResolverTest {
    private static OrderIdResolver.Unit admit(OrderIdResolver resolver, OrderIdResolver.Lane lane,
                                               long slot, long island) {
        var unit = new OrderIdResolver.Unit(slot, 0, island, 0, resolver.levelToken());
        resolver.admit(lane, unit);
        return unit;
    }

    private static void append(OrderIdResolver.Lane lane, OrderIdResolver.Unit unit, ItemOrderPhase item,
                               int realId, int phase, long order) {
        lane.append(new OrderIdResolver.Record(unit, item, realId,
                new OrderIdResolver.Key(phase, 0, true, order), null));
    }

    private static ItemOrderPhase item(OrderIdResolver.Lane lane, OrderIdResolver.Unit unit, int id, long order) {
        var item = new ItemOrderPhase(unit);
        append(lane, unit, item, id, OrderIds.BLOCK_TICKS, order);
        return item;
    }

    /** A record kept by the test, to read its position in the order of all ranked records. */
    private static OrderIdResolver.Record record(OrderIdResolver.Lane lane, OrderIdResolver.Unit unit, int id,
                                                 int phase, long order) {
        var record = new OrderIdResolver.Record(unit, new ItemOrderPhase(unit), id,
                new OrderIdResolver.Key(phase, 0, true, order), null);
        lane.append(record);
        return record;
    }

    @Test
    void aLaterDrainOrSchedulingRoundCannotSplitTwoEarlierReceiverDrops() {
        for (boolean laterDrain : new boolean[]{false, true}) {
            var resolver = new OrderIdResolver(1);
            var lane = resolver.register(Thread.currentThread());
            var r = admit(resolver, lane, 20, 2);
            var t = admit(resolver, lane, 20, 1);
            var a = scheduledDrop(lane, r, 100, deferred(10, 0, 0));
            var b = scheduledDrop(lane, r, 101, deferred(10, 2, 0));
            scheduledDrop(lane, t, 102, laterDrain ? deferred(11, 1, 0) : deferred(10, 1, 1));
            resolver.seal(r);
            resolver.seal(t);
            resolver.advance(23);
            assertEquals(1, b.read(101, 5) - a.read(100, 5), laterDrain ? "later event" : "later round");
        }
    }

    private static TickOrderKey.Tag deferred(int origin, int wave, long round) {
        long event = TickOrderKey.prefix(origin, OrderIds.BLOCK_EVENTS, 0, TickOrderKey.MAX_AGE);
        var tag = TickOrderKey.Tag.create(event, 0, 0, wave, null, Long.MAX_VALUE);
        for (int slot = 12; slot <= 18; slot += 2) {
            long prefix = TickOrderKey.prefix(slot, OrderIds.BLOCK_TICKS, 3, TickOrderKey.age(slot, tag));
            tag = TickOrderKey.Tag.create(prefix, slot == 12 ? round : 0, 0, 0, tag, Long.MAX_VALUE);
        }
        return tag;
    }

    @Test
    void convergedClocksKeepTheirArrivalOrderEvenWhenTheTransmitterStartedFirst() {
        for (int receiver : new int[]{1, 2}) {
            var resolver = new OrderIdResolver(1);
            var lane = resolver.register(Thread.currentThread());
            var r = admit(resolver, lane, 1040, receiver);
            var t = admit(resolver, lane, 1040, 3 - receiver);
            var rx = new TickOrderKey.Sequence();
            var tx = new TickOrderKey.Sequence();
            var receiverStart = scheduled(rx, 2, null);
            var first = scheduled(rx, 4, receiverStart);
            var middle = scheduled(tx, 6, scheduled(tx, 0, null));
            var last = scheduled(rx, 8, receiverStart);
            for (int slot = 10; slot <= 1038; slot += 2) {
                first = scheduled(rx, slot, first);
                middle = scheduled(tx, slot, middle);
                last = scheduled(rx, slot, last);
            }
            var a = scheduledDrop(lane, r, 100, first);
            var b = scheduledDrop(lane, r, 101, last);
            scheduledDrop(lane, t, 102, middle);
            resolver.seal(r);
            resolver.seal(t);
            resolver.advance(1043);
            assertEquals(2, b.read(101, 5) - a.read(100, 5));
        }
    }

    private static TickOrderKey.Tag scheduled(TickOrderKey.Sequence series, int slot, TickOrderKey.Tag parent) {
        int phase = parent == null ? OrderIds.BLOCK_EVENTS : OrderIds.BLOCK_TICKS;
        long prefix = TickOrderKey.prefix(slot, phase, 0, TickOrderKey.age(slot, parent));
        return series.next(prefix, 0, 0, parent, Long.MAX_VALUE);
    }

    @Test
    void pistonWavesInterleaveDropsRegardlessOfIslandIdOrSchedulerHops() {
        for (int hops : new int[]{0, 1, 3, 512}) {
            for (int receiver : new int[]{1, 2}) {
                var resolver = new OrderIdResolver(1);
                var lane = resolver.register(Thread.currentThread());
                long slot = 12 + 2L * hops;
                var r = admit(resolver, lane, slot, receiver);
                var t = admit(resolver, lane, slot, 3 - receiver);
                var first = pistonDrop(lane, r, 100, 0, 0, hops);
                var last = pistonDrop(lane, r, 101, 2, 1, hops);
                pistonDrop(lane, t, 102, 1, 0, hops);
                resolver.seal(r);
                resolver.seal(t);
                resolver.advance(slot + 3);
                assertEquals(2, last.read(101, 5) - first.read(100, 5),
                        "receiver " + receiver + ", scheduled hops " + hops);
            }
        }
    }

    private static ItemOrderPhase pistonDrop(OrderIdResolver.Lane lane, OrderIdResolver.Unit unit,
                                             int id, int wave, int local, int hops) {
        TickOrderKey.Tag cause = null;
        for (int step = 0; step <= hops; step++) {
            long prefix = TickOrderKey.prefix(8 + 2L * step,
                    step == 0 ? OrderIds.BLOCK_EVENTS : OrderIds.BLOCK_TICKS, 0, step == 0 ? 127 : 2);
            cause = TickOrderKey.Tag.create(prefix, 0, local, step == 0 ? wave : 0, cause, Long.MAX_VALUE);
        }
        return scheduledDrop(lane, unit, id, cause);
    }

    private static ItemOrderPhase scheduledDrop(OrderIdResolver.Lane lane, OrderIdResolver.Unit unit,
                                                int id, TickOrderKey.Tag cause) {
        var item = new ItemOrderPhase(unit);
        var key = new OrderIdResolver.Key(OrderIds.BLOCK_TICKS, 0, true, cause.prefix(), 0, cause);
        lane.append(new OrderIdResolver.Record(unit, item, id, key, null));
        return item;
    }

    @Test
    void firstCutRanksAlreadySealedUnitsIncludingMembersOnOtherLanes() {
        var resolver = new OrderIdResolver(2);
        var a = resolver.register(Thread.currentThread());
        var b = resolver.register(Thread.currentThread());
        var receiver = admit(resolver, b, 4, 1);
        var transmitter = admit(resolver, a, 4, 2);
        var last = item(a, receiver, 21, 3);
        var first = item(b, receiver, 20, 1);
        append(a, transmitter, null, 22, OrderIds.BLOCK_TICKS, 2);
        resolver.seal(receiver);
        resolver.seal(transmitter);

        resolver.advance(7);
        // The receiver keeps its first native ID; the transmitter's record counts between its two.
        assertEquals(20, first.read(20, 5));
        assertEquals(22, last.read(21, 5));
        assertEquals(3, resolver.stats().records());
        assertEquals(0, resolver.stats().pending());
        assertEquals(0, resolver.stats().forcedCloses());
    }

    @Test
    void waitsForAdmittedIslandEvenBeforeItsFirstAllocation() {
        var resolver = new OrderIdResolver(2);
        var a = resolver.register(Thread.currentThread());
        var b = resolver.register(Thread.currentThread());
        var receiver = admit(resolver, a, 10, 1);
        var transmitter = admit(resolver, b, 10, 2);
        var first = item(a, receiver, 100, 1);
        var last = item(a, receiver, 101, 3);
        resolver.seal(receiver);
        resolver.advance(13);
        assertEquals(OrderIdResolver.State.PENDING, receiver.state());
        assertEquals(0, resolver.stats().forcedCloses());

        item(b, transmitter, 102, 2);
        resolver.seal(transmitter);
        resolver.advance(14);
        assertEquals(100, first.read(100, 4));
        assertEquals(102, last.read(101, 4));
        assertEquals(0, resolver.stats().forcedCloses());
    }

    @Test
    void agedSlotFailsUnsealedUnitAndCannotRankItsLateSuffix() {
        var resolver = new OrderIdResolver(2);
        var a = resolver.register(Thread.currentThread());
        var b = resolver.register(Thread.currentThread());
        var open = admit(resolver, a, 10, 1);
        var sealed = admit(resolver, b, 10, 2);
        var prefix = item(a, open, 91, 4);
        var other = item(b, sealed, 92, 3);
        resolver.seal(sealed);
        resolver.advance(10 + OrderIdResolver.MAX_AGE - 1);
        assertEquals(OrderIdResolver.State.PENDING, sealed.state());
        item(b, open, 93, 5); // Drains on the force-close cut, without a seal.
        resolver.advance(10 + OrderIdResolver.MAX_AGE);
        assertEquals(91, prefix.read(91, 5));
        assertEquals(OrderIdResolver.State.FAILED, open.state());
        assertEquals(OrderIdResolver.State.RANKED, sealed.state());
        assertEquals(92, other.read(92, 5));
        var after = item(a, open, 94, 6);
        resolver.seal(open);
        resolver.advance(17);
        assertEquals(94, after.read(94, 5));
        assertEquals(1, resolver.stats().forcedCloses());
        assertEquals(1, resolver.stats().expiredGroups());
        assertEquals(3, resolver.stats().dropped());

        var tooLate = admit(resolver, a, 10, 3);
        assertEquals(OrderIdResolver.State.FAILED, tooLate.state());
    }

    @Test
    void laterSlotRanksWhileAnEarlierSlotOfItsIslandIsOpen() {
        var resolver = new OrderIdResolver(2);
        var a = resolver.register(Thread.currentThread());
        var b = resolver.register(Thread.currentThread());
        var first = admit(resolver, b, 10, 1);
        var second = admit(resolver, a, 11, 1);
        var laterItem = record(a, second, 201, OrderIds.BLOCK_TICKS, 1);
        resolver.seal(second);
        resolver.advance(14);
        // Order IDs are anchored per unit: slot 11 does not need slot 10 to rank first.
        assertEquals(OrderIdResolver.State.RANKED, second.state());
        assertEquals(OrderIdResolver.State.PENDING, first.state());
        var earlierItem = record(b, first, 200, OrderIds.BLOCK_TICKS, 9);
        resolver.seal(first);
        resolver.advance(15);
        assertEquals(OrderIdResolver.State.RANKED, first.state());
        assertEquals(200, earlierItem.item.read(200, 4));
        assertEquals(201, laterItem.item.read(201, 4));
    }

    @Test
    void repeatedSlotKeepsIslandUnitOrderAndModularRealIdOrder() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        var level = resolver.levelToken();
        var earlier = new OrderIdResolver.Unit(10, 0, 1, 0, level);
        var later = new OrderIdResolver.Unit(10, 0, 1, 1, level);
        resolver.admit(lane, earlier);
        resolver.admit(lane, later);
        var first = new ItemOrderPhase(earlier);
        var second = new ItemOrderPhase(earlier);
        var third = new ItemOrderPhase(later);
        append(lane, later, third, Integer.MIN_VALUE + 1, OrderIds.HEAD, 0);
        append(lane, earlier, second, Integer.MIN_VALUE, OrderIds.ENTITIES, 1);
        append(lane, earlier, first, Integer.MAX_VALUE, OrderIds.ENTITIES, 9);
        resolver.seal(earlier);
        resolver.seal(later);
        resolver.advance(13);
        // The unit counts on from its first native ID across the counter's wrap.
        assertEquals(Integer.MAX_VALUE, (int) first.read(0, 4));
        assertEquals(Integer.MIN_VALUE, (int) second.read(0, 4));
        assertEquals(Integer.MIN_VALUE + 1, (int) third.read(0, 4));
    }

    @Test
    void unitRotationPreservesEarlyGateDecisionsAndTheGapInsideTheUnit() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        var receiver = admit(resolver, lane, 4, 1);
        var transmitter = admit(resolver, lane, 4, 2);
        var first = item(lane, receiver, 7, 1);
        var last = item(lane, receiver, 8, 3);
        var middle = item(lane, transmitter, 9, 2);
        assertEquals(7, (int) first.read(7, 3));
        assertEquals(8, (int) last.read(8, 3));
        assertEquals(9, (int) middle.read(9, 3));
        resolver.seal(receiver);
        resolver.seal(transmitter);
        resolver.advance(7);
        // The transmitter's unit holds one record: its order ID is its native ID, no rotation.
        assertEquals(9, (int) middle.read(9, 7));
        // The receiver's order IDs are 7 and 9. Its second item stood still at tick 3 under
        // native ID 8, which 9 contradicts; rotating the unit by one fits both decisions.
        assertEquals(8, (int) first.read(7, 7));
        assertEquals(10, (int) last.read(8, 7));
        assertEquals(1, resolver.stats().phaseAlignedUnits());
        assertEquals(0, resolver.stats().phaseConflicts());

        var next = admit(resolver, lane, 5, 1);
        var later = item(lane, next, 10, 1);
        resolver.seal(next);
        resolver.advance(8);
        assertEquals(10, later.read(10, 4)); // The next unit is anchored at its own native ID.
    }

    @Test
    void conflictingEarlyReadsKeepNativeIdsForTheIsland() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        var a = admit(resolver, lane, 4, 1);
        var b = admit(resolver, lane, 4, 2);
        var first = item(lane, a, 40, 1);
        var second = item(lane, a, 41, 3);
        append(lane, b, null, 42, OrderIds.BLOCK_TICKS, 2);
        // Both items moved while pending: the first at tick 4 (native 40), the second at tick 3
        // (native 41). Order IDs 40 and 42 would need rotation 0 for the first and 3 for the second.
        assertEquals(0, (4 + (int) first.read(40, 4)) % 4);
        assertEquals(0, (3 + (int) second.read(41, 3)) % 4);
        resolver.seal(a);
        resolver.seal(b);
        resolver.advance(7);
        assertEquals(40, first.read(40, 7));
        assertEquals(41, second.read(41, 7));
        assertEquals(1, resolver.stats().phaseConflicts());
        assertEquals(0, resolver.stats().phaseAlignedUnits());
    }

    @Test
    void anotherUnitsEarlyReadDoesNotRotateThisUnit() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        var a = admit(resolver, lane, 4, 1);
        var b = admit(resolver, lane, 4, 2);
        var c = admit(resolver, lane, 4, 3);
        var first = item(lane, a, 40, 1);
        var second = item(lane, a, 41, 3);
        append(lane, b, null, 42, OrderIds.BLOCK_TICKS, 2);
        var bystander = item(lane, c, 43, 5);
        second.read(41, 3);                      // moved under native 41; order ID 42 needs rotation 3
        resolver.seal(a);
        resolver.seal(b);
        resolver.seal(c);
        resolver.advance(7);
        assertEquals(43, (int) first.read(40, 7));
        assertEquals(45, (int) second.read(41, 7));
        assertEquals(43, (int) bystander.read(43, 7));
        assertEquals(1, resolver.stats().phaseAlignedUnits());
    }

    @Test
    void pendingGateUsesTheNativePhaseThenBothItemsReadRanks() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        var unit = admit(resolver, lane, 4, 1);
        var first = item(lane, unit, 100, 1);
        var second = item(lane, unit, 101, 2);
        long phase = first.read(100, 4);
        assertEquals(ItemOrderPhase.PENDING, phase & ItemOrderPhase.PENDING);
        // Native ID 100 moves on tick 4; a pending read must not suppress that move.
        assertEquals(0, (4 + (int) phase) % 4);
        resolver.seal(unit);
        resolver.advance(7);
        assertEquals(OrderIdResolver.State.RANKED, unit.state());
        for (int tick = 5; tick < 10; tick++) {
            assertEquals(100, first.read(100, tick));
            assertEquals(101, second.read(101, tick));
        }
    }

    @Test
    void itemTickExpiryFailsWholeUnitEvenWhenMainNeverAdvances() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        var unit = admit(resolver, lane, 4, 1);
        var early = item(lane, unit, 0, 1);
        var other = item(lane, unit, 101, 2);
        for (int tick = 1; tick <= OrderIdResolver.MAX_ITEM_PENDING_TICKS; tick++) {
            assertEquals(ItemOrderPhase.PENDING, early.read(0, tick) & ItemOrderPhase.PENDING);
        }
        assertEquals(0, early.read(0, OrderIdResolver.MAX_ITEM_PENDING_TICKS + 1));
        resolver.seal(unit);
        resolver.advance(7);
        assertEquals(OrderIdResolver.State.FAILED, unit.state());
        assertEquals(101, other.read(101, 5));
        assertEquals(2, resolver.stats().dropped());
    }

    @Test
    void fullRingFailsOtherLanesPrefixAndLaterSuffixOfOneUnit() {
        var resolver = new OrderIdResolver(2);
        var receiving = resolver.register(Thread.currentThread());
        var full = resolver.register(Thread.currentThread());
        var unit = admit(resolver, receiving, 4, 1);
        var load = admit(resolver, receiving, 4, 2);
        var first = item(receiving, unit, 101, 0);
        for (int i = 0; i < OrderIdResolver.RING_SIZE; i++) {
            append(full, load, null, 1000 + i, OrderIds.BLOCK_TICKS, i);
        }
        var dropped = item(full, unit, 102, 1);
        var suffix = item(receiving, unit, 103, 2);
        resolver.seal(unit);
        resolver.seal(load);
        resolver.advance(7);
        assertEquals(101, first.read(101, 5));
        assertEquals(102, dropped.read(102, 5));
        assertEquals(103, suffix.read(103, 5));
        assertEquals(3, resolver.stats().dropped());
    }

    @Test
    void admissionRejectionUsesNativePhaseForEntireUnit() {
        var resolver = new OrderIdResolver(1);
        var unit = admit(resolver, null, 4, 1);
        assertEquals(42, new ItemOrderPhase(unit).read(42, 1));
        assertFalse(unit.publishRanks());
    }

    @Test
    void threeUnstaggeredBurstsFitOnOneLane() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        int id = 100;
        ItemOrderPhase last = null;
        for (int tick = 4; tick <= 6; tick++) {
            for (int island = 1; island <= 8; island++) {
                var unit = admit(resolver, lane, tick, island);
                for (int emitter = 0; emitter < 84; emitter++) last = item(lane, unit, id++, emitter);
                resolver.seal(unit);
            }
        }
        resolver.advance(9);
        assertNotNull(last);
        // The last unit starts at native ID 2032 as the eighth record of its slot and ends as
        // the 672nd: equal keys interleave the eight islands emitter by emitter.
        assertEquals(2032 + 671 - 7, last.read(id - 1, 6));
        assertEquals(2016, resolver.stats().records());
        assertEquals(0, resolver.stats().dropped());
    }

    @Test
    void continuedCutKeepsFrozenTailsAndReapsExitedLaneAfterConsumption() throws Exception {
        int fullLanes = OrderIdResolver.MAX_DRAIN / OrderIdResolver.RING_SIZE;
        var resolver = new OrderIdResolver(fullLanes + 1);
        var firstLane = resolver.register(Thread.currentThread());
        var first = admit(resolver, firstLane, 4, 1);
        var last = new ItemOrderPhase(first);
        for (int i = 0; i < fullLanes; i++) {
            var lane = i == 0 ? firstLane : resolver.register(Thread.currentThread());
            var unit = i < 4 ? first : admit(resolver, lane, 5 + i, i);
            int marker = i == 0 || i >= 4 ? 1 : 0;
            for (int j = marker; j < OrderIdResolver.RING_SIZE; j++) {
                append(lane, unit, null, i * OrderIdResolver.RING_SIZE + j, OrderIds.BLOCK_TICKS, j);
            }
            if (i >= 4) resolver.seal(unit);
        }
        Thread producer = Thread.startVirtualThread(() ->
                append(resolver.register(Thread.currentThread()), first, last, 20000, OrderIds.BLOCK_TICKS, 5000));
        producer.join();
        resolver.seal(first);
        resolver.advance(7);
        assertEquals(1, resolver.stats().deferredFrames());
        assertEquals(OrderIdResolver.State.PENDING, first.state());
        var next = admit(resolver, firstLane, 8, 2);
        item(firstLane, next, 20001, 0);
        resolver.seal(next);

        resolver.advance(8);
        assertEquals(OrderIdResolver.State.RANKED, first.state());
        // The omitted allocations retain their width.
        assertEquals(20000, last.read(20000, 5));
        assertEquals(fullLanes, resolver.stats().producers());
        assertEquals(OrderIdResolver.State.PENDING, next.state());
        for (int i = 0; i < 8; i++) resolver.advance(20);
        assertEquals(OrderIdResolver.State.RANKED, next.state());
        assertEquals(0, resolver.stats().dropped());
    }

    private static ItemOrderPhase stageFullSlot(OrderIdResolver resolver, OrderIdResolver.Lane[] lanes, long slot) {
        var unit = admit(resolver, lanes[0], slot, slot);
        ItemOrderPhase last = null;
        for (int i = 0; i < OrderIdResolver.MAX_DRAIN - 1; i++) {
            last = item(lanes[(i + 1) / OrderIdResolver.RING_SIZE], unit, i + 100, i);
        }
        resolver.seal(unit);
        return last;
    }

    @Test
    void capsRankWorkAndReclaimsOldSlotsBeforeDiscardingIntake() {
        int count = OrderIdResolver.MAX_DRAIN / OrderIdResolver.RING_SIZE;
        var resolver = new OrderIdResolver(count);
        var lanes = new OrderIdResolver.Lane[count];
        for (int i = 0; i < count; i++) lanes[i] = resolver.register(Thread.currentThread());
        var first = stageFullSlot(resolver, lanes, 10);
        resolver.advance(10);
        var second = stageFullSlot(resolver, lanes, 11);
        resolver.advance(11);
        assertEquals(OrderIdResolver.MAX_PENDING - 2, resolver.stats().pending());

        var third = admit(resolver, lanes[0], 12, 3);
        var last = item(lanes[0], third, 1_000_000, 1);
        resolver.seal(third);
        resolver.advance(14);
        assertEquals(OrderIdResolver.MAX_DRAIN - 1, resolver.rankedLastAdvance());
        int lastStaged = OrderIdResolver.MAX_DRAIN - 2 + 100; // Native ID of a full slot's last item.
        assertEquals(lastStaged, first.read(0, 5));
        assertEquals(ItemOrderPhase.PENDING, second.read(0, 5) & ItemOrderPhase.PENDING);

        resolver.advance(15);
        assertEquals(OrderIdResolver.MAX_DRAIN - 1, resolver.rankedLastAdvance());
        assertEquals(lastStaged, second.read(0, 5));
        assertEquals(ItemOrderPhase.PENDING, last.read(0, 5) & ItemOrderPhase.PENDING);
        resolver.advance(15);
        assertEquals(1_000_000, last.read(0, 5));
        assertEquals(0, resolver.stats().dropped());
    }

    @Test
    void oversizedSlotFailsTheFillingIslandWholeAndRanksItsPeer() {
        int count = OrderIdResolver.MAX_DRAIN / OrderIdResolver.RING_SIZE;
        var resolver = new OrderIdResolver(count + 1);
        var lanes = new OrderIdResolver.Lane[count];
        for (int i = 0; i < count; i++) lanes[i] = resolver.register(Thread.currentThread());
        var prefix = stageFullSlot(resolver, lanes, 10);
        var tail = resolver.register(Thread.currentThread());
        var late = admit(resolver, tail, 10, 100);
        item(tail, late, 50000, 10);
        resolver.seal(late);
        resolver.advance(13);
        resolver.advance(13);
        // The island that filled the slot fails whole (no accepted prefix ranks); its peer ranks.
        assertEquals(1, resolver.rankedLastAdvance());
        assertEquals(1234, prefix.read(1234, 5));
        assertEquals(OrderIdResolver.MAX_DRAIN - 1, resolver.stats().dropped());
    }

    @Test
    void rejectsWholeNewestSlotAndDoesNotReopenItWhenAnotherUnitArrives() {
        int count = OrderIdResolver.MAX_DRAIN / OrderIdResolver.RING_SIZE;
        var resolver = new OrderIdResolver(count);
        var lanes = new OrderIdResolver.Lane[count];
        for (int i = 0; i < count; i++) lanes[i] = resolver.register(Thread.currentThread());
        var first = stageFullSlot(resolver, lanes, 10);
        resolver.advance(9);
        stageFullSlot(resolver, lanes, 11);
        resolver.advance(9);
        var newest = admit(resolver, lanes[0], 12, 12);
        var discarded = item(lanes[0], newest, 90, 1);
        resolver.advance(9);

        assertEquals(ItemOrderPhase.PENDING, first.read(9, 2) & ItemOrderPhase.PENDING);
        assertEquals(90, discarded.read(90, 2));
        assertEquals(1, resolver.stats().dropped());

        var newcomer = admit(resolver, lanes[0], 12, 13);
        var other = item(lanes[0], newcomer, 91, 1);
        resolver.seal(newcomer);
        for (int i = 0; i < 4; i++) resolver.advance(15);
        assertEquals(91, other.read(91, 2));
        assertEquals(OrderIdResolver.State.FAILED, newcomer.state());
        assertEquals(2, resolver.stats().dropped());
    }

    @Test
    void aRejectedProducerRetriesAfterADeadLaneIsReaped() throws Exception {
        var resolver = new OrderIdResolver(1);
        Thread thread = Thread.startVirtualThread(() -> resolver.register(Thread.currentThread()));
        thread.join();
        var producer = new OrderIds.Producer();
        assertNull(producer.get(resolver));
        assertNull(producer.get(resolver));
        assertEquals(1, resolver.stats().rejectedProducers());
        resolver.advance(5);
        assertNotNull(producer.get(resolver));
    }

    @Test
    void unloadAndStopFailPendingReceiptsButKeepCommittedRanks() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        var sealed = admit(resolver, lane, 4, 1);
        var ranked = item(lane, sealed, 91, 0);
        resolver.seal(sealed);
        resolver.advance(7);
        var behind = admit(resolver, lane, 8, 1);
        var unloaded = item(lane, behind, 92, 0);
        resolver.closeLevel(behind.level);
        assertEquals(92, unloaded.read(92, 1));
        var next = admit(resolver, lane, 8, 2);
        var stopped = item(lane, next, 93, 0);
        resolver.stop();
        assertEquals(OrderIdResolver.State.RANKED, sealed.state());
        assertEquals(91, ranked.read(91, 1));
        assertEquals(93, stopped.read(93, 1));
        assertEquals(0, resolver.stats().producers());
        assertNull(resolver.register(Thread.currentThread()));
    }

    @Test
    void untaggedReloadsUseNativeOrderBeforeTaggedPeersOfTheSamePriority() {
        var unpackedEarly = new OrderIdResolver.Key(1, 2, false, -10);
        var unpackedLate = new OrderIdResolver.Key(1, 2, false, -9);
        var tagged = new OrderIdResolver.Key(1, 2, true, 0);
        assertTrue(unpackedEarly.compareTo(unpackedLate) < 0);
        assertTrue(unpackedLate.compareTo(tagged) < 0);
        assertTrue(tagged.compareTo(new OrderIdResolver.Key(1, 3, false, Long.MIN_VALUE)) < 0);
    }
}
