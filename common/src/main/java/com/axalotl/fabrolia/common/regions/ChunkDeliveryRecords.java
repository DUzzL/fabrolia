package com.axalotl.fabrolia.common.regions;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiFunction;

/**
 * Authoritative raw-key CHM (preserving values encounter order for distance ties) with a 32x32
 * torus slot cache of identities/absence. Mutations invalidate their slot via a WriteGroup before
 * entering the CHM and keep it uncacheable until all overlapping writers leave; readers seeing an
 * active writer fall back to the CHM without locking. A miss memoizes only against the empty slot
 * witnessed before its map read, and finished write groups are never reopened.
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
            // Do not overwrite another chunk's memo during a wide scan.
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
            // Our writer count stays > 0, so these slot identities cannot change before we leave.
            while (entered > 0) ((WriteGroup<R>) lookup.get(--entered)).endWrite();
        }
    }

    Collection<R> values() { return values; }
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
