package com.axalotl.fabrolia.api.fastutil;

import it.unimi.dsi.fastutil.ints.Int2ObjectFunction;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrays;
import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.objects.AbstractObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectArrays;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import org.jspecify.annotations.NonNull;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.NoSuchElementException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.StampedLock;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.ToLongFunction;

/**
 * 32+-stripe concurrent {@link Int2ObjectOpenHashMap}.
 * <p>
 * <b>Extends</b> {@code Int2ObjectOpenHashMap} (not just {@code AbstractInt2ObjectMap})
 * so this class is a drop-in replacement for fastutil fields declared with
 * the concrete type — VerifyError-safe for {@code PUTFIELD} and
 * {@code instanceof} checks. The parent's internal arrays stay empty; all
 * state is held by the stripe array. Every public method of the parent is
 * overridden to route through the stripes, otherwise inherited methods would
 * read the unused parent arrays and silently return empty/default values.
 * <p>
 * Reads take the per-stripe {@link StampedLock} read lock: fastutil publishes
 * its mask and backing arrays separately during rehash, so even a subsequently
 * invalidated optimistic traversal can throw. Writes take the stripe's write
 * lock. {@code size()} is an amortized {@link LongAdder} sum, so updates don't
 * contend across stripes.
 * <p>
 * Stripes (backing map + lock) are created on their first write: an empty map
 * costs two reference arrays, not {@code segmentCount} hash tables and locks.
 * A stripe's map is installed before its lock is published (release), and
 * every access to a stripe's map follows an acquire read of its lock, so a
 * reader that sees no lock sees an absent key — the write that would create
 * the stripe has not inserted anything yet.
 */
public final class Int2ObjectConcurrentHashMap<V> extends Int2ObjectOpenHashMap<V> {

    private static final int DEFAULT_SEGMENTS = defaultSegmentCount();
    /** fastutil's own default expected size, per stripe. */
    private static final int DEFAULT_STRIPE_SIZE = 16;
    private static final VarHandle LOCKS = MethodHandles.arrayElementVarHandle(StampedLock[].class);

    private final int segmentCount;
    private final int segmentMask;
    private final int perSegment;
    /** Written only under the {@code segments} monitor, before the stripe's lock is published. */
    private final Int2ObjectMap<V>[] segments;
    /** Published with release under the {@code segments} monitor; read with acquire. */
    private final StampedLock[] locks;
    private final LongAdder totalSize = new LongAdder();
    private final transient SharedSnapshots shared;

    public Int2ObjectConcurrentHashMap() { this(DEFAULT_STRIPE_SIZE * DEFAULT_SEGMENTS, DEFAULT_SEGMENTS); }
    public Int2ObjectConcurrentHashMap(int expectedSize) { this(expectedSize, DEFAULT_SEGMENTS); }
    public Int2ObjectConcurrentHashMap(int expected, float f) { this(expected, DEFAULT_SEGMENTS); }
    public Int2ObjectConcurrentHashMap(Map<? extends Integer, ? extends V> m) {
        this(Math.max(16, m.size()), DEFAULT_SEGMENTS);
        putAll(m);
    }
    public Int2ObjectConcurrentHashMap(Int2ObjectMap<V> m) {
        this(Math.max(16, m.size()), DEFAULT_SEGMENTS);
        for (Int2ObjectMap.Entry<V> e : m.int2ObjectEntrySet()) put(e.getIntKey(), e.getValue());
    }

    public Int2ObjectConcurrentHashMap(int expectedSize, int concurrencyLevel) {
        this(expectedSize, concurrencyLevel, null, null);
    }

    /**
     * Prepares immutable pages for a dense traversal. May decline or run stripes
     * concurrently, but must join all started work before returning or throwing.
     * The indices [0, stripes) refer only to pages missing at dispatch;
     * size estimates their entries, not the size of the full map.
     */
    @FunctionalInterface
    public interface SnapshotExecutor {
        void prepare(int size, int stripes, IntConsumer prepare);
    }

    /** For read-mostly maps with many full traversals between writes. */
    public static <V> Int2ObjectConcurrentHashMap<V> withSharedSnapshots(SnapshotExecutor executor) {
        return new Int2ObjectConcurrentHashMap<>(DEFAULT_STRIPE_SIZE * DEFAULT_SEGMENTS,
                DEFAULT_SEGMENTS, Objects.requireNonNull(executor), null);
    }

