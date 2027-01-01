package com.axalotl.fabrolia.common.parallelised.utils;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.AbstractObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectIterators;
import it.unimi.dsi.fastutil.objects.ObjectSpliterator;
import it.unimi.dsi.fastutil.objects.ObjectSpliterators;
import net.minecraft.core.Holder;

import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.NoSuchElementException;

/**
 * The visible entities of a level, the oldest first.
 *
 * <p>Vanilla's {@code EntityLookup.byId} is a linked map. Its order decides which entity {@code limit=1} takes, in
 * which order {@code execute as @e} runs, and who wins a tie of {@code sort=nearest}. The concurrent map that
 * Fabrolia puts there has no order, so this one stands beside it.
 *
 * <p>Threads that own different entities change it under the monitor. A typed walk takes its slot mask under
 * the same monitor. No walk holds the monitor while visiting what was there at its start, less what has left.
 */
public final class VisibleEntityOrder<T> extends AbstractObjectCollection<T> {

    private static final int MIN_CAPACITY = 64;

    private static final class Place<T> {
        /** Null once the entity has left: a reader may still walk an array from before that. */
        volatile T entity;
        /** Counts the entities that ever entered; never reused. */
        final long number;
        int slot;
        Object type;

        Place(T entity, long number) {
            this.entity = entity;
            this.number = number;
        }
    }

    private final Int2ObjectOpenHashMap<Place<T>> byId = new Int2ObjectOpenHashMap<>();
    private long lastNumber;
    private volatile long typeChanges;

    // The same slot numbers as places. A walk keeps the old mask across removals and packing;
    // share the snapshot between queries until the next change of this type.
    private static final class Slots {
        final BitSet bits = new BitSet();
        BitSet snapshot;

        BitSet snapshot() {
            if (snapshot == null) snapshot = (BitSet) bits.clone();
            return snapshot;
        }
    }

    private final IdentityHashMap<Object, Slots> types = new IdentityHashMap<>();

    /** In the order of the numbers, with holes. Written before {@link #used}, read after it. */
    private volatile Place<T>[] places = newArray(MIN_CAPACITY);
    private volatile int used;
    private volatile int size;

    /**
     * Puts {@code entity} at the end. If {@code id} is there already, it takes over that place, as in vanilla's map.
     *
     * @return the number of its place: entities found later have a higher one
     */
    public long enter(int id, T entity) {
        return enter(id, entity, null);
    }

    public synchronized long enter(int id, T entity, Object type) {
        Place<T> place = byId.get(id);
        if (place != null) {
            if (type != place.type) {
                unindex(place);
                index(place, type);
                place.entity = entity;
                typeChanges++;
            } else {
                place.entity = entity;
            }
            return place.number;
        }
        if (used == places.length) pack();
        place = new Place<>(entity, ++lastNumber);
        place.slot = used;
        index(place, type);
        byId.put(id, place);
        places[place.slot] = place;
        used = place.slot + 1;
        size = byId.size();
        return place.number;
    }

    public synchronized void leave(int id) {
        Place<T> place = byId.remove(id);
        if (place == null) return;
        place.entity = null;
        unindex(place);
        places[place.slot] = null;
        size = byId.size();
        // A walk visits the holes too.
        if (used > MIN_CAPACITY && byId.size() < used / 4) pack();
    }

    private void index(Place<T> place, Object type) {
        place.type = type;
        Slots slots = types.computeIfAbsent(type, _ -> new Slots());
        slots.bits.set(place.slot);
        slots.snapshot = null;
    }

    private void unindex(Place<T> place) {
        Slots slots = types.get(place.type);
        slots.bits.clear(place.slot);
        slots.snapshot = null;
        if (slots.bits.isEmpty()) types.remove(place.type);
    }

    /** A foreign entity with a dynamic type (null key) must always reach vanilla's test. */
    public synchronized ObjectIterator<T> ofType(Object type) {
        Slots slots = types.get(type);
        Slots dynamic = types.get(null);
        if (slots == null) slots = dynamic;
        else if (dynamic != null) {
            BitSet selected = (BitSet) slots.bits.clone();
            selected.or(dynamic.bits);
            return new Selected(selected);
        }
        return slots == null ? ObjectIterators.emptyIterator() : new Selected(slots.snapshot());
    }

    public synchronized ObjectIterator<T> ofTypes(Iterable<? extends Holder<?>> members) {
        BitSet selected = new BitSet();
        Slots dynamic = types.get(null);
        if (dynamic != null) selected.or(dynamic.bits);
        for (Holder<?> member : members) {
            Slots slots = types.get(member.value());
            if (slots != null) selected.or(slots.bits);
        }
        return new Selected(selected);
    }

    /** Moves the places together, in a new array: readers walk the old one. */
    private void pack() {
        Place<T>[] old = places;
        Place<T>[] packed = newArray(Math.max(MIN_CAPACITY, byId.size() * 2));
        int n = 0;
        types.clear();
        for (int i = 0, end = used; i < end; i++) {
            Place<T> place = old[i];
            if (place == null) continue;
            place.slot = n;
            index(place, place.type);
            packed[n++] = place;
        }
        places = packed;
        used = n;
    }

    @SuppressWarnings("unchecked")
    private static <T> Place<T>[] newArray(int capacity) {
        return (Place<T>[]) new Place[capacity];
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public ObjectIterator<T> iterator() {
        int end = used;
        return new Walk<>(places, end);
    }

    /** Without a size: entities can come and go while a stream counts them. */
    @Override
    public ObjectSpliterator<T> spliterator() {
        return ObjectSpliterators.asSpliteratorUnknownSize(iterator(), 0);
    }

    private final class Selected extends Walk<T> {
        private final BitSet selected;
        private final long version = typeChanges;

        Selected(BitSet selected) {
            super(VisibleEntityOrder.this.places, used);
            this.selected = selected;
        }

        @Override int nextSlot(int at) {
            // A replacement can match in a previously excluded slot. Keep the original
            // array and end, even across packing, and let vanilla test the remaining slots.
            return version == typeChanges ? selected.nextSetBit(at) : at;
        }
    }

    private static class Walk<T> implements ObjectIterator<T> {
        private final Place<T>[] places;
        private final int end;
        private int at;
        private T next;

        Walk(Place<T>[] places, int used) {
            this.places = places;
            this.end = Math.min(used, places.length);
        }

        int nextSlot(int at) {
            return at;
        }

        @Override
        public boolean hasNext() {
            while (next == null && at < end) {
                int slot = nextSlot(at);
                if (slot < 0) {
                    at = end;
                    return false;
                }
                Place<T> place = places[slot];
                at = slot + 1;
                if (place != null) next = place.entity;
            }
            return next != null;
        }

        @Override
        public T next() {
            if (!hasNext()) throw new NoSuchElementException();
            T entity = next;
            next = null;
            return entity;
        }
    }
}
