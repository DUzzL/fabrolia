package com.axalotl.fabrolia.common.parallelised.utils;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Active navigation membership publication for Lithium's inactive-navigation index.
 * The lock is a leaf lock: callers do all entity/path inspection and dispatch outside it.
 */
public final class NavigationBatchState<N> {
    private final Object membershipLock = new Object();
    private final Set<N> active = Collections.newSetFromMap(new IdentityHashMap<>());
    /** Null after a membership change until the next read rebuilds it under the leaf lock. */
    private volatile List<N> snapshot = List.of();

    /**
     * Immutable, array-backed read cut of every completed membership change.
     * Writers only invalidate; the first read after a change copies the set once
     * under the leaf lock, so a burst of path starts/stops between two block
     * updates costs one copy instead of one per change.
     */
    public List<N> activeSnapshot() {
        List<N> current = snapshot;
        if (current != null) return current;
        synchronized (membershipLock) {
            current = snapshot;
            if (current == null) {
                current = List.copyOf(active);
                snapshot = current;
            }
            return current;
        }
    }

    public void activate(N navigation) {
        Objects.requireNonNull(navigation);
        synchronized (membershipLock) {
            if (active.add(navigation)) snapshot = null;
        }
    }

    public void deactivate(N navigation) {
        synchronized (membershipLock) {
            if (active.remove(navigation)) snapshot = null;
        }
    }

    /** The supplied immutable list contains identities inspected outside the leaf lock. */
    public void deactivateAll(List<N> navigations) {
        synchronized (membershipLock) {
            boolean changed = false;
            for (int i = 0; i < navigations.size(); i++) changed |= active.remove(navigations.get(i));
            if (changed) snapshot = null;
        }
    }
}
