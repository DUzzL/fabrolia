package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;
import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.*;

/** Reproductions of the third review's findings that use only the reviewed API. */
class OrderIdFix3Test {
    private static OrderIdResolver.Unit admit(OrderIdResolver resolver, OrderIdResolver.Lane lane,
                                               long slot, long island) {
        var unit = new OrderIdResolver.Unit(slot, 0, island, 0, resolver.levelToken());
        resolver.admit(lane, unit);
        return unit;
    }

    private static ItemOrderPhase item(OrderIdResolver.Lane lane, OrderIdResolver.Unit unit, int id, int phase,
                                       long order) {
        var item = new ItemOrderPhase(unit);
        lane.append(new OrderIdResolver.Record(unit, item, id, new OrderIdResolver.Key(phase, 0, true, order), null));
        return item;
    }

    private static OrderIdResolver.Record record(OrderIdResolver.Lane lane, OrderIdResolver.Unit unit, int id,
                                                 int phase, long order) {
        var record = new OrderIdResolver.Record(unit, new ItemOrderPhase(unit), id,
                new OrderIdResolver.Key(phase, 0, true, order), null);
        lane.append(record);
        return record;
    }

    // D1: a unit that already failed must not hold its slot open.
    @Test
    void failedUnitDoesNotHoldItsSlotOpen() {
        var resolver = new OrderIdResolver(2);
        var a = resolver.register(Thread.currentThread());
        var b = resolver.register(Thread.currentThread());
        var failed = admit(resolver, b, 10, 3);
        failed.fail();
        var receiver = admit(resolver, a, 10, 1);
        var first = item(a, receiver, 100, OrderIds.BLOCK_TICKS, 1);
        resolver.seal(receiver);
        resolver.advance(10 + OrderIdResolver.ADMISSION_DELAY);
        assertEquals(OrderIdResolver.State.RANKED, receiver.state());
        assertEquals(100, first.read(100, 4));
        assertEquals(0, resolver.stats().forcedCloses());
        assertEquals(0, resolver.stats().expiredGroups());
    }

    // D1: a later closed slot ranks whole when none of its islands has an unranked earlier unit.
    @Test
    void laterSlotRanksWhileAnUnrelatedIslandHoldsAnEarlierSlot() {
        var resolver = new OrderIdResolver(2);
        var a = resolver.register(Thread.currentThread());
        var b = resolver.register(Thread.currentThread());
        var slow = admit(resolver, b, 10, 3);
        var other = admit(resolver, a, 11, 4);
        var otherItem = record(a, other, 200, OrderIds.BLOCK_TICKS, 1);
        resolver.seal(other);
        resolver.advance(11 + OrderIdResolver.ADMISSION_DELAY);
        assertEquals(OrderIdResolver.State.PENDING, slow.state());
        assertEquals(OrderIdResolver.State.RANKED, other.state());
        assertEquals(200, otherItem.item.read(200, 4));

        var slowItem = record(b, slow, 199, OrderIds.BLOCK_TICKS, 1);
        resolver.seal(slow);
        resolver.advance(12 + OrderIdResolver.ADMISSION_DELAY);
        assertEquals(OrderIdResolver.State.RANKED, slow.state());
        assertTrue(slowItem.rank < otherItem.rank);
        assertEquals(199, slowItem.item.read(199, 4));
    }

    // FIX5: a later slot no longer waits for an island's open slot. Order IDs are anchored per
    // unit, so ranking slot 11 before slot 10 changes nothing in either.
    @Test
    void laterSlotSharingAnIslandWithTheWaitingSlotRanksWithoutIt() {
        var resolver = new OrderIdResolver(2);
        var a = resolver.register(Thread.currentThread());
        var b = resolver.register(Thread.currentThread());
        var slow = admit(resolver, b, 10, 3);
        var first = admit(resolver, a, 10, 1);
        item(a, first, 100, OrderIds.BLOCK_TICKS, 1);
        resolver.seal(first);
        var second = admit(resolver, a, 11, 1);
        var peer = admit(resolver, a, 11, 5);
        var peerItem = item(a, peer, 101, OrderIds.BLOCK_TICKS, 1);
        resolver.seal(second);
        resolver.seal(peer);
        resolver.advance(11 + OrderIdResolver.ADMISSION_DELAY);
        assertEquals(OrderIdResolver.State.RANKED, peer.state());
        assertEquals(OrderIdResolver.State.RANKED, second.state());
        assertEquals(OrderIdResolver.State.PENDING, first.state());
        resolver.seal(slow);
        resolver.advance(12 + OrderIdResolver.ADMISSION_DELAY);
        assertEquals(OrderIdResolver.State.RANKED, first.state());
        assertEquals(101, peerItem.read(101, 4));
    }

