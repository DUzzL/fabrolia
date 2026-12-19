package com.axalotl.fabrolia.api.fastutil;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.*;

import java.util.*;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Thread-safe LongSortedSet backed by ConcurrentSkipListSet.
 *
 * <p>Hot path: {@code toLongArray()} is called per-tick by VMP/vanilla code that snapshots
 * section IDs. The original implementation used {@code backing.stream().mapToLong(...).toArray()},
 * which costs ~0.37 ms/tick under bot load (stream/spliterator overhead on a skip list +
 * Long-boxed iterator). This rewrite:
 * <ul>
 *   <li>Maintains an {@link AtomicLong} modCount, bumped on every mutation.</li>
 *   <li>Caches the last snapshot together with the modCount at which it was built.</li>
 *   <li>{@code toLongArray()} copies the cache when modCount is unchanged — the common
 *       case when many call sites snapshot in the same tick without intervening adds/removes.</li>
 *   <li>Cache-miss path iterates the skip list directly into a fastutil {@code LongArrayList}
 *       (no boxing in the result, amortized growth).</li>
 * </ul>
 *
 * <p>Snapshot semantics intentionally relaxed: a concurrent add/remove that races with
 * {@code toLongArray} may see either the pre- or post-mod state. Vanilla's original
 * {@code LongLinkedOpenHashSet}-based storage was likewise non-atomic vs concurrent ticking;
 * the {@link ConcurrentSkipListSet} backing already provides safe iteration but not snapshot
 * atomicity. Callers that need an atomic snapshot must synchronize externally.
 */
public final class ConcurrentLongSortedSet implements LongSortedSet {

    private static final int SUBSET_CACHE_SIZE = 128;

    /** The whole skip list, or a live range view of one ({@link #subSet} and friends). */
    private final NavigableSet<Long> backing;

    /** Shared by a set and all its views: a mutation through either invalidates array snapshots. */
    private final AtomicLong modCount;

    /** Only the root caches views. A collision replaces one entry without affecting its iterator. */
    private final AtomicReferenceArray<SubSetView> subSetViews;

    private volatile Snapshot cached;

    private record Snapshot(long version, long[] data) {}
    private record SubSetView(long lower, long upper, ConcurrentLongSortedSet view) {}

    public ConcurrentLongSortedSet() {
        this.backing = new ConcurrentSkipListSet<>();
        this.modCount = new AtomicLong();
        this.subSetViews = new AtomicReferenceArray<>(SUBSET_CACHE_SIZE);
    }

    public ConcurrentLongSortedSet(Collection<Long> collection) {
        this();
        addAll(Objects.requireNonNull(collection));
    }

    private ConcurrentLongSortedSet(NavigableSet<Long> backing, AtomicLong modCount) {
        this.backing = backing;
        this.modCount = modCount;
        this.subSetViews = null;
    }

    @Override public LongBidirectionalIterator iterator(long fromElement) {
        return wrap(backing.tailSet(fromElement).iterator());
    }

    @Override public LongBidirectionalIterator iterator() { return wrap(backing.iterator()); }
    @Override public int size() { return backing.size(); }
    @Override public boolean isEmpty() { return backing.isEmpty(); }
    @Override public Object[] toArray() { return backing.toArray(); }
    @Override public <T> T[] toArray(T[] a) { return backing.toArray(a); }
    @Override public boolean containsAll(Collection<?> c) { return backing.containsAll(c); }

    @Override public boolean addAll(Collection<? extends Long> c) {
        try { return backing.addAll(c); }
        finally { modCount.incrementAndGet(); }
    }

    @Override public boolean removeAll(Collection<?> c) {
        try { return backing.removeAll(c); }
        finally { modCount.incrementAndGet(); }
    }

    @Override public boolean retainAll(Collection<?> c) {
        try { return backing.retainAll(c); }
        finally { modCount.incrementAndGet(); }
    }

    @Override public void clear() {
        if (!backing.isEmpty()) {
            backing.clear();
            modCount.incrementAndGet();
        }
    }

    @Override public boolean add(long key) {
        boolean mod = backing.add(key);
        if (mod) modCount.incrementAndGet();
        return mod;
    }

    @Override public boolean contains(long key) { return backing.contains(key); }

    @Override public boolean remove(long k) {
        boolean mod = backing.remove(k);
        if (mod) modCount.incrementAndGet();
        return mod;
    }

