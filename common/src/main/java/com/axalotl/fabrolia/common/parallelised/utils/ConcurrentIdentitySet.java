package com.axalotl.fabrolia.common.parallelised.utils;

import java.util.AbstractSet;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Weakly-consistent concurrent set keyed by object identity. Needed for entities whose
 * {@code equals/hashCode} depend on mutable numeric entity ids (e.g. cross-dimension pearl
 * transfers where destination id is assigned after registration).
 */
public final class ConcurrentIdentitySet<E> extends AbstractSet<E> {

    private final ConcurrentHashMap<IdentityKey<E>, Boolean> entries = new ConcurrentHashMap<>();

    @Override
    public boolean add(E element) {
        if (element == null) throw new NullPointerException("element");
        return entries.putIfAbsent(IdentityKey.lookup(element), Boolean.TRUE) == null;
    }

    @Override
    public boolean contains(Object candidate) {
        return candidate != null && entries.containsKey(IdentityKey.lookup(candidate));
    }

    @Override
    public boolean remove(Object candidate) {
        return candidate != null && entries.remove(IdentityKey.lookup(candidate)) != null;
    }

    @Override
    public Iterator<E> iterator() {
        Iterator<IdentityKey<E>> keys = entries.keySet().iterator();
        return new Iterator<>() {
            private E last;

            @Override
            public boolean hasNext() {
                return keys.hasNext();
            }

            @Override
            public E next() {
                if (!keys.hasNext()) throw new NoSuchElementException();
                last = keys.next().referent;
                return last;
            }

            @Override
            public void remove() {
                E value = last;
                if (value == null) throw new IllegalStateException();
                ConcurrentIdentitySet.this.remove(value);
                last = null;
            }
        };
    }

    @Override
    public int size() {
        return entries.size();
    }

    @Override
    public void clear() {
        entries.clear();
    }

    /** Optional for frequently queried members. The immutable key belongs to
     * the member, never to a particular set or to its current island. */
    public interface Keyed {
        IdentityKey<?> fabrolia$identityKey();
    }

    public static final class IdentityKey<E> {
        private final E referent;
        private final int hash;

        public IdentityKey(E referent) {
            this.referent = referent;
            this.hash = System.identityHashCode(referent);
        }

        @SuppressWarnings("unchecked")
        public static <E> IdentityKey<E> lookup(E referent) {
            if (!(referent instanceof Keyed keyed)) return new IdentityKey<>(referent);
            IdentityKey<?> key = keyed.fabrolia$identityKey();
            if (key.referent != referent) throw new IllegalArgumentException("foreign identity key");
            return (IdentityKey<E>) key;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof IdentityKey<?> key && referent == key.referent;
        }
    }
}