    /**
     * Ordered, classified value snapshots for EntityLookup. One linked stripe preserves
     * insertion order across replacements, rehashes and filtered scans (notably limit=1).
     * The classifier runs outside the lock, once per 64-value range of a cut. It must be pure,
     * immutable for the value's lifetime and safe to call concurrently. Return -1 for
     * unknown membership. Null values are always treated as unknown.
     */
    public static <V> Int2ObjectConcurrentHashMap<V> withClassifiedSnapshots(ToLongFunction<? super V> classifier) {
        return new Int2ObjectConcurrentHashMap<>(DEFAULT_STRIPE_SIZE * DEFAULT_SEGMENTS,
                DEFAULT_SEGMENTS, null, Objects.requireNonNull(classifier));
    }

    /**
     * Same cut, order and removal rules as values().iterator(), omitting only pages
     * disjoint from wanted. Callers must still test every returned value. A zero
     * query or a different classifier instance gives the ordinary traversal.
     */
    public ObjectIterator<V> candidates(ToLongFunction<? super V> classifier, long wanted) {
        return shared == null || classifier == null || shared.classifier != classifier
                ? values().iterator() : shared.iterator(wanted);
    }

    private Int2ObjectConcurrentHashMap(int expectedSize, int concurrencyLevel, SnapshotExecutor executor,
                                        ToLongFunction<? super V> classifier) {
        this(expectedSize, concurrencyLevel, executor, classifier, classifier != null);
    }

    @SuppressWarnings("unchecked")
    private Int2ObjectConcurrentHashMap(int expectedSize, int concurrencyLevel, SnapshotExecutor executor,
                                        ToLongFunction<? super V> classifier, boolean ordered) {
        // The parent's own tables are never used: keep them minimal.
        super(0, DEFAULT_LOAD_FACTOR);
        this.segmentCount = ordered ? 1 : nextPowerOf2(Math.max(16, concurrencyLevel));
        this.segmentMask = segmentCount - 1;
        this.perSegment = Math.max(DEFAULT_STRIPE_SIZE, expectedSize / segmentCount);
        segments = new Int2ObjectMap[segmentCount];
        locks = new StampedLock[segmentCount];
        shared = executor == null && classifier == null ? null : new SharedSnapshots(executor, classifier);
    }

    private void endWrite(int index, StampedLock lock, long stamp) {
        // Includes replacements, failed callbacks and rehashes: neither size
        // nor the set of keys alone proves that encounter order is unchanged.
        if (shared != null) shared.pages.set(index, null);
        lock.unlockWrite(stamp);
    }

    /** The stripe's lock, or null while the stripe was never created (no mapping there). */
    private StampedLock existingLock(int seg) {
        return (StampedLock) LOCKS.getAcquire(locks, seg);
    }

    /** The stripe's lock, creating the stripe on first use (writes). */
    private StampedLock lock(int seg) {
        StampedLock lock = existingLock(seg);
        return lock != null ? lock : createStripe(seg);
    }

    private StampedLock createStripe(int seg) {
        synchronized (segments) {
            if (segments[seg] == null) {
                // The order is part of the map; only the acceleration hints are transient.
                Int2ObjectMap<V> segment = segmentCount == 1
                        ? new Int2ObjectLinkedOpenHashMap<>(perSegment, DEFAULT_LOAD_FACTOR)
                        : new Int2ObjectOpenHashMap<>(perSegment, DEFAULT_LOAD_FACTOR);
                segment.defaultReturnValue(defRetValue);
                segments[seg] = segment;
            }
            StampedLock lock = locks[seg];
            if (lock == null) {
                lock = new StampedLock();
                LOCKS.setRelease(locks, seg, lock);
            }
            return lock;
        }
    }

    static int defaultSegmentCount() {
        return nextPowerOf2(Math.max(16, Runtime.getRuntime().availableProcessors()));
    }

    private static int nextPowerOf2(int v) {
        return Integer.highestOneBit(Math.max(1, v - 1)) << 1;
    }

