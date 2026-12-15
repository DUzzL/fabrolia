package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TickOrderKeyTest {
    @Test
    void fullRoundsAndFullSequencesRemainDistinct() {
        long prefix = TickOrderKey.prefix(10, OrderIds.BLOCK_ENTITIES, 0, 0);
        var round3 = new TickOrderKey.Stamp(prefix, 3, 70_000);
        var round4 = new TickOrderKey.Stamp(prefix, 4, 1);
        var later = new TickOrderKey.Stamp(prefix, 3, 135_536);
        var successor = new TickOrderKey.Stamp(prefix, 5, 0);
        assertTrue(round3.compareTo(later) < 0);
        assertTrue(later.compareTo(round4) < 0);
        assertTrue(round4.compareTo(successor) < 0);
    }

    @Test
    void earlierSchedulerSourcePrecedesSequenceWithinOnePrefix() {
        long prefix = TickOrderKey.prefix(10, OrderIds.BLOCK_ENTITIES, 0, 0);
        var earlier = new TickOrderKey.Tag(new TickOrderKey.Stamp(prefix, 1, 70_000), null, 7);
        var later = new TickOrderKey.Tag(new TickOrderKey.Stamp(prefix, 1, 1), null, 8);
        assertTrue(earlier.compareTo(later) < 0);
    }

    @Test
    void blockEventDepthBreaksTiesBetweenParentsOnDifferentIslands() {
        long prefix = TickOrderKey.prefix(10, OrderIds.BLOCK_TICKS, 1, 0);
        var shallower = new TickOrderKey.Stamp(prefix, 0, 12, 1, 8);
        var deeper = new TickOrderKey.Stamp(prefix, 0, 1, 2, 8);
        var child = new TickOrderKey.Stamp(prefix, 0, 0);

        assertTrue(new TickOrderKey.Tag(child, shallower, 20)
                .compareTo(new TickOrderKey.Tag(child, deeper, 10)) < 0);
        assertTrue(deeper.hasRecentBlockEvent(8 + TickOrderKey.MAX_AGE));
        assertFalse(deeper.hasRecentBlockEvent(9 + TickOrderKey.MAX_AGE));
    }

    @Test
    void lowerPhaseWithinARoundKeepsItsMonotoneSchedulingPrefixAndParentOrder() {
        long higher = TickOrderKey.prefix(10, OrderIds.BLOCK_TICKS, 3, 0);
        long lower = TickOrderKey.prefix(10, OrderIds.BLOCK_TICKS, 1, 0);
        var sequence = new TickOrderKey.Sequence();
        var first = sequence.next(new TickOrderKey.Stamp(higher, 1, 0));
        var second = sequence.next(new TickOrderKey.Stamp(lower, 1, 0));
        assertEquals(higher, second.prefix());
        assertTrue(first.compareTo(second) < 0);
        var child = new TickOrderKey.Stamp(higher, 1, 0);
        assertTrue(new TickOrderKey.Tag(child, first, 3).compareTo(new TickOrderKey.Tag(child, second, 2)) < 0);
        for (int i = 0; i < 65_536; i++) second = sequence.next(first);
        assertEquals(65_537, second.sequence());
    }

    @Test
    void slotAgePhaseAndPriorityAreStillEncoded() {
        long prefix = TickOrderKey.prefix(11, OrderIds.BLOCK_TICKS, 1, 0);
        var tag = new TickOrderKey.Tag(new TickOrderKey.Stamp(prefix, 0, 0), null, 0);
        assertEquals(11, TickOrderKey.slot(prefix));
        assertEquals(3, TickOrderKey.age(14, tag));
        assertEquals(TickOrderKey.MAX_AGE, TickOrderKey.age(200, tag));
        assertEquals(TickOrderKey.MAX_AGE, TickOrderKey.age(14, null));
        assertTrue(prefix < TickOrderKey.prefix(11, OrderIds.BLOCK_TICKS, 2, 20));
        assertTrue(prefix < TickOrderKey.prefix(11, OrderIds.FLUID_TICKS, 0, 10));
        assertTrue(TickOrderKey.prefix(10, OrderIds.TAIL, 6, 0) < prefix);
        assertTrue(TickOrderKey.prefix(11, OrderIds.BLOCK_TICKS, 1, 20) < prefix);
    }
}