    // D2: a pending item must not skip a move that its native ID would make.
    @Test
    void pendingReadUsesTheNativePhase() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        var unit = admit(resolver, lane, 4, 1);
        var receipt = item(lane, unit, 101, OrderIds.BLOCK_TICKS, 1);
        for (int tick = 1; tick <= OrderIdResolver.MAX_ITEM_PENDING_TICKS; tick++) {
            long phase = receipt.read(101, tick);
            assertEquals(ItemOrderPhase.PENDING, phase & ItemOrderPhase.PENDING);
            assertEquals(101, (int) phase, "tick " + tick);
        }
    }

    // D4: a multi-slot jump must leave the current epoch with a sample.
    @Test
    void publishAfterAMultiSlotJumpFillsTheCurrentEpoch() {
        var clock = new DetectorOrderClock();
        var before = new DetectorOrderClock.Sample(18_000, 180f, 11);
        var after = new DetectorOrderClock.Sample(6_000, 0f, 0);
        clock.publish(17, 17, 17, before);
        assertSame(before, clock.sample(0));
        clock.publish(58, 58, 58, after); // Paused or stalled from slot 17 to 58.
        assertSame(before, clock.sample(2));
        assertSame(after, clock.sample(3));
    }

    // D6: a second unit of the same island and G keeps its own phase key.
    @Test
    void repeatedSlotDoesNotStampTheFirstUnitsPhaseOnTheSecond() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        var level = resolver.levelToken();
        var x0 = new OrderIdResolver.Unit(10, 0, 1, 0, level);
        var x1 = new OrderIdResolver.Unit(10, 0, 1, 1, level);
        var y = new OrderIdResolver.Unit(10, 0, 2, 0, level);
        resolver.admit(lane, x0);
        resolver.admit(lane, x1);
        resolver.admit(lane, y);
        var x0Item = record(lane, x0, 50, OrderIds.BLOCK_ENTITIES, 0);
        var x1Item = record(lane, x1, 52, OrderIds.BLOCK_TICKS, 0);
        var yItem = record(lane, y, 51, OrderIds.TAIL, 0);
        resolver.seal(x0);
        resolver.seal(x1);
        resolver.seal(y);
        resolver.advance(13);
        // The first round of G (x0, y) ranks before the island's second unit in G.
        assertEquals(1, x0Item.rank % OrderIdResolver.MAX_DRAIN);
        assertEquals(2, yItem.rank % OrderIdResolver.MAX_DRAIN);
        assertEquals(3, x1Item.rank % OrderIdResolver.MAX_DRAIN);
        assertEquals(52, x1Item.item.read(52, 4));
    }

    // D7: one island filling a slot must not fail the other islands of that slot.
    @Test
    void overflowFailsOnlyTheHeaviestIslandNotItsSlotPeers() {
        int lanes = OrderIdResolver.MAX_DRAIN / OrderIdResolver.RING_SIZE + 1;
        var resolver = new OrderIdResolver(lanes);
        var lane = new OrderIdResolver.Lane[lanes];
        for (int i = 0; i < lanes; i++) lane[i] = resolver.register(Thread.currentThread());
        var quiet = admit(resolver, lane[0], 10, 2);
        var quietItem = item(lane[0], quiet, 5, OrderIds.BLOCK_TICKS, 0);
        var noisy = admit(resolver, lane[0], 10, 1);
        ItemOrderPhase noisyItem = null;
        for (int i = 1; i < lanes; i++) {
            for (int j = 0; j < OrderIdResolver.RING_SIZE; j++) {
                noisyItem = item(lane[i], noisy, 1000 + i * OrderIdResolver.RING_SIZE + j, OrderIds.ENTITIES, j);
            }
        }
        resolver.seal(quiet);
        resolver.seal(noisy);
        resolver.advance(13);
        resolver.advance(13);
        assertEquals(OrderIdResolver.State.RANKED, quiet.state());
        assertEquals(5, quietItem.read(5, 4));
        assertEquals(OrderIdResolver.State.FAILED, noisy.state());
        assertEquals(77, noisyItem.read(77, 4));
    }

    // D8: the HEAD expiry must also fire when tick 9 itself was not run.
    @Test
    void headExpiryUsesAtLeastTheExpiryTick() throws Exception {
        String mixin = TestSources.commonSourceWithFallback("mixin/orderid/ItemOrderMixin.java");
        assertTrue(mixin.contains("tickCount >= ItemOrderPhase.EXPIRY_TICK"));
        assertFalse(mixin.contains("tickCount == ItemOrderPhase.EXPIRY_TICK"));
    }

    // D9: the sun snapshot answers only the sun angle; a rejected record gets no receipt.
    @Test
    void sunSnapshotChecksTheAttributeAndRejectedRecordsGetNoReceipt() throws Exception {
        String mixin = TestSources.commonSourceWithFallback("mixin/orderid/DaylightOrderMixin.java");
        assertTrue(mixin.contains("attribute != EnvironmentAttributes.SUN_ANGLE"));
        String ids = TestSources.commonSourceWithFallback("regions/OrderIds.java");
        String record = ids.substring(ids.indexOf("public static void record("),
                ids.indexOf("public static int movementOrderId("));
        assertTrue(record.indexOf("new ItemOrderPhase(") > record.indexOf("!lane.hasRoom()"));
    }

    // Both gates leave the first tick of a placed or loaded detector to DetectorOrderClock.due.
    @Test
    void bothDetectorGatesAskWhetherTheTickOpensAnEpoch() throws Exception {
        String order = TestSources.commonSourceWithFallback("mixin/orderid/DaylightOrderMixin.java");
        assertTrue(order.contains("OrderIds.detectorDue((ServerLevel) level, holder.fabrolia$lastDetectorEpoch(), epoch)"));
        String ids = TestSources.commonSourceWithFallback("regions/OrderIds.java");
        assertTrue(ids.contains("detector.dueInUnit(last, epoch, detectorSlot(island),"));
        String clock = TestSources.commonSourceWithFallback("regions/DetectorOrderClock.java");
        assertTrue(clock.contains("boolean opens = opensEpoch(slot);"));
        String wall = TestSources.commonSourceWithFallback("mixin/world/DaylightDetectorBlockMixin.java");
        assertTrue(wall.contains("holder.fabrolia$lastDetectorEpoch(), epoch, Math.floorMod(wall, 20L) == 0)"));
    }

    // D3: a HOLD retry must not reuse a failed unit.
    @Test
    void holdRetryReplacesAFailedUnit() throws Exception {
        String ids = TestSources.commonSourceWithFallback("regions/OrderIds.java");
        String begin = ids.substring(ids.indexOf("public static void beginIslandUnit("),
                ids.indexOf("public static void endIslandBody("));
        assertFalse(begin.contains("if (state.unit == null) {"));
        assertTrue(begin.contains("if (!retainedOnRetry(state.unit)) {"));
    }

    // D5: the deadline must use the tick period that advanced nextTickTimeNanos.
    @Test
    void wallTickUsesTheRateReadBeforeQueuedPackets() throws Exception {
        String mixin = TestSources.commonSourceWithFallback("mixin/orderid/ServerOrderMixin.java");
        assertTrue(mixin.contains("@Inject(method = \"processPacketsAndTick\", at = @At(\"HEAD\"))"));
        String ids = TestSources.commonSourceWithFallback("regions/OrderIds.java");
        String begin = ids.substring(ids.indexOf("public void beginWallTick("), ids.indexOf("public void finishWallTick("));
        assertFalse(begin.contains("tickRateManager().nanosecondsPerTick()"));
    }
}