    private static int spread(int key) {
        return key ^ (key >>> 16);
    }

    private int segmentFor(int key) { return spread(key) & segmentMask; }

    // ============================== READS ==============================

    @Override
    public V get(int key) {
        int seg = segmentFor(key);
        StampedLock lock = existingLock(seg);
        if (lock == null) return defRetValue;
        long stamp = lock.readLock();
        try {
            return segments[seg].get(key);
        } finally { lock.unlockRead(stamp); }
    }

    @Override public V get(Object k) {
        if (!(k instanceof Integer key)) return null;
        int seg = segmentFor(key);
        StampedLock lock = existingLock(seg);
        if (lock == null) return null;
        long stamp = lock.readLock();
        try { return segments[seg].get(k); }
        finally { lock.unlockRead(stamp); }
    }

    @Override
    public V getOrDefault(int key, V defaultValue) {
        int seg = segmentFor(key);
        StampedLock lock = existingLock(seg);
        if (lock == null) return defaultValue;
        long stamp = lock.readLock();
        try { return segments[seg].getOrDefault(key, defaultValue); }
        finally { lock.unlockRead(stamp); }
    }

    @Override public V getOrDefault(Object k, V d) { return k instanceof Integer i ? getOrDefault(i.intValue(), d) : d; }

    @Override
    public boolean containsKey(int key) {
        int seg = segmentFor(key);
        StampedLock lock = existingLock(seg);
        if (lock == null) return false;
        long stamp = lock.readLock();
        try { return segments[seg].containsKey(key); }
        finally { lock.unlockRead(stamp); }
    }

    @Override public boolean containsKey(Object k) { return k instanceof Integer i && containsKey(i.intValue()); }

    @Override
    public boolean containsValue(Object value) {
        for (int i = 0; i < segmentCount; i++) {
            StampedLock lock = existingLock(i);
            if (lock == null) continue;
            long stamp = lock.readLock();
            try { if (segments[i].containsValue(value)) return true; }
            finally { lock.unlockRead(stamp); }
        }
        return false;
    }

    @Override public int size() { return (int) Math.clamp(totalSize.sum(), 0L, (long) Integer.MAX_VALUE); }
    @Override public boolean isEmpty() { return totalSize.sum() == 0; }

    // ============================== WRITES ==============================

