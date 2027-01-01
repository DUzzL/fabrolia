package com.axalotl.fabrolia.common.regions;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Small synchronized backlog with a hard retention bound. Overflow drops older entries and keeps
 * only the newest value (closing the registration-vs-rebuild seam) while returning {@code true} so
 * callers can invalidate and rebuild their derived index.
 */
final class BoundedPendingQueue<T> {
    private final int limit;
    private final ArrayDeque<T> queue;

    BoundedPendingQueue(int limit) {
        if (limit < 1) throw new IllegalArgumentException("limit must be positive");
        this.limit = limit;
        queue = new ArrayDeque<>(Math.min(limit, 64));
    }

    /** Returns {@code true} if older entries were discarded on overflow. */
    synchronized boolean offer(T value) {
        Objects.requireNonNull(value, "value");
        boolean overflow = queue.size() >= limit;
        if (overflow) queue.clear();
        queue.addLast(value);
        return overflow;
    }

    synchronized List<T> drain() {
        if (queue.isEmpty()) return List.of();
        ArrayList<T> snapshot = new ArrayList<>(queue);
        queue.clear();
        return snapshot;
    }

    synchronized void removeIf(Predicate<T> predicate) {
        queue.removeIf(predicate);
    }

    synchronized void clear() {
        queue.clear();
    }

    synchronized int size() {
        return queue.size();
    }
}
