package com.axalotl.fabrolia.common.regions;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiFunction;

/**
 * The original raw-key CHM is authoritative, including its values encounter
 * order for sender distance ties. The fixed lookup caches identities (or
 * absence), not delivery state. It holds at most one result per 32x32 torus
 * slot; nearby chunks get distinct slots even along an x/z hash diagonal.
 *
 * <p>Every map mutation invalidates its slot before it enters the CHM and
 * keeps it uncacheable until all overlapping writers have left. Readers that
 * see an active writer use the CHM without taking a lock or retrying. A miss
 * can only memoize against the exact empty slot it witnessed before its map
 * read; a finished write group is never reopened or reinstalled.</p>
 */
final class ChunkDeliveryRecords<R> {
    private static final int SIDE_BITS = 5;
    private static final int SIDE_MASK = (1 << SIDE_BITS) - 1;
    private static final int SLOT_COUNT = 1 << (2 * SIDE_BITS);

    private final ConcurrentHashMap<Long, R> records;
    private final Collection<R> values;
    private final AtomicReferenceArray<Slot<R>> lookup = new AtomicReferenceArray<>(SLOT_COUNT);

    ChunkDeliveryRecords() {
        this(new ConcurrentHashMap<>());
    }

    /** Takes ownership: mutations must go through this wrapper. */
    ChunkDeliveryRecords(ConcurrentHashMap<Long, R> records) {
        this.records = records;
        this.values = Collections.unmodifiableCollection(records.values());
    }

    R get(long key) {
        int index = slot(key);
        Slot<R> seen = lookup.get(index);
        if (seen instanceof Cached<R> cached) {
            // Leave a different chunk's memo alone. A wide scan must not
            // allocate a new memo at every congruent coordinate it visits.
            return cached.key == key ? cached.value : records.get(key);
        }
        boolean cacheable = seen == null || ((WriteGroup<R>) seen).writers == 0;
        R value = records.get(key);
        if (cacheable) {
            lookup.compareAndSet(index, seen, new Cached<>(key, value));
        }
        return value;
    }

    R compute(long key, BiFunction<Long, R, R> update) {
        WriteGroup<R> group = beginWrite(slot(key));
        try {
            return records.compute(key, update);
        } finally {
            group.endWrite();
        }
    }

    void clear() {
        int entered = 0;
        try {
            for (; entered < SLOT_COUNT; entered++) beginWrite(entered);
            records.clear();
        } finally {
            // Our writer is still counted, so these slot identities cannot
            // change before we leave them, even if compute overlaps clear.
            while (entered > 0) ((WriteGroup<R>) lookup.get(--entered)).endWrite();
        }
    }

    Collection<R> values() { return values; }
    boolean containsKey(long key) { return records.containsKey(key); }
    boolean isEmpty() { return records.isEmpty(); }
    int size() { return records.size(); }

    private WriteGroup<R> beginWrite(int index) {
        WriteGroup<R> next = null;
        for (;;) {
            Slot<R> seen = lookup.get(index);
            if (seen instanceof WriteGroup<R> group && group.tryJoin()) return group;
            if (next == null) next = new WriteGroup<>();
            if (lookup.compareAndSet(index, seen, next)) return next;
        }
    }

    private static int slot(long key) {
        return ((int) key & SIDE_MASK) | (((int) (key >>> 32) & SIDE_MASK) << SIDE_BITS);
    }

    private sealed interface Slot<R> permits Cached, WriteGroup {}

    private record Cached<R>(long key, R value) implements Slot<R> {}

    private static final class WriteGroup<R> implements Slot<R> {
        private static final VarHandle WRITERS;
        static {
            try {
                WRITERS = MethodHandles.lookup().findVarHandle(WriteGroup.class, "writers", int.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private volatile int writers = 1;

        boolean tryJoin() {
            for (int count = writers; count != 0; count = writers) {
                if (WRITERS.compareAndSet(this, count, count + 1)) return true;
            }
            return false;
        }

        void endWrite() {
            WRITERS.getAndAdd(this, -1);
        }
    }
}
