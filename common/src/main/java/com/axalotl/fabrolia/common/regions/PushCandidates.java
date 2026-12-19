package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.utils.ConcurrentList.SnapshotIterator;
import com.axalotl.fabrolia.common.utils.PushReadGuards;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

/** One uninterrupted, exclusive island entity pass. Only the owner touches
 * this table. Helpers see immutable AABBs, never the entities or a predicate. */
public final class PushCandidates {
    private static final int MIN_SIZE = 128;
    private final IdentityHashMap<EntitySection<?>, Page> pages = new IdentityHashMap<>();
    private final IdentityHashMap<Entity, Mark> tracked = new IdentityHashMap<>();
    private int queries;
    private long skipped;
    private AABB previousBox;
    private int previousHits, capacity;
    private Object expectedSelector;

    // The hint affects only allocation, never membership. Each call receives
    // a fresh vanilla list; nested reads cannot consume another selector's hint.
    void expect(Object selector) { expectedSelector = selector; }

    void completed(AABB box, List<?> result) {
        expectedSelector = null;
        int size = result != null && result.getClass() == ArrayList.class ? result.size() : 0;
        // Require two dense answers. Alternating full and empty selections
        // at one location must not reserve the full pile for each empty list.
        capacity = size >= MIN_SIZE && sameBounds(box) ? Math.min(size, previousHits) : 0;
        previousBox = size >= MIN_SIZE && box != null && box.getClass() == AABB.class ? box : null;
        previousHits = Math.min(size, 8192);
    }

    int takeCapacity(AABB box, Object selector) {
        if (expectedSelector == null || expectedSelector != selector) return 0;
        expectedSelector = null;
        return capacity != 0 && sameBounds(box) ? capacity : 0;
    }

    private boolean sameBounds(AABB box) {
        return previousBox != null && box != null && box.getClass() == AABB.class
                && previousBox.minX == box.minX && previousBox.minY == box.minY && previousBox.minZ == box.minZ
                && previousBox.maxX == box.maxX && previousBox.maxY == box.maxY && previousBox.maxZ == box.maxZ;
    }

