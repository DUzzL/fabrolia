package com.axalotl.fabrolia.common.regions;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Keeps POI updates for a block position ordered with the block changes that caused them: if an
 * earlier update is still queued on the server thread, later updates queue behind it instead of
 * running inline.
 */
public final class PoiChangeOrder {
    private final ConcurrentHashMap<Long, Integer> waiting = new ConcurrentHashMap<>();

    public void publish(long position, Runnable change, boolean atOnce, Consumer<Runnable> execute, Consumer<Runnable> queue) {
        boolean behind = waiting.containsKey(position);
        if (atOnce && !behind) {
            change.run();
            return;
        }
        waiting.merge(position, 1, Integer::sum);
        Runnable counted = () -> {
            try {
                change.run();
            } finally {
                waiting.computeIfPresent(position, (key, count) -> count > 1 ? count - 1 : null);
            }
        };
        (behind ? queue : execute).accept(counted);
    }
}
