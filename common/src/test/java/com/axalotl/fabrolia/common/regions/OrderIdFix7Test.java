package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The producer's round stamp across topology cuts (FIX7, L1 of review 6). */
class OrderIdFix7Test {
    private final OrderIdResolver resolver = new OrderIdResolver(1);
    private final OrderIdResolver.LevelToken level = resolver.levelToken();

    /** Admits a unit the way OrderIds.admitIsland stamps it once the slot is chosen. */
    private OrderIdResolver.Unit admit(OrderIds.IslandState state, long island, long slot) {
        var unit = new OrderIdResolver.Unit(slot, 0, island, 0, level);
        unit.repeat = state.nextRound(slot);
        state.admitted(unit);
        return unit;
    }

    @Test
    void aSplitFragmentTakesRoundZeroAfterTheCutSlotAndFollowsItsPredecessorInIt() {
        var prior = new OrderIds.IslandState();
        var fragment = new OrderIds.IslandState();
        var last = admit(prior, 1, 10);
        assertEquals(0, last.repeat);
        OrderIds.cutTopology(resolver, prior, new OrderIds.IslandState[] {fragment}, false);
        assertNotEquals(Long.MAX_VALUE, last.sealedCut, "the cut seals the old shape's retained unit");
        assertEquals(10, fragment.floor());
        assertEquals(1, fragment.nextRound(10), "in the cut slot: after the predecessor's round");
        assertEquals(0, fragment.nextRound(11), "later: an established island's first round");
        assertEquals(1, prior.nextRound(10));
        assertEquals(0, prior.nextRound(11));
    }

    @Test
    void aMergeSurvivorFollowsEveryRoundItsPredecessorsUsedInTheCutSlot() {
        var survivor = new OrderIds.IslandState();
        var busy = new OrderIds.IslandState();
        var behind = new OrderIds.IslandState();
        admit(survivor, 1, 9);
        admit(busy, 2, 10);
        var busySecond = admit(busy, 2, 10);
        assertEquals(1, busySecond.repeat);
        admit(behind, 3, 8);
        OrderIds.cutTopology(resolver, survivor, new OrderIds.IslandState[] {busy, null, behind}, true);
        assertNotEquals(Long.MAX_VALUE, busySecond.sealedCut);
        assertEquals(10, survivor.floor());
        assertEquals(2, survivor.nextRound(10));
        assertEquals(0, survivor.nextRound(11));
    }

    @Test
    void aSecondCutBeforeTheSuccessorRanKeepsTheEarlierCutsRounds() {
        var prior = new OrderIds.IslandState();
        var fragment = new OrderIds.IslandState();
        var neighbour = new OrderIds.IslandState();
        admit(prior, 1, 10);
        OrderIds.cutTopology(resolver, prior, new OrderIds.IslandState[] {fragment}, false);
        admit(neighbour, 4, 10);
        admit(neighbour, 4, 10);
        admit(neighbour, 4, 10);
        OrderIds.cutTopology(resolver, fragment, new OrderIds.IslandState[] {neighbour}, true);
        assertEquals(3, fragment.nextRound(10));
        var unit = admit(fragment, 2, 10);
        assertEquals(3, unit.repeat);
        assertEquals(4, fragment.nextRound(10), "a further unit in the cut slot repeats from its own round");
    }

    @Test
    void aFreshIslandStartsInRoundZero() {
        var born = new OrderIds.IslandState();
        assertEquals(-1, born.floor());
        assertEquals(0, born.nextRound(0));
        assertEquals(0, born.nextRound(7));
        var fragmentOfFresh = new OrderIds.IslandState();
        OrderIds.cutTopology(resolver, born, new OrderIds.IslandState[] {fragmentOfFresh}, false);
        assertEquals(0, fragmentOfFresh.nextRound(0));
    }

    @Test
    void splittingTwiceDoesNotReopenThePreviousDetectorBoundary() {
        var clock = new DetectorOrderClock();
        clock.publishGameTick(1000, new DetectorOrderClock.Sample(6000, 0f, 0));
        var source = new OrderIds.IslandState();
        var child = new OrderIds.IslandState();
        var nested = new OrderIds.IslandState();
        source.lastCompletedUnitTick = 1080;
        OrderIds.cutTopology(resolver, source, new OrderIds.IslandState[] {child}, false);
        OrderIds.cutTopology(resolver, child, new OrderIds.IslandState[] {nested}, false);
        for (var owner : new OrderIds.IslandState[] {source, child, nested}) {
            assertEquals(1080, owner.lastCompletedUnitTick);
            assertFalse(clock.dueInUnit(DetectorOrderClock.memo(53), 54, 1081, owner.lastCompletedUnitTick));
            assertTrue(clock.dueInUnit(DetectorOrderClock.memo(53), 55, 1100, owner.lastCompletedUnitTick));
        }
    }

    @Test
    void mergeUsesOnlyTheSurvivorsClockForDetectorCatchUp() {
        var clock = new DetectorOrderClock();
        clock.publishGameTick(1000, new DetectorOrderClock.Sample(6000, 0f, 0));
        for (long tick : new long[] {1079, 1080, Long.MIN_VALUE}) {
            var survivor = new OrderIds.IslandState();
            var donor = new OrderIds.IslandState();
            survivor.lastCompletedUnitTick = tick;
            donor.lastCompletedUnitTick = tick == 1080 ? 1079 : 1080;
            OrderIds.cutTopology(resolver, survivor, new OrderIds.IslandState[] {donor}, true);
            assertEquals(tick, survivor.lastCompletedUnitTick);
            assertEquals(tick != 1080,
                    clock.dueInUnit(DetectorOrderClock.memo(53), 54, 1081, survivor.lastCompletedUnitTick));
        }
    }
}