    public static void reserve(ArrayList<?> list, AABB box, Object selector) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker) || worker.pushDepth != 1
                || worker.pushQuery != box || worker.exclusiveEntityPhase == null
                || list.getClass() != ArrayList.class || !list.isEmpty()) return;
        PushCandidates table = worker.exclusiveEntityPhase.pushCandidates;
        if (table != null) {
            int capacity = table.takeCapacity(box, selector);
            if (capacity != 0) list.ensureCapacity(capacity);
        }
    }

    public interface Member {
        /** Raw fields only. The normal iterator still invokes the actual getter. */
        AABB fabrolia$pushBounds(Level level);
    }

    private record Mark(Page page, int ordinal) {}

    /** A page belongs to exactly one immutable insertion-order snapshot.
     * Once a box leaves its original slabs, always let vanilla inspect it.
     * A replacement list cannot reuse the outgoing page, even at equal size. */
    static final class Page {
        final SnapshotIterator<?> generation;
        PushCellMasks masks;
        long[] dirty;
        boolean retired;

        Page(SnapshotIterator<?> generation) { this.generation = generation; }

        void include(int index) { dirty[index >>> 6] |= 1L << index; }

        void changed(int index, AABB box) {
            if (!retired && (box == null || !masks.covers(masks.captured(index), box))) include(index);
        }
    }

    public static <T> Iterator<T> filter(Iterator<T> original, EntitySection<?> section, AABB box, boolean lithium) {
        if (!(original instanceof SnapshotIterator<T> pin) || pin.snapshotSize() < MIN_SIZE || !pin.atReadOnlyStart()
                || !(Thread.currentThread() instanceof RegionWorkerThread worker) || worker.pushQuery != box
                || worker.exclusiveEntityPhase == null || !worker.allowsParallelCalculations()
                || !PushReadGuards.allowed(lithium) || box.getClass() != AABB.class) return original;
        var scope = worker.exclusiveEntityPhase;
        if (!scope.canIndexPushes()) return original;
        if (scope.pushCandidates == null) scope.pushCandidates = new PushCandidates();
        return scope.pushCandidates.open(worker, scope, section, pin, box);
    }

    private <T> Iterator<T> open(RegionWorkerThread worker, IslandEntityPhaseScope scope,
                                 EntitySection<?> section, SnapshotIterator<T> pin, AABB query) {
        Page page = pages.get(section);
        if (page == null) {
            // Don't pay for a one-off query. The iterator already pins the membership.
            pages.put(section, new Page(pin));
            return pin;
        }
        if (page.retired) return pin;
        if (!page.generation.sameSnapshot(pin)) {
            page.retired = true;
            return pin;
        }
        if (page.masks == null && !prepare(worker, scope, page, query)) {
            page.retired = true;
            return pin;
        }
        queries++;
        return new Cursor<>(this, page, pin, query);
    }

    private boolean prepare(RegionWorkerThread worker, IslandEntityPhaseScope scope, Page page, AABB query) {
        var pin = page.generation;
        int size = pin.snapshotSize();
        var boxes = new AABB[size];
        var masks = new PushCellMasks(size, query);
        page.dirty = new long[masks.words()];
        for (int i = 0; i < size; i++) {
            Object value = pin.at(i);
            if (!(value instanceof Entity entity) || value instanceof ServerPlayer
                    || !(value instanceof Member member) || !scope.ownsPushMember(entity)
                    || (boxes[i] = member.fabrolia$pushBounds(scope.pushLevel())) == null) {
                // Non-ticking residents, foreign owners, and players on a Main
                // clock are not stable. Never use geometry to prune these bits.
                page.include(i);
                boxes[i] = query;
            }
        }
        worker.preparePushMasks(masks, boxes);
        if (!masks.useful()) {
            worker.pushPiles++;
            return false;
        }
        page.masks = masks;
        for (int i = 0; i < size; i++) {
            if ((page.dirty[i >>> 6] & (1L << i)) != 0) continue;
            Entity entity = (Entity) pin.at(i);
            // Removal and nested re-add may leave two cursors for one entity.
            // Keep observing the first; never prune a duplicate occurrence.
            if (tracked.putIfAbsent(entity, new Mark(page, i)) != null) page.include(i);
        }
        worker.pushMaskBuilds++;
        return true;
    }

    /** Actual bounding-box store, including moves that never leave a section.
     * A null box is a transfer: the old membership is no longer ours to track. */
    public static void moved(Entity entity, AABB box) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread w)) return;
        var scope = w.exclusiveEntityPhase;
        if (scope == null || scope.pushCandidates == null) return;
        Mark mark = scope.pushCandidates.tracked.get(entity);
        if (mark != null) mark.page.changed(mark.ordinal, box);
    }

    void retire(RegionWorkerThread owner) {
        expectedSelector = null;
        for (Page page : pages.values()) page.retired = true;
        owner.pushMaskQueries += queries;
        owner.pushMaskSkipped += skipped;
    }

    static final class Cursor<T> implements Iterator<T> {
        private final PushCandidates table;
        private final Page page;
        private final SnapshotIterator<T> pin;
        private final long projection;
        private int ordinal;
        private long remaining;
        private int word = -1;

        Cursor(PushCandidates table, Page page, SnapshotIterator<T> pin, AABB query) {
            this.table = table;
            this.page = page;
            this.pin = pin;
            this.projection = page.masks.projection(query);
        }

        @Override public boolean hasNext() {
            int start = ordinal, limit = pin.snapshotSize();
            while (ordinal < limit && !page.retired) {
                int current = ordinal >>> 6;
                if (current != word) {
                    word = current;
                    remaining = page.masks.candidates(word, projection);
                }
                // Re-read even the current word after each callback. Previously
                // visited slots, including a stale prefix, are never replayed.
                long candidates = (remaining | page.dirty[word]) & (-1L << ordinal);
                if (candidates != 0) {
                    ordinal = (word << 6) + Long.numberOfTrailingZeros(candidates);
                    break;
                }
                ordinal = Math.min(limit, (word + 1) << 6);
            }
            table.skipped += ordinal - start;
            return ordinal < limit;
        }

        @Override public T next() {
            if (!hasNext()) throw new NoSuchElementException();
            return pin.at(ordinal++);
        }
    }
}
