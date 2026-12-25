package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;

import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Lock-free add/remove queue for VMP's tracker index, drained in publication order by the next
 * index-lock holder. Newly inserted trackers stay {@code fresh} until their staged membership
 * settles and joins each viewer's tracked set.
 *
 * <p>{@link #queueAdd}, {@link #queueRemove}, and {@link #queued} are thread-safe; all other
 * methods require the index lock.
 */
public final class TrackerIndexChanges<T, P> {

    /** Index operations (called under index lock; installed on VMP's NearbyEntityTracking). */
    public interface Index<T, P> {
        boolean fabrolia$indexed(T tracker);

        void fabrolia$insert(T tracker);

        void fabrolia$remove(T tracker);

        boolean fabrolia$gone(T tracker);

        boolean fabrolia$viewersSettled(T tracker, Consumer<P> viewerSink);

        Set<T> fabrolia$trackedBy(P viewer);

        boolean fabrolia$absentAndIdle(T tracker, P viewer);

        void fabrolia$removeViewer(T tracker, P viewer);
    }

    private record Change<T>(T tracker, boolean add) {}

    private final ConcurrentLinkedQueue<Change<T>> changes = new ConcurrentLinkedQueue<>();
    private final ReferenceLinkedOpenHashSet<T> fresh = new ReferenceLinkedOpenHashSet<>();
    private final AtomicInteger queued = new AtomicInteger();

    public void queueAdd(T tracker) {
        changes.add(new Change<>(tracker, true));
        queued.incrementAndGet();
    }

    public void queueRemove(T tracker) {
        changes.add(new Change<>(tracker, false));
        queued.incrementAndGet();
    }

    public int queued() {
        return queued.get();
    }

    public void apply(Index<T, P> index) {
        Change<T> change;
        while ((change = changes.poll()) != null) {
            queued.decrementAndGet();
            T tracker = change.tracker();
            if (!change.add()) {
                index.fabrolia$remove(tracker);
                fresh.remove(tracker);
                continue;
            }
            if (index.fabrolia$indexed(tracker)) continue;
            index.fabrolia$insert(tracker);
            if (index.fabrolia$indexed(tracker)) fresh.add(tracker);
        }
    }

    public void forget(T tracker) {
        fresh.remove(tracker);
    }

    /** Moves settled fresh trackers into their viewers' tracked sets after viewer passes. */
    public void graduate(Index<T, P> index) {
        if (fresh.isEmpty()) return;
        Iterator<T> iterator = fresh.iterator();
        while (iterator.hasNext()) {
            T tracker = iterator.next();
            if (index.fabrolia$gone(tracker)) {
                iterator.remove();
                continue;
            }
            if (index.fabrolia$viewersSettled(tracker, viewer -> {
                Set<T> tracked = index.fabrolia$trackedBy(viewer);
                if (tracked != null) tracked.add(tracker);
            })) {
                iterator.remove();
            }
        }
    }

    /** Lifecycle removal of {@code viewer} across fresh trackers; call after {@link #apply}. */
    public void removeViewer(P viewer, Index<T, P> index) {
        for (T tracker : fresh) {
            if (index.fabrolia$gone(tracker) || index.fabrolia$absentAndIdle(tracker, viewer)) continue;
            index.fabrolia$removeViewer(tracker, viewer);
        }
    }
}
