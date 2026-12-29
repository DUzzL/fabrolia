package com.axalotl.fabrolia.common.regions;

import java.util.LinkedHashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Keeps POI updates for a block position ordered with the block changes that caused them: if an
 * earlier update is still queued on the server thread, later updates queue behind it instead of
 * running inline.
 */
public final class PoiChangeOrder {
    private final ConcurrentHashMap<Long, Integer> waiting = new ConcurrentHashMap<>();
    private final LinkedHashSet<Change> queued = new LinkedHashSet<>();

    public void publish(long position, Runnable change, boolean atOnce, Consumer<Runnable> execute, Consumer<Runnable> queue) {
        boolean behind = waiting.containsKey(position);
        if (atOnce && !behind) {
            change.run();
            return;
        }
        Change counted = new Change(position, change);
        synchronized (queued) {
            waiting.merge(position, 1, Integer::sum);
            queued.add(counted);
        }
        try {
            (behind ? queue : execute).accept(counted);
        } catch (Throwable rejected) {
            if (take(counted)) finished(position);
            throw rejected;
        }
    }

    /** Under the save cut, publish the accepted prefix without running unrelated server tasks. */
    public void drainForSave() {
        Change[] prefix;
        synchronized (queued) {
            if (queued.isEmpty()) return;
            prefix = queued.toArray(Change[]::new);
        }
        for (Change change : prefix) change.run();
    }

    private boolean take(Change change) {
        synchronized (queued) {
            return queued.remove(change);
        }
    }

    private void finished(long position) {
        waiting.computeIfPresent(position, (key, count) -> count > 1 ? count - 1 : null);
    }

    private final class Change implements Runnable {
        private final long position;
        private final Runnable body;

        private Change(long position, Runnable body) {
            this.position = position;
            this.body = body;
        }

        @Override
        public void run() {
            if (!take(this)) return;
            try {
                body.run();
            } finally {
                finished(position);
            }
        }
    }
}
