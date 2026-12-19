package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.api.fastutil.ConcurrentLongSortedSet;
import it.unimi.dsi.fastutil.longs.LongIterators;
import it.unimi.dsi.fastutil.longs.LongSortedSet;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Range views follow fastutil's sorted-set contract: half-open, live, write-through. */
final class ConcurrentLongSortedSetViewTest {

    @Test
    void rangeViewsAreHalfOpenAndLive() {
        ConcurrentLongSortedSet set = new ConcurrentLongSortedSet();
        for (long v = 0; v < 10; v++) set.add(v * 10);
        LongSortedSet sub = set.subSet(20, 50);
        LongSortedSet head = set.headSet(30);
        LongSortedSet tail = set.tailSet(70);
        assertArrayEquals(new long[]{20, 30, 40}, sub.toLongArray());
        assertArrayEquals(new long[]{0, 10, 20}, head.toLongArray());
        assertArrayEquals(new long[]{70, 80, 90}, tail.toLongArray());

        set.add(25);
        set.remove(40);
        assertArrayEquals(new long[]{20, 25, 30}, sub.toLongArray());
        assertArrayEquals(new long[]{0, 10, 20, 25}, head.toLongArray());
    }

    @Test
    void reentrantRangeScanSeesLiveKeysWithoutDisturbingTheOuterCursor() {
        var set = new ConcurrentLongSortedSet(List.of(-30L, -20L, -10L, 0L, 10L));
        var range = set.subSet(-20, 10);
        var outer = range.iterator();
        assertEquals(-20L, outer.nextLong());

        // The outer scan already prefetched -10. The nested scan starts fresh.
        range.remove(-10);
        set.add(-15);
        set.add(-5);
        set.add(5);
        var nested = set.subSet(-20, 10).iterator();

        assertArrayEquals(new long[]{-20, -15, -5, 0, 5}, LongIterators.unwrap(nested));
        assertArrayEquals(new long[]{-10, 0, 5}, LongIterators.unwrap(outer));
    }

    @Test
    void detachedPrefetchedKeyRetainsSuccessorInsertedBeforeRemoval() {
        var set = new ConcurrentLongSortedSet(List.of(-30L, -20L, -10L, 0L, 10L));
        var range = set.subSet(-20, 10);
        var outer = range.iterator();
        assertEquals(-20L, outer.nextLong());

        // Same final contents as the reentrant scan above, but -5 was linked before -10 detached.
        set.add(-5);
        range.remove(-10);
        set.add(-15);
        set.add(5);

        assertArrayEquals(new long[]{-20, -15, -5, 0, 5}, LongIterators.unwrap(range.iterator()));
        assertArrayEquals(new long[]{-10, -5, 0, 5}, LongIterators.unwrap(outer));
    }

    @Test
    void emptyCursorStaysExhaustedAfterInsertionIntoItsRange() {
        var set = new ConcurrentLongSortedSet(List.of(Long.MIN_VALUE, Long.MAX_VALUE));
        var range = set.subSet(Long.MIN_VALUE + 1, Long.MAX_VALUE);
        var empty = range.iterator();

        set.add(0);

        assertFalse(empty.hasNext());
        assertThrows(NoSuchElementException.class, empty::nextLong);
        assertArrayEquals(new long[]{0}, LongIterators.unwrap(range.iterator()));
    }

    @Test
    void rangeReadDuringBulkRemovalIncludesOnlySurvivingEntries() {
        var set = new ConcurrentLongSortedSet(List.of(1L, 2L));
        assertArrayEquals(new long[]{1, 2}, set.subSet(0, 3).toLongArray());
        var observed = new java.util.ArrayList<Long>();
        set.retainAll(new java.util.ArrayList<Long>(List.of(2L)) {
            @Override public boolean contains(Object value) {
                if (Long.valueOf(2).equals(value)) {
                    for (long key : set.subSet(0, 3).toLongArray()) observed.add(key);
                }
                return super.contains(value);
            }
        });
        assertEquals(List.of(2L), observed);
    }

    @Test
    void mutationThroughAViewInvalidatesTheParentSnapshot() {
        ConcurrentLongSortedSet set = new ConcurrentLongSortedSet();
        set.add(1);
        set.add(5);
        assertArrayEquals(new long[]{1, 5}, set.toLongArray());
        LongSortedSet sub = set.subSet(0, 4);
        assertTrue(sub.add(3));
        assertArrayEquals(new long[]{1, 3, 5}, set.toLongArray());
        assertTrue(sub.remove(1));
        assertFalse(set.contains(1));
        assertArrayEquals(new long[]{3, 5}, set.toLongArray());
    }
}
