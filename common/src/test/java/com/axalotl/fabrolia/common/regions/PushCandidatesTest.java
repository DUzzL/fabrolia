package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.utils.ConcurrentList;
import com.axalotl.fabrolia.api.utils.ConcurrentList.SnapshotIterator;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class PushCandidatesTest {
    private static final AABB QUERY = new AABB(1, 1, 1, 2, 2, 2);
    private static final AABB FAR = new AABB(13, 13, 13, 14, 14, 14);

    @Test void earlierSelectorMovesFutureCandidatesIntoThisWordAndTheNext() {
        var residents = IntStream.range(0, 130).boxed().toArray(Integer[]::new);
        var pin = new SnapshotIterator<Integer>(residents);
        var page = page(pin, 0, 65, 129);
        var table = new PushCandidates();
        var outer = new PushCandidates.Cursor<>(table, page, pin, QUERY);
        assertEquals(0, outer.next());
        page.changed(3, QUERY);
        page.changed(63, new AABB(1, 1, 1, 14, 14, 14));
        page.changed(64, QUERY);
        assertEquals(3, outer.next());
        page.changed(1, QUERY); // Already passed, visible only to the nested query.
        var nested = new ArrayList<Integer>();
        new PushCandidates.Cursor<>(table, page, pin, QUERY).forEachRemaining(nested::add);
        assertEquals(List.of(0, 1, 3, 63, 64, 65, 129), nested);
        var tail = new ArrayList<Integer>();
        outer.forEachRemaining(tail::add);
        assertEquals(List.of(63, 64, 65, 129), tail);
        assertThrows(NoSuchElementException.class, outer::next);
    }

    @Test void invalidationAfterMainHandoffScansOnlyTheOriginalRemainingSuffix() {
        var list = new ConcurrentList<>(List.of("west", "first", "second", "third"));
        var pin = (SnapshotIterator<String>) list.readOnlyIterator();
        var page = page(pin, 1);
        var cursor = new PushCandidates.Cursor<>(new PushCandidates(), page, pin, QUERY);
        assertEquals("first", cursor.next());
        list.remove("second");
        list.add("replacement");
        page.retired = true;
        var delivered = new ArrayList<String>();
        cursor.forEachRemaining(delivered::add);
        assertEquals(List.of("second", "third"), delivered);
        assertEquals(List.of("west", "first", "third", "replacement"), list);
    }

    @Test void aTransferCannotDisappearWhenTwoOwnersUseTheSameOrdinal() {
        var pin = new SnapshotIterator<>(new Object[]{1, 2, 3, 4});
        var first = page(pin, 1);
        var second = page(pin, 2);
        first.changed(0, null);
        var visible = new ArrayList<Object>();
        new PushCandidates.Cursor<>(new PushCandidates(), first, pin, QUERY).forEachRemaining(visible::add);
        assertEquals(List.of(1, 2), visible);
        visible.clear();
        new PushCandidates.Cursor<>(new PushCandidates(), second, pin, QUERY).forEachRemaining(visible::add);
        assertEquals(List.of(3), visible);
    }

    @Test void sameBoxNestedQueryAndFailedOrEmptyVisitsCannotReuseAnOldEstimate() {
        var table = new PushCandidates();
        Object outer = new Object();
        var hits = new ArrayList<>(java.util.Collections.nCopies(3500, 1));
        table.completed(QUERY, hits);
        table.expect(outer);
        assertEquals(0, table.takeCapacity(QUERY, outer));
        table.completed(QUERY, hits);
        table.expect(outer);
        assertEquals(0, table.takeCapacity(QUERY, new Object()));
        assertEquals(3500, table.takeCapacity(QUERY, outer));
        assertEquals(0, table.takeCapacity(QUERY, outer));
        table.completed(QUERY, new ArrayList<>());
        table.expect(outer);
        assertEquals(0, table.takeCapacity(QUERY, outer));
        table.completed(QUERY, hits);
        table.expect(outer);
        assertEquals(0, table.takeCapacity(QUERY, outer));
        table.completed(QUERY, hits);
        table.expect(outer);
        assertEquals(0, table.takeCapacity(FAR, outer));
        table.completed(QUERY, null);
        table.expect(outer);
        assertEquals(0, table.takeCapacity(QUERY, outer));
    }

    private static PushCandidates.Page page(SnapshotIterator<?> pin, int... hits) {
        AABB[] boxes = new AABB[pin.snapshotSize()];
        Arrays.fill(boxes, FAR);
        for (int hit : hits) boxes[hit] = QUERY;
        var page = new PushCandidates.Page(pin);
        page.masks = new PushCellMasks(boxes.length, QUERY);
        page.dirty = new long[page.masks.words()];
        page.masks.build(boxes, 0, page.masks.words());
        return page;
    }
}
