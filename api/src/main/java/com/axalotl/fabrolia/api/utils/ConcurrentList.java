package com.axalotl.fabrolia.api.utils;

import java.util.AbstractCollection;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.IdentityHashMap;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Spliterator;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * High-performance concurrent {@link java.util.List} backed by a flat array
 * with {@link StampedLock}-based synchronization.
 * <p>
 * Design:
 * <ul>
 *   <li>{@link #get(int)}        — <b>O(1) optimistic lock-free</b>: direct array access
 *       validated by StampedLock optimistic stamp — zero CAS, zero locking overhead.</li>
 *   <li>{@link #size()}          — O(1) optimistic lock-free read.</li>
 *   <li>{@link #contains}, {@link #forEach}, {@link #indexOf} — parallel read-locked scans,
 *       multiple readers execute concurrently.</li>
 *   <li>{@link #add(Object)}     — O(1) amortized, write-locked.</li>
 *   <li>{@link #remove(Object)}  — O(n) scan + shift, write-locked.</li>
 * </ul>
 * <p>
 * Why writes use a write lock (not lock-free):
 * <p>
 * Unlike {@code ConcurrentHashMap} which partitions keys into independent segments,
 * a {@link java.util.List} has a <b>global index ordering</b> — element at index 5
 * depends on elements 0–4 existing. This makes truly lock-free concurrent append
 * impossible without sequential commit ordering (which causes convoy effects and
 * priority inversion under contention). A write lock keeps each mutation atomic,
 * while read locks allow concurrent scans and optimistic reads avoid locking
 * uncontended indexed access.
 * <p>
 * Thread safety: all operations are thread-safe. Reads use optimistic/read locks
 * (multiple concurrent readers). Writes use exclusive write locks.
 * Iteration is snapshot-based (weakly consistent).
 * Bulk filters evaluate callbacks against a snapshot without holding a list lock,
 * then remove up to the captured number of matching object identities. Concurrent
 * equal-but-distinct replacements are retained, and predicate failures leave the
 * list unchanged by that filtering operation.
 *
 * @param <E> element type (nulls not permitted)
 */
public final class ConcurrentList<E> extends AbstractList<E> {

    private static final int DEFAULT_CAPACITY = 16;

    private Object[] array;
    /**
     * Volatile so {@link #size()} / {@link #isEmpty()} are pure plain reads — no
     * StampedLock stamp+validate (~30-50ns) per call. Earlier {@code tryOptimisticRead()}
     * path showed up at 0.39% of server-thread time in u9jK2v2LbY (called O(sections)
     * per {@code ParallelSpawnHelper.fillBuffer} via {@code EntitySection.isEmpty →
     * AbstractCollection.isEmpty → ClassInstanceMultiMap.size → ConcurrentList.size}).
     * The lock is still held for all mutations (size++/size-- + array growth must stay
     * a single atomic transition), so external observers see a consistent (size, array)
     * pair under write-lock; the volatile load gives readers a happens-after view of the
     * latest write without paying the optimistic-read protocol overhead.
     */
    private volatile int size;
    private final StampedLock lock = new StampedLock();
    /**
     * Exact-length copy of the elements, shared by iterators until the next
     * mutation. Published only under the read lock (which excludes writers) and
     * cleared by every writer right after it takes the write lock, so a cached
     * array always equals the list between two mutations. Entity-section
     * queries iterate unchanged lists far more often than they change.
     */
    private volatile Object[] iterationSnapshot;
    private volatile Collection<E> readOnlyView;

    /** Every mutation takes the write lock here: the cached snapshot dies with it. */
    private long writeLock() {
        long stamp = lock.writeLock();
        iterationSnapshot = null;
        return stamp;
    }

    /** The backing array is allocated on the first add: a list that stays empty holds none. */
    public ConcurrentList() {
        this.array = EMPTY_ARRAY;
    }

    public ConcurrentList(Collection<? extends E> c) {
        Object[] src = c.toArray();
        int count = 0;
        for (Object e : src) {
            if (e != null) src[count++] = e;
        }
        this.size = count;
        this.array = count > 0
                ? Arrays.copyOf(src, Math.max(count, DEFAULT_CAPACITY))
                : EMPTY_ARRAY;
    }

    @Override
    @SuppressWarnings("unchecked")
    public E get(int index) {
        long stamp = lock.tryOptimisticRead();
        if (stamp != 0) {
            Object[] a = array;
            int s = size;
            if (lock.validate(stamp)) {
                if (index < 0 || index >= s)
                    throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + s);
                Object result = a[index];
                if (lock.validate(stamp)) return (E) result;
            }
        }
        stamp = lock.readLock();
        try {
            if (index < 0 || index >= size)
                throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + size);
            return (E) array[index];
        } finally {
            lock.unlockRead(stamp);
        }
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public boolean isEmpty() {
        return size == 0;
    }

    @Override
    public boolean contains(Object o) {
        if (o == null) return false;
        long stamp = lock.readLock();
        try {
            Object[] a = array;
            int s = size;
            for (int i = 0; i < s; i++) {
                if (o.equals(a[i])) return true;
            }
            return false;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    @Override
    public int indexOf(Object o) {
        if (o == null) return -1;
        long stamp = lock.readLock();
        try {
            Object[] a = array;
            int s = size;
            for (int i = 0; i < s; i++) {
                if (o.equals(a[i])) return i;
            }
            return -1;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    @Override
    public int lastIndexOf(Object o) {
        if (o == null) return -1;
        long stamp = lock.readLock();
        try {
            Object[] a = array;
            int s = size;
            for (int i = s - 1; i >= 0; i--) {
                if (o.equals(a[i])) return i;
            }
            return -1;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    @Override
    public boolean add(E element) {
        Objects.requireNonNull(element);
        long stamp = writeLock();
        try {
            if (size == array.length) grow();
            array[size++] = element;
            return true;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    @Override
    public void add(int index, E element) {
        Objects.requireNonNull(element);
        long stamp = writeLock();
        try {
            if (index < 0 || index > size)
                throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + size);
            if (size == array.length) grow();
            if (index < size) {
                System.arraycopy(array, index, array, index + 1, size - index);
            }
            array[index] = element;
            size++;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    @Override
    public boolean remove(Object o) {
        if (o == null) return false;
        long stamp = writeLock();
        try {
            Object[] a = array;
            int s = size;
            for (int i = 0; i < s; i++) {
                if (o.equals(a[i])) {
                    removeAt(a, i, s);
                    return true;
                }
            }
            return false;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public E remove(int index) {
        long stamp = writeLock();
        try {
            if (index < 0 || index >= size)
                throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + size);
            E old = (E) array[index];
            removeAt(array, index, size);
            return old;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    @Override
    public boolean removeIf(Predicate<? super E> filter) {
        Objects.requireNonNull(filter);
        // Evaluate foreign callbacks without holding our non-reentrant lock.
        // Count captured identities so a concurrent equal-but-distinct replacement
        // is never removed on the strength of a predicate applied to the old value.
        IdentityHashMap<Object, Integer> removals = new IdentityHashMap<>();
        for (Object value : toArray()) {
            @SuppressWarnings("unchecked") E e = (E) value;
            if (filter.test(e)) removals.merge(value, 1, Integer::sum);
        }
        if (removals.isEmpty()) return false;
        long stamp = writeLock();
        try {
            Object[] a = array;
            int s = size;
            int newSize = 0;
            for (int i = 0; i < s; i++) {
                Object value = a[i];
                Integer remaining = removals.get(value);
                if (remaining == null) {
                    a[newSize++] = value;
                } else if (remaining == 1) {
                    removals.remove(value);
                } else {
                    removals.put(value, remaining - 1);
                }
            }
            if (newSize == s) return false;
            Arrays.fill(a, newSize, s, null);
            size = newSize;
            return true;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public E set(int index, E element) {
        Objects.requireNonNull(element);
        long stamp = writeLock();
        try {
            if (index < 0 || index >= size)
                throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + size);
            E old = (E) array[index];
            array[index] = element;
            return old;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Puts the elements with a non-negative key into key order among the positions they occupy.
     * One write: an iteration sees the order before or after it, never a missing or repeated
     * element. Leaves an ordered list untouched. {@code key} must not access this list.
     *
     * @return whether anything moved
     */
    public boolean sortByKey(ToLongFunction<? super E> key) {
        boolean moved = false;
        long stamp = lock.writeLock();
        try {
            Object[] a = array;
            for (int i = 0, s = size; i < s; i++) {
                Object element = a[i];
                @SuppressWarnings("unchecked") long own = key.applyAsLong((E) element);
                if (own < 0) continue;
                int hole = i;
                for (int j = i - 1; j >= 0; j--) {
                    @SuppressWarnings("unchecked") long other = key.applyAsLong((E) a[j]);
                    if (other < 0) continue;
                    if (other <= own) break;
                    iterationSnapshot = null;
                    a[hole] = a[j];
                    hole = j;
                }
                if (hole != i) {
                    a[hole] = element;
                    moved = true;
                }
            }
        } finally {
            lock.unlockWrite(stamp);
        }
        return moved;
    }

    @Override
    public void clear() {
        long stamp = writeLock();
        try {
            Arrays.fill(array, 0, size, null);
            size = 0;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    @Override
    public boolean addAll(Collection<? extends E> c) {
        Object[] elements = c.toArray();
        if (elements.length == 0) return false;
        long stamp = writeLock();
        try {
            int oldSize = size;
            for (Object e : elements) {
                if (e != null) {
                    if (size == array.length) grow();
                    array[size++] = e;
                }
            }
            return size != oldSize;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    @Override
    public boolean addAll(int index, Collection<? extends E> c) {
        Object[] elements = c.toArray();
        long stamp = writeLock();
        try {
            if (index < 0 || index > size)
                throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + size);
            int numNew = elements.length;
            if (numNew == 0) return false;
            ensureCapacity(size + numNew);
            int numMoved = size - index;
            if (numMoved > 0) {
                System.arraycopy(array, index, array, index + numNew, numMoved);
            }
            System.arraycopy(elements, 0, array, index, numNew);
            size += numNew;
            return true;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    @Override
    public boolean removeAll(Collection<?> c) {
        Objects.requireNonNull(c);
        return removeIf(c::contains);
    }

    @Override
    public boolean retainAll(Collection<?> c) {
        Objects.requireNonNull(c);
        return removeIf(e -> !c.contains(e));
    }

    @Override
    public boolean containsAll(Collection<?> c) {
        Object[] elements = c.toArray();
        long stamp = lock.readLock();
        try {
            Object[] a = array;
            int s = size;
            for (Object e : elements) {
                if (!containsIn(a, s, e)) return false;
            }
            return true;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    private static final Object[] EMPTY_ARRAY = new Object[0];
    private static final Iterator<?> EMPTY_READ_ONLY_ITERATOR = new SnapshotIterator<>(EMPTY_ARRAY, null);

    @Override
    public Object[] toArray() {
        if (size == 0) return EMPTY_ARRAY;
        long stamp = lock.readLock();
        try {
            int s = size;
            if (s == 0) return EMPTY_ARRAY;
            return Arrays.copyOf(array, s);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T[] toArray(T[] a) {
        if (size == 0) {
            if (a.length > 0) a[0] = null;
            return a;
        }
        long stamp = lock.readLock();
        try {
            int s = size;
            if (a.length < s) return (T[]) Arrays.copyOf(array, s, a.getClass());
            System.arraycopy(array, 0, a, 0, s);
            if (a.length > s) a[s] = null;
            return a;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    @Override
    public void forEach(Consumer<? super E> action) {
        Objects.requireNonNull(action);
        long stamp = lock.readLock();
        try {
            Object[] a = array;
            int s = size;
            for (int i = 0; i < s; i++) {
                @SuppressWarnings("unchecked") E e = (E) a[i];
                action.accept(e);
            }
        } finally {
            lock.unlockRead(stamp);
        }
    }

    @Override
    public Iterator<E> iterator() {
        Object[] snapshot = snapshotForIteration();
        return snapshot.length == 0 ? Collections.emptyIterator() : new SnapshotIterator<>(snapshot, this);
    }

    /** A snapshot iterator that cannot remove elements; empty lists use {@link Collections#emptyIterator()}. */
    public Iterator<E> readOnlyIterator() {
        return readOnlyIterator(Collections.emptyIterator());
    }

    private Iterator<E> readOnlyIterator(Iterator<E> empty) {
        Object[] snapshot = snapshotForIteration();
        return snapshot.length == 0 ? empty : new SnapshotIterator<>(snapshot, null);
    }

    /**
     * A live unmodifiable collection over this list. Each traversal sees a snapshot,
     * but a retained view sees later mutations on subsequent reads.
     */
    public Collection<E> readOnlyView() {
        Collection<E> view = readOnlyView;
        if (view != null) return view;
        synchronized (this) {
            view = readOnlyView;
            if (view == null) readOnlyView = view = new ReadOnlyView();
            return view;
        }
    }

    /** True while this pin still describes the current published iteration order. */
    public boolean isCurrentSnapshot(SnapshotIterator<?> pin) {
        return iterationSnapshot == pin.snapshot;
    }

    private Object[] snapshotForIteration() {
        if (size == 0) return EMPTY_ARRAY;
        Object[] snapshot = iterationSnapshot;
        if (snapshot != null) return snapshot;
        long stamp = lock.readLock();
        try {
            int s = size;
            if (s == 0) return EMPTY_ARRAY;
            // A read stamp excludes mutation but not a second publisher. Give all
            // readers of this generation the same pin for spatial page identity.
            // No callbacks or other locks inside this private cold-fill section.
            synchronized (lock) {
                snapshot = iterationSnapshot;
                if (snapshot == null) iterationSnapshot = snapshot = Arrays.copyOf(array, s);
                return snapshot;
            }
        } finally {
            lock.unlockRead(stamp);
        }
    }

    private final class ReadOnlyView extends AbstractCollection<E> {
        @Override
        @SuppressWarnings("unchecked")
        public Iterator<E> iterator() {
            return readOnlyIterator((Iterator<E>) EMPTY_READ_ONLY_ITERATOR);
        }

        @Override
        @SuppressWarnings("unchecked")
        public void forEach(Consumer<? super E> action) {
            Objects.requireNonNull(action);
            for (Object element : snapshotForIteration()) action.accept((E) element);
        }

        @Override public int size() { return ConcurrentList.this.size(); }
        @Override public boolean isEmpty() { return ConcurrentList.this.isEmpty(); }
        @Override public boolean contains(Object o) { return ConcurrentList.this.contains(o); }
        @Override public boolean containsAll(Collection<?> c) { return ConcurrentList.this.containsAll(c); }
        @Override public Object[] toArray() { return ConcurrentList.this.toArray(); }
        @Override public <T> T[] toArray(T[] a) { return ConcurrentList.this.toArray(a); }
        @Override public Spliterator<E> spliterator() { return ConcurrentList.this.spliterator(); }

        @Override public boolean add(E e) { throw new UnsupportedOperationException(); }
        @Override public boolean addAll(Collection<? extends E> c) { throw new UnsupportedOperationException(); }
        @Override public boolean remove(Object o) { throw new UnsupportedOperationException(); }
        @Override public boolean removeAll(Collection<?> c) { throw new UnsupportedOperationException(); }
        @Override public boolean retainAll(Collection<?> c) { throw new UnsupportedOperationException(); }
        @Override public boolean removeIf(Predicate<? super E> filter) { throw new UnsupportedOperationException(); }
        @Override public void clear() { throw new UnsupportedOperationException(); }
    }

    /** A cursor and its original encounter order. Consumers may inspect the
     * pinned sequence without copying or exposing its backing array. */
    public static final class SnapshotIterator<E> implements Iterator<E> {
        private final Object[] snapshot;
        private final ConcurrentList<E> mutableSource;
        private int cursor;
        private int lastRet = -1;

        /** The producer must never mutate the array after publication. */
        public SnapshotIterator(Object[] frozen) {
            this(frozen, null);
        }

        public boolean atReadOnlyStart() { return cursor == 0 && mutableSource == null; }
        public int snapshotSize() { return snapshot.length; }
        public boolean sameSnapshot(SnapshotIterator<?> other) { return snapshot == other.snapshot; }
        @SuppressWarnings("unchecked")
        public E at(int index) { return (E) snapshot[index]; }

        SnapshotIterator(Object[] snapshot, ConcurrentList<E> mutableSource) {
            this.snapshot = snapshot;
            this.mutableSource = mutableSource;
        }

        @Override public boolean hasNext() { return cursor < snapshot.length; }

        @Override
        @SuppressWarnings("unchecked")
        public E next() {
            if (cursor >= snapshot.length) throw new NoSuchElementException();
            lastRet = cursor;
            return (E) snapshot[cursor++];
        }

        @Override
        public void remove() {
            if (mutableSource == null) throw new UnsupportedOperationException();
            if (lastRet < 0) throw new IllegalStateException();
            mutableSource.remove(snapshot[lastRet]);
            lastRet = -1;
        }

        @Override
        public void forEachRemaining(Consumer<? super E> action) {
            Objects.requireNonNull(action);
            while (cursor < snapshot.length) {
                @SuppressWarnings("unchecked") E e = (E) snapshot[cursor++];
                action.accept(e);
            }
        }
    }

    public boolean shouldCompact(float threshold) { return false; }
    public void compact() { /* no-op: flat array, no tombstones */ }
    public float fragmentation() { return 0.0f; }

    private void removeAt(Object[] a, int index, int s) {
        int newSize = s - 1;
        if (index < newSize) {
            System.arraycopy(a, index + 1, a, index, newSize - index);
        }
        a[newSize] = null;
        size = newSize;
    }

    private void grow() {
        int oldCap = array.length;
        int newCap = oldCap == 0 ? DEFAULT_CAPACITY : oldCap + (oldCap >> 1);
        if (newCap < oldCap + 1) newCap = oldCap + 1;
        array = Arrays.copyOf(array, newCap);
    }

    private void ensureCapacity(int minCapacity) {
        if (minCapacity > array.length) {
            int newCap = array.length + (array.length >> 1);
            if (newCap < minCapacity) newCap = minCapacity;
            array = Arrays.copyOf(array, newCap);
        }
    }

    private static boolean containsIn(Object[] a, int size, Object o) {
        if (o == null) return false;
        for (int i = 0; i < size; i++) {
            if (o.equals(a[i])) return true;
        }
        return false;
    }

    @Override
    public String toString() {
        long stamp = lock.readLock();
        try {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < size; i++) {
                if (i > 0) sb.append(", ");
                sb.append(array[i]);
            }
            return sb.append(']').toString();
        } finally {
            lock.unlockRead(stamp);
        }
    }
}
