package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class OrderIdReview5Test {
    private static final OrderIdResolver.Key KEY = new OrderIdResolver.Key(1, 0, false, 0);

    @Test
    void aNativeGapPreservesTheOnlyIslandsSecondItemsMovement() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        var unit = new OrderIdResolver.Unit(10, 0, 1, 8, resolver.levelToken());
        resolver.admit(lane, unit);
        var first = new ItemOrderPhase(unit);
        var second = new ItemOrderPhase(unit);
        // Submit R2 first to exercise native chronology as well as native-gap preservation.
        lane.append(new OrderIdResolver.Record(unit, second, 102, KEY, null));
        lane.append(new OrderIdResolver.Record(unit, first, 100, KEY, null));
        resolver.seal(unit);
        resolver.advance(13);
        int effectiveFirst = (int) first.read(100, 6);
        int effectiveSecond = (int) second.read(102, 6);
        int baseGate = (6 + 102) % 4;
        int fixGate = (6 + effectiveSecond) % 4;
        System.out.printf("native=100,102 effective=%d,%d age=6 base_remainder=%d fix_remainder=%d%n",
                effectiveFirst, effectiveSecond, baseGate, fixGate);
        assertEquals(100, effectiveFirst);
        assertEquals(102, effectiveSecond);
        assertEquals(0, baseGate);
        assertEquals(baseGate, fixGate);
    }

    @Test
    void aFullSlotRanksDespiteAnEarlierOpenSlot() {
        var resolver = new OrderIdResolver(9);
        var token = resolver.levelToken();
        var markerLane = resolver.register(Thread.currentThread());
        var open = new OrderIdResolver.Unit(10, 0, 1, 4, token);
        var healthy = new OrderIdResolver.Unit(11, 0, 2, 5, token);
        resolver.admit(markerLane, open);
        resolver.admit(markerLane, healthy);
        for (int i = 0; i < OrderIdResolver.MAX_DRAIN - 1; i++) {
            // Reserve two cells in the marker lane; its marker and the open unit share it.
            int index = i + 2;
            if (index % OrderIdResolver.RING_SIZE == 0) markerLane = resolver.register(Thread.currentThread());
            markerLane.append(new OrderIdResolver.Record(healthy, null, 100 + i, KEY, null));
        }
        resolver.seal(healthy);
        for (int wall : new int[]{14, 15, 16, 20, 100}) {
            resolver.advance(wall);
            var stats = resolver.stats();
            System.out.printf("wall=%d cut=%d open=%s next=%s pending=%d deferred=%d forced=%d%n",
                    wall, resolver.cut(), open.state(), healthy.state(), stats.pending(),
                    stats.deferredFrames(), stats.forcedCloses());
        }
        assertEquals(OrderIdResolver.State.RANKED, healthy.state());
        resolver.seal(open);
        resolver.advance(101);
        assertEquals(0, resolver.stats().pending());
    }

    @Test
    void detectorRefreshUsesTheChangedInputAtTheNextBoundary() {
        var detector = new DetectorOrderClock();
        var old = new DetectorOrderClock.Sample(18000, 3f, 11);
        var changed = new DetectorOrderClock.Sample(6000, 0f, 0);
        detector.publish(10, 10, 10, old);
        for (int slot = 11; slot <= 40; slot++) {
            detector.publish(slot, slot, slot, changed);
            if (slot == 19 || slot == 20 || slot == 39 || slot == 40) {
                System.out.printf("wall=%d epoch=%d detectorDay=%d liveDay=%d%n", slot,
                        DetectorOrderClock.epoch(slot), detector.sample(DetectorOrderClock.epoch(slot)).dayTime(),
                        changed.dayTime());
            }
        }
        assertEquals(changed, detector.sample(1));
        assertEquals(changed, detector.sample(2));
    }
}