    @Override public long[] toLongArray() {
        // A live range can be re-entered from a bulk mutation before its final
        // version bump. Cache the backed view, never the range's old contents.
        if (subSetViews == null) return LongIterators.unwrap(iterator());
        long version = modCount.get();
        Snapshot snap = cached;
        if (snap != null && snap.version == version) {
            return snap.data.clone();
        }

        LongArrayList list = new LongArrayList(Math.max(16, snap == null ? 16 : snap.data.length));
        for (Long boxed : backing) list.add(boxed.longValue());
        long[] data = list.toLongArray();

        // Only publish if no mutation happened between the version read and now;
        // otherwise the in-flight mutator's call will publish a fresher snapshot.
        if (modCount.get() == version) {
            cached = new Snapshot(version, data.clone());
        }
        return data;
    }

    @Override public long[] toArray(long[] a) {
        long[] result = toLongArray();
        if (a == null || a.length < result.length) return result;
        System.arraycopy(result, 0, a, 0, result.length);
        return a;
    }

    @Override public boolean addAll(LongCollection c) {
        boolean mod = false;
        try {
            for (LongIterator it = c.iterator(); it.hasNext(); ) if (backing.add(it.nextLong())) mod = true;
            return mod;
        } finally { modCount.incrementAndGet(); }
    }
    @Override public boolean containsAll(LongCollection c) {
        for (LongIterator it = c.iterator(); it.hasNext(); ) if (!backing.contains(it.nextLong())) return false;
        return true;
    }
    @Override public boolean removeAll(LongCollection c) {
        boolean mod = false;
        try {
            for (LongIterator it = c.iterator(); it.hasNext(); ) if (backing.remove(it.nextLong())) mod = true;
            return mod;
        } finally { modCount.incrementAndGet(); }
    }
    @Override public boolean retainAll(LongCollection c) {
        try { return backing.retainAll(c); }
        finally { modCount.incrementAndGet(); }
    }

    /**
     * Entity-section queries repeatedly scan the same packed ranges. Reuse the
     * backed view, not its keys or cursor: every iterator still starts at the
     * current lower bound and prefetches successors as the skip list normally does.
     */
    @Override public LongSortedSet subSet(long from, long to) {
        long lower = Math.min(from, to);
        long upper = Math.max(from, to);
        var views = subSetViews;
        if (views == null) return newSubSet(lower, upper);

        int slot = (int) HashCommon.mix(lower ^ Long.rotateLeft(upper, 27)) & (SUBSET_CACHE_SIZE - 1);
        SubSetView hit = views.get(slot);
        if (hit != null && hit.lower == lower && hit.upper == upper) return hit.view;

        ConcurrentLongSortedSet view = newSubSet(lower, upper);
        views.set(slot, new SubSetView(lower, upper, view));
        return view;
    }

    private ConcurrentLongSortedSet newSubSet(long lower, long upper) {
        return new ConcurrentLongSortedSet(backing.subSet(lower, true, upper, false), modCount);
    }
    @Override public LongSortedSet headSet(long to) {
        return new ConcurrentLongSortedSet(backing.headSet(to, false), modCount);
    }
    @Override public LongSortedSet tailSet(long from) {
        return new ConcurrentLongSortedSet(backing.tailSet(from, true), modCount);
    }
    @Override public LongComparator comparator() { return null; }
    @Override public long firstLong() { return backing.first(); }
    @Override public long lastLong() { return backing.last(); }

    @Override public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof LongSet that)) return false;
        if (size() != that.size()) return false;
        for (LongIterator it = that.iterator(); it.hasNext(); ) if (!contains(it.nextLong())) return false;
        return true;
    }

    @Override public int hashCode() {
        int h = 0;
        for (long v : backing) h += HashCommon.long2int(v);
        return h;
    }

    @Override public String toString() { return backing.toString(); }

    private LongBidirectionalIterator wrap(Iterator<Long> it) {
        return new LongBidirectionalIterator() {
            @Override public long previousLong() { throw new UnsupportedOperationException(); }
            @Override public boolean hasPrevious() { throw new UnsupportedOperationException(); }
            @Override public long nextLong() { return it.next(); }
            @Override public boolean hasNext() { return it.hasNext(); }
            @Override public void remove() { it.remove(); modCount.incrementAndGet(); }
        };
    }
}