    @Override
    public V put(int key, V value) {
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.writeLock();
        try {
            int sb = segments[seg].size();
            V prev = segments[seg].put(key, value);
            if (segments[seg].size() > sb) totalSize.increment();
            return prev;
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override public V put(Integer k, V v) {
        int seg = segmentFor(k);
        StampedLock lock = lock(seg);
        long stamp = lock.writeLock();
        try {
            boolean present = segments[seg].containsKey(k.intValue());
            V previous = segments[seg].put(k.intValue(), v);
            if (!present) totalSize.increment();
            return present ? previous : null;
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override
    public V putIfAbsent(int key, V value) {
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.writeLock();
        try {
            int before = segments[seg].size();
            V previous = segments[seg].putIfAbsent(key, value);
            totalSize.add(segments[seg].size() - before);
            return previous;
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override
    public V remove(int key) {
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.writeLock();
        try {
            int sb = segments[seg].size();
            V prev = segments[seg].remove(key);
            if (segments[seg].size() < sb) totalSize.decrement();
            return prev;
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override public V remove(Object k) {
        if (!(k instanceof Integer key)) return null;
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.writeLock();
        try {
            int before = segments[seg].size();
            V previous = segments[seg].remove(k);
            totalSize.add(segments[seg].size() - before);
            return previous;
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override
    public boolean remove(int key, Object value) {
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.writeLock();
        try {
            boolean removed = segments[seg].remove(key, value);
            if (removed) totalSize.decrement();
            return removed;
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override
    public V replace(int key, V value) {
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.writeLock();
        try {
            if (segments[seg].containsKey(key)) return segments[seg].put(key, value);
            return defaultReturnValue();
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override
    public boolean replace(int key, V oldValue, V newValue) {
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.writeLock();
        try {
            return segments[seg].replace(key, oldValue, newValue);
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override
    public V computeIfAbsent(int key, IntFunction<? extends V> mappingFunction) {
        Objects.requireNonNull(mappingFunction);
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.readLock();
        try {
            if (segments[seg].containsKey(key)) return segments[seg].get(key);
        } finally { lock.unlockRead(stamp); }
        stamp = lock.writeLock();
        try {
            // Recheck presence after releasing the read lock, including null mappings.
            if (segments[seg].containsKey(key)) return segments[seg].get(key);
            int before = segments[seg].size();
            V computed = segments[seg].computeIfAbsent(key, mappingFunction);
            totalSize.add(segments[seg].size() - before);
            return computed;
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override
    public V computeIfAbsent(int key, Int2ObjectFunction<? extends V> mappingFunction) {
        Objects.requireNonNull(mappingFunction);
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.readLock();
        try {
            if (segments[seg].containsKey(key)) return segments[seg].get(key);
        } finally { lock.unlockRead(stamp); }
        stamp = lock.writeLock();
        try {
            int before = segments[seg].size();
            V computed = segments[seg].computeIfAbsent(key, mappingFunction);
            totalSize.add(segments[seg].size() - before);
            return computed;
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override
    public V computeIfPresent(int key, BiFunction<? super Integer, ? super V, ? extends V> remappingFunction) {
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.writeLock();
        try {
            int before = segments[seg].size();
            V result = segments[seg].computeIfPresent(key, remappingFunction);
            totalSize.add(segments[seg].size() - before);
            return result;
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override
    public V compute(int key, BiFunction<? super Integer, ? super V, ? extends V> remappingFunction) {
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.writeLock();
        try {
            int before = segments[seg].size();
            V result = segments[seg].compute(key, remappingFunction);
            totalSize.add(segments[seg].size() - before);
            return result;
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override
    public V merge(int key, V value, BiFunction<? super V, ? super V, ? extends V> remappingFunction) {
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.writeLock();
        try {
            int before = segments[seg].size();
            V result = segments[seg].merge(key, value, remappingFunction);
            totalSize.add(segments[seg].size() - before);
            return result;
        } finally { endWrite(seg, lock, stamp); }
    }

    @Override
    public void putAll(Map<? extends Integer, ? extends V> m) {
        for (Map.Entry<? extends Integer, ? extends V> e : m.entrySet()) put(e.getKey().intValue(), e.getValue());
    }

    @Override
    public void clear() {
        for (int i = 0; i < segmentCount; i++) {
            StampedLock lock = existingLock(i);
            if (lock == null) continue;
            long stamp = lock.writeLock();
            try {
                int removed = segments[i].size();
                segments[i].clear();
                totalSize.add(-removed);
            }
            finally { endWrite(i, lock, stamp); }
        }
    }

    @Override
    public void defaultReturnValue(V rv) {
        // Stripes created from now on copy the new value under the monitor;
        // existing ones are updated under their own write locks, never while
        // holding the monitor (a compute callback may create a stripe).
        synchronized (segments) {
            super.defaultReturnValue(rv);
        }
        for (int i = 0; i < segmentCount; i++) {
            StampedLock lock = existingLock(i);
            if (lock == null) continue;
            long stamp = lock.writeLock();
            try { segments[i].defaultReturnValue(rv); }
            finally { endWrite(i, lock, stamp); }
        }
    }

    // ============================== VIEWS ==============================

    @Override public Int2ObjectMap.FastEntrySet<V> int2ObjectEntrySet() {
        Int2ObjectOpenHashMap<V> snap = new Int2ObjectOpenHashMap<>(size());
        for (int i = 0; i < segmentCount; i++) {
            StampedLock lock = existingLock(i);
            if (lock == null) continue;
            long stamp = lock.readLock();
            try {
                for (Int2ObjectMap.Entry<V> e : segments[i].int2ObjectEntrySet())
                    snap.put(e.getIntKey(), e.getValue());
            } finally { lock.unlockRead(stamp); }
        }
        return snap.int2ObjectEntrySet();
    }

    @Override
    public @NonNull IntSet keySet() {
        IntOpenHashSet keys = new IntOpenHashSet(size());
        for (int i = 0; i < segmentCount; i++) {
            StampedLock lock = existingLock(i);
            if (lock == null) continue;
            long stamp = lock.readLock();
            try {
                IntIterator it = segments[i].keySet().iterator();
                while (it.hasNext()) keys.add(it.nextInt());
            } finally { lock.unlockRead(stamp); }
        }
        return keys;
    }

    /**
     * Returns a live view whose iterators traverse per-iterator snapshots.
     * Iterator removal deletes only the identical captured backing mapping;
     * concurrent additions are visible to the next iterator.
     */
    @Override
    public @NonNull ObjectCollection<V> values() {
        if (values == null) {
            values = new AbstractObjectCollection<>() {
                @Override
                public ObjectIterator<V> iterator() {
                    return shared == null ? new ValuesIterator() : shared.iterator(0);
                }

                @Override public int size() {
                    return Int2ObjectConcurrentHashMap.this.size();
                }

                @Override public boolean isEmpty() {
                    return Int2ObjectConcurrentHashMap.this.isEmpty();
                }

                @Override public boolean contains(Object value) {
                    return Int2ObjectConcurrentHashMap.this.containsValue(value);
                }

                @Override public void clear() {
                    Int2ObjectConcurrentHashMap.this.clear();
                }
            };
        }
        return values;
    }

    private static final class Page<V> {
        final int[] keys;
        final V[] values;
        private static final int BLOCK = 64;
        private volatile long[] masks;

        Page(int[] keys, V[] values) {
            this.keys = keys;
            this.values = values;
        }

        long[] masks(ToLongFunction<? super V> classifier) {
            long[] ready = masks;
            if (ready != null) return ready;
            long[] result = new long[Math.ceilDiv(values.length, BLOCK)];
            for (int block = 0; block < result.length; block++) {
                long bits = 0;
                int start = block * BLOCK;
                int end = start + Math.min(BLOCK, values.length - start);
                for (int at = start; at < end; at++) {
                    V value = values[at];
                    bits |= value == null ? -1L : classifier.applyAsLong(value);
                    if (bits == -1L) break;
                }
                result[block] = bits;
            }
            // Concurrent readers may classify the same immutable cut, never a partial mask.
            masks = result;
            return result;
        }
    }

    /** One immutable traversal page per populated stripe. Shared readers may
     * publish equivalent pages; a writer invalidates before releasing its lock. */
    private final class SharedSnapshots {
        private final AtomicReferenceArray<Page<V>> pages = new AtomicReferenceArray<>(segmentCount);
        private final SnapshotExecutor executor;
        private final ToLongFunction<? super V> classifier;

        SharedSnapshots(SnapshotExecutor executor, ToLongFunction<? super V> classifier) {
            this.executor = executor;
            this.classifier = classifier;
        }

        @SuppressWarnings("unchecked")
        ObjectIterator<V> iterator(long wanted) {
            int entries = executor == null ? 0 : size();
            if (entries >= 4096) {
                int[] missing = null;
                int dirty = 0;
                for (int i = 0; i < segmentCount; i++) {
                    if (pages.get(i) != null || existingLock(i) == null) continue;
                    if (missing == null) missing = new int[segmentCount];
                    missing[dirty++] = i;
                }
                if (dirty >= segmentCount / 2) {
                    int[] indices = missing;
                    int estimated = (int) ((long) entries * dirty / segmentCount);
                    executor.prepare(estimated, dirty, i -> warm(indices[i]));
                }
            }
            // Only the owner captures the cut, in the same order as ValuesIterator.
            // A writer may have invalidated any number of pages during preparation.
            Page<V>[] cut = new Page[segmentCount];
            int count = 0;
            for (int i = 0; i < segmentCount; i++) {
                StampedLock lock = existingLock(i);
                if (lock == null) continue;
                long stamp = lock.tryOptimisticRead();
                Page<V> page = pages.get(i);
                if (page == null || !lock.validate(stamp)) {
                    stamp = lock.readLock();
                    try {
                        page = capture(i);
                    } finally {
                        lock.unlockRead(stamp);
                    }
                }
                if (page.keys.length != 0) cut[count++] = page;
            }
            // Only classified snapshots accept a mask, and they have one linked stripe.
            return new PageIterator(cut, count, wanted);
        }

        private void warm(int index) {
            if (pages.get(index) != null) return;
            StampedLock lock = existingLock(index);
            if (lock == null) return;
            // Never make a joining owner depend on a contended stripe.
            long stamp = lock.tryReadLock();
            if (stamp == 0L) return;
            try {
                capture(index);
            } finally {
                lock.unlockRead(stamp);
            }
        }

        /** Read lock held. No method is invoked on a value, including by helpers. */
        @SuppressWarnings("unchecked")
        private Page<V> capture(int index) {
            Page<V> page = pages.get(index);
            if (page != null) return page;
            Int2ObjectMap<V> stripe = segments[index];
            int[] keys = new int[stripe.size()];
            V[] values = (V[]) new Object[keys.length];
            var entries = Int2ObjectMaps.fastIterator(stripe);
            for (int i = 0; i < keys.length; i++) {
                var entry = entries.next();
                keys[i] = entry.getIntKey();
                values[i] = entry.getValue();
            }
            page = new Page<>(keys, values);
            pages.set(index, page);
            return page;
        }
    }

    private final class PageIterator implements ObjectIterator<V> {
        private final Page<V>[] cut;
        private final int count;
        private int index, offset;
        private Page<V> last;
        private int lastOffset;

        private final long wanted;
        private final long[] masks;

        PageIterator(Page<V>[] cut, int count, long wanted) {
            this.cut = cut;
            this.count = count;
            this.wanted = wanted;
            masks = wanted == 0 || count == 0 ? null : cut[0].masks(shared.classifier);
            if (masks != null) skipEmptyBlocks();
        }

        private void skipEmptyBlocks() {
            int block = offset / Page.BLOCK;
            while (block < masks.length && (masks[block] & wanted) == 0) block++;
            if (block == masks.length) index = count;
            else offset = block * Page.BLOCK;
        }

        @Override public boolean hasNext() { return index < count; }

        @Override public V next() {
            if (!hasNext()) throw new NoSuchElementException();
            last = cut[index];
            lastOffset = offset++;
            if (offset == last.keys.length) {
                index++;
                offset = 0;
            } else if (masks != null && offset % Page.BLOCK == 0) {
                skipEmptyBlocks();
            }
            return last.values[lastOffset];
        }

        @Override public void remove() {
            if (last == null) throw new IllegalStateException();
            removeSnapshotMapping(last.keys[lastOffset], last.values[lastOffset]);
            last = null;
        }
    }

    /**
     * Weakly-consistent snapshot traversal with a live backing-map removal edge.
     * Capturing keys lets vanilla {@link java.util.Iterator#remove()} mutate this
     * map without shifting the snapshot or deleting a concurrently replaced value.
     */
    private final class ValuesIterator implements ObjectIterator<V> {
        private int[] snapshotKeys;
        private V[] snapshotValues;
        private int snapshotSize;
        private int cursor;
        private int lastReturned = -1;

        @SuppressWarnings("unchecked")
        private ValuesIterator() {
            int initialSize = Math.max(1, Int2ObjectConcurrentHashMap.this.size());
            snapshotKeys = new int[initialSize];
            snapshotValues = (V[]) new Object[initialSize];
            for (int i = 0; i < segmentCount; i++) {
                StampedLock lock = existingLock(i);
                if (lock == null) continue;
                long stamp = lock.readLock();
                try {
                    // The fast iterator reuses its Entry. Copy both fields under
                    // this stripe's read lock, before advancing to the next key.
                    var entries = Int2ObjectMaps.fastIterator(segments[i]);
                    while (entries.hasNext()) {
                        var entry = entries.next();
                        int requiredSize = snapshotSize + 1;
                        if (requiredSize > snapshotKeys.length) {
                            snapshotKeys = IntArrays.grow(snapshotKeys, requiredSize);
                            snapshotValues = ObjectArrays.grow(snapshotValues, requiredSize);
                        }
                        snapshotKeys[snapshotSize] = entry.getIntKey();
                        snapshotValues[snapshotSize] = entry.getValue();
                        snapshotSize = requiredSize;
                    }
                } finally {
                    lock.unlockRead(stamp);
                }
            }
        }

        @Override
        public boolean hasNext() {
            return cursor < snapshotSize;
        }

        @Override
        public V next() {
            if (!hasNext()) throw new NoSuchElementException();
            lastReturned = cursor;
            return snapshotValues[cursor++];
        }

        @Override
        public void remove() {
            if (lastReturned < 0) throw new IllegalStateException();
            removeSnapshotMapping(
                    snapshotKeys[lastReturned], snapshotValues[lastReturned]);
            lastReturned = -1;
        }
    }

    private boolean removeSnapshotMapping(int key, V expectedValue) {
        int seg = segmentFor(key);
        StampedLock lock = lock(seg);
        long stamp = lock.writeLock();
        try {
            Int2ObjectMap<V> segment = segments[seg];
            if (!segment.containsKey(key) || segment.get(key) != expectedValue) {
                return false;
            }
            segment.remove(key);
            totalSize.decrement();
            return true;
        } finally {
            endWrite(seg, lock, stamp);
        }
    }

    // ============================== ITERATION ==============================

    @FunctionalInterface
    public interface IntObjectConsumer<V> { void accept(int key, V value); }

    public void forEach(IntObjectConsumer<V> action) {
        for (int i = 0; i < segmentCount; i++) {
            StampedLock lock = existingLock(i);
            if (lock == null) continue;
            long stamp = lock.readLock();
            try {
                for (Int2ObjectMap.Entry<V> e : segments[i].int2ObjectEntrySet())
                    action.accept(e.getIntKey(), e.getValue());
            } finally { lock.unlockRead(stamp); }
        }
    }

    @Override
    public void forEach(BiConsumer<? super Integer, ? super V> action) {
        for (int i = 0; i < segmentCount; i++) {
            StampedLock lock = existingLock(i);
            if (lock == null) continue;
            long stamp = lock.readLock();
            try {
                for (Int2ObjectMap.Entry<V> e : segments[i].int2ObjectEntrySet())
                    action.accept(e.getIntKey(), e.getValue());
            } finally { lock.unlockRead(stamp); }
        }
    }

    // ============================== MISC ==============================

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Int2ObjectMap<?> that)) return false;
        return size() == that.size() && int2ObjectEntrySet().containsAll(that.int2ObjectEntrySet());
    }

    @Override
    public int hashCode() {
        int h = 0;
        for (int i = 0; i < segmentCount; i++) {
            StampedLock lock = existingLock(i);
            if (lock == null) continue;
            long stamp = lock.readLock();
            try {
                for (Int2ObjectMap.Entry<V> e : segments[i].int2ObjectEntrySet())
                    h += Integer.hashCode(e.getIntKey()) ^ Objects.hashCode(e.getValue());
            } finally { lock.unlockRead(stamp); }
        }
        return h;
    }

    @Override public String toString() { return "Int2ObjectConcurrentHashMap[size=" + size() + "]"; }

    @Override
    public Int2ObjectOpenHashMap<V> clone() {
        Int2ObjectConcurrentHashMap<V> c = new Int2ObjectConcurrentHashMap<>(size(), segmentCount,
                null, shared == null ? null : shared.classifier, segmentCount == 1);
        c.defaultReturnValue(defaultReturnValue());
        for (int i = 0; i < segmentCount; i++) {
            StampedLock lock = existingLock(i);
            if (lock == null) continue;
            long stamp = lock.readLock();
            try {
                for (Int2ObjectMap.Entry<V> e : segments[i].int2ObjectEntrySet())
                    c.put(e.getIntKey(), e.getValue());
            } finally { lock.unlockRead(stamp); }
        }
        return c;
    }

    @Override public boolean trim() { return trim(-1); }

    @Override
    public boolean trim(int n) {
        boolean all = true;
        for (int i = 0; i < segmentCount; i++) {
            StampedLock lock = existingLock(i);
            if (lock == null) continue;
            long stamp = lock.writeLock();
            try {
                int localN = n <= 0 ? segments[i].size() : Math.max(n / segmentCount, segments[i].size());
                all &= segments[i] instanceof Int2ObjectLinkedOpenHashMap<V> ordered
                        ? ordered.trim(localN) : ((Int2ObjectOpenHashMap<V>) segments[i]).trim(localN);
            } finally { endWrite(i, lock, stamp); }
        }
        return all;
    }
}
