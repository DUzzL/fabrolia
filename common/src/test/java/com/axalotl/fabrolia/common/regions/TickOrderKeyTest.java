package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TickOrderKeyTest {
    private static TickOrderKey.Tag step(TickOrderKey.Tag from, long slot, int phase, int wave, long sequence) {
        long key = TickOrderKey.prefix(slot, phase, 0, TickOrderKey.age(slot, from));
        return TickOrderKey.Tag.create(key, 0, sequence, wave, from, Long.MAX_VALUE);
    }

    @Test
    void pistonOrderSurvivesLongHopsAndAnotherDrainSupersedesIt() {
        var first = step(null, 0, OrderIds.BLOCK_EVENTS, 0, 0);
        var second = step(null, 0, OrderIds.BLOCK_EVENTS, 2, 1);
        var a = step(first, 2, OrderIds.BLOCK_TICKS, 0, 1);
        var b = step(second, 2, OrderIds.BLOCK_TICKS, 0, 0);
        for (long slot : new long[]{127, 128, 130, 1000, 1L << 32}) {
            assertTrue(step(a, slot, OrderIds.BLOCK_TICKS, 0, 1)
                    .compareTo(step(b, slot, OrderIds.BLOCK_TICKS, 0, 0)) < 0);
        }
        var later = step(a, 10, OrderIds.BLOCK_EVENTS, 3, 0);
        var earlier = step(b, 10, OrderIds.BLOCK_EVENTS, 1, 1);
        assertTrue(step(earlier, 12, OrderIds.BLOCK_TICKS, 0, 1)
                .compareTo(step(later, 12, OrderIds.BLOCK_TICKS, 0, 0)) < 0);
    }

    @Test
    void aNewerParentTakesPrecedenceOverAnOlderEventAndMixedTiesAreTransitive() {
        var old = step(null, 0, OrderIds.BLOCK_EVENTS, 3, 0);
        var recent = step(null, 4, OrderIds.BLOCK_EVENTS, 0, 1);
        var earlier = step(recent, 8, OrderIds.BLOCK_TICKS, 0, 0);
        var later = step(old, 10, OrderIds.BLOCK_TICKS, 0, 1);
        assertTrue(step(earlier, 400, OrderIds.BLOCK_TICKS, 0, 0)
                .compareTo(step(later, 400, OrderIds.BLOCK_TICKS, 0, 1)) < 0);

        long prefix = TickOrderKey.prefix(300, OrderIds.BLOCK_TICKS, 0, 127);
        long next = TickOrderKey.prefix(302, OrderIds.BLOCK_TICKS, 0, 2);
        var rank = java.util.stream.Stream.of(recent, old, null)
                .map(p -> TickOrderKey.Tag.create(prefix, 0, 0, 0, p, Long.MAX_VALUE))
                .map(p -> TickOrderKey.Tag.create(next, 0, 0, 0, p, Long.MAX_VALUE)).toList();
        assertTrue(rank.get(1).compareTo(rank.get(0)) < 0);
        assertTrue(rank.get(0).compareTo(rank.get(2)) < 0);
        assertTrue(rank.get(1).compareTo(rank.get(2)) < 0);
    }

    @Test
    void unrelatedChainsKeepTheParentOrderRatherThanTheirOldestAncestor() {
        var a = step(null, 2, OrderIds.BLOCK_ENTITIES, 0, 0);
        var b = step(null, 0, OrderIds.BLOCK_ENTITIES, 0, 1);
        a = step(a, 4, OrderIds.BLOCK_TICKS, 0, 0);
        b = step(b, 6, OrderIds.BLOCK_TICKS, 0, 1);
        for (long slot : new long[]{10, 12, 14}) {
            a = step(a, slot, OrderIds.BLOCK_TICKS, 0, 0);
            b = step(b, slot, OrderIds.BLOCK_TICKS, 0, 1);
        }
        assertTrue(a.compareTo(b) < 0);
    }

    @Test
    void scheduledBlockPrecedesAnEventInTheSameSlotAfterTheClocksConverge() {
        var a = step(null, 0, OrderIds.BLOCK_EVENTS, 0, 1);
        a = step(a, 1, OrderIds.BLOCK_TICKS, 0, 1);
        var b = step(null, 1, OrderIds.BLOCK_EVENTS, 0, 0);
        for (int slot = 3; slot <= 259; slot += 2) {
            a = step(a, slot, OrderIds.BLOCK_TICKS, 0, 1);
            b = step(b, slot, OrderIds.BLOCK_TICKS, 0, 0);
            assertTrue(a.compareTo(b) < 0);
        }
    }

    @Test
    void aMoreRecentChangeOutranksAnOlderOneOnEitherSideOfTheSteadyPriority() {
        var earlyRecent = repeating(2, 16);
        var earlyOld = repeating(2, 6);
        var steady = repeating(3, 6);
        var lateOld = repeating(4, 6);
        var lateRecent = repeating(4, 16);
        var ordered = java.util.List.of(earlyRecent, earlyOld, steady, lateOld, lateRecent);
        for (int i = 0; i < ordered.size(); i++) {
            for (int j = 0; j < ordered.size(); j++) {
                assertEquals(Integer.compare(i, j), Integer.signum(ordered.get(i).compareTo(ordered.get(j))));
            }
        }
    }

    private static TickOrderKey.Tag repeating(int priority, int changedAt) {
        var tag = step(null, 0, OrderIds.BLOCK_EVENTS, 0, 0);
        for (int slot = 2; slot <= 260; slot += 2) {
            long key = TickOrderKey.prefix(slot, OrderIds.BLOCK_TICKS, slot == changedAt ? priority : 3, 2);
            tag = TickOrderKey.Tag.create(key, 0, 0, 0, tag, Long.MAX_VALUE);
        }
        return tag;
    }

    @Test
    void fullRoundsAndFullSequencesRemainDistinct() {
        long prefix = TickOrderKey.prefix(10, OrderIds.BLOCK_ENTITIES, 0, 0);
        var round3 = TickOrderKey.Tag.create(prefix, 3, 70_000, 0, null, 0);
        var round4 = TickOrderKey.Tag.create(prefix, 4, 1, 0, null, 0);
        var later = TickOrderKey.Tag.create(prefix, 3, 135_536, 0, null, 0);
        var successor = TickOrderKey.Tag.create(prefix, 5, 0, 0, null, 0);
        assertTrue(round3.compareTo(later) < 0);
        assertTrue(later.compareTo(round4) < 0);
        assertTrue(round4.compareTo(successor) < 0);
    }

    @Test
    void earlierSchedulerSourcePrecedesSequenceWithinOnePrefix() {
        long prefix = TickOrderKey.prefix(10, OrderIds.BLOCK_ENTITIES, 0, 0);
        var earlier = TickOrderKey.Tag.create(prefix, 1, 70_000, 0, null, 7);
        var later = TickOrderKey.Tag.create(prefix, 1, 1, 0, null, 8);
        assertTrue(earlier.compareTo(later) < 0);
    }

    @Test
    void lowerPhaseWithinARoundKeepsItsMonotoneSchedulingPrefixAndParentOrder() {
        long higher = TickOrderKey.prefix(10, OrderIds.BLOCK_TICKS, 3, 0);
        long lower = TickOrderKey.prefix(10, OrderIds.BLOCK_TICKS, 1, 0);
        var sequence = new TickOrderKey.Sequence();
        var first = sequence.next(higher, 1, 0, null, 0);
        var second = sequence.next(lower, 1, 0, null, 0);
        assertEquals(higher, second.prefix());
        assertTrue(first.compareTo(second) < 0);
        assertTrue(TickOrderKey.Tag.create(higher, 1, 0, 0, first, 3)
                .compareTo(TickOrderKey.Tag.create(higher, 1, 0, 0, second, 2)) < 0);
        for (int i = 0; i < 65_536; i++) second = sequence.next(higher, 1, 0, null, 0);
        assertEquals(65_537, second.sequence());
    }

    @Test
    void slotAgePhaseAndPriorityAreStillEncoded() {
        long prefix = TickOrderKey.prefix(11, OrderIds.BLOCK_TICKS, 1, 0);
        var tag = TickOrderKey.Tag.create(prefix, 0, 0, 0, null, 0);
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
