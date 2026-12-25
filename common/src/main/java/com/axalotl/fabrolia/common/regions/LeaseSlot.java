package com.axalotl.fabrolia.common.regions;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Single hand-off slot of a routed-command fence lease (empty -> posted -> closed; closed is terminal).
 * Lessee posts by CAS from empty; owner closes only from empty so posted items are always served first.
 */
final class LeaseSlot<T> {
    private static final Object CLOSED = new Object();

    private final AtomicReference<Object> slot = new AtomicReference<>();

    /** Lessee: post {@code item}; false when the slot is closed or (contract breach) occupied. */
    boolean submit(T item) {
        if (item == null) throw new NullPointerException("item");
        return slot.compareAndSet(null, item);
    }

    /** Owner: the posted item, or null when the slot is empty or closed. */
    @SuppressWarnings("unchecked")
    T posted() {
        Object s = slot.get();
        return s == null || s == CLOSED ? null : (T) s;
    }

    /** Owner: empty the slot after serving exactly {@code item}, before its waiter resumes. */
    void served(T item) {
        if (!slot.compareAndSet(item, null)) {
            throw new IllegalStateException("lease slot lost its posted item");
        }
    }

    /** Either side: close an empty slot. False when an item is posted or it is already closed. */
    boolean close() {
        return slot.compareAndSet(null, CLOSED);
    }

    boolean closed() {
        return slot.get() == CLOSED;
    }

    /** Owner, failure path only: close whatever the state and return a still-posted item. */
    @SuppressWarnings("unchecked")
    T forceClose() {
        Object previous = slot.getAndSet(CLOSED);
        return previous == null || previous == CLOSED ? null : (T) previous;
    }
}
