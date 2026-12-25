package com.axalotl.fabrolia.common.regions;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Keeps the POI changes of one position in the order of the block changes that caused them.
 *
 * <p>Vanilla publishes a POI change before {@code setBlock} returns. Here some of them wait in the
 * server thread's queue: those of Nether portals that an island changes, those of world generation
 * and those of a command that runs inside a server task. A later change of the same position must
 * not run at once then: the older one would come last and take the record of the new block away, or
 * leave a record without a block. It queues up behind instead. A portal that a command sets again
 * in the tick after an island broke it was in no list otherwise, and nobody came out of it.
 */
public final class PoiChangeOrder {
    /** Positions with changes that have not run yet, and how many. */
    private final ConcurrentHashMap<Long, Integer> waiting = new ConcurrentHashMap<>();

    /**
     * @param atOnce whether this thread may run the change itself when nothing older waits
     * @param execute vanilla's {@code server.execute}: runs the change here or queues it
     * @param queue always queues the change on the server thread, behind everything that is there
     */
    public void publish(long position, Runnable change, boolean atOnce, Consumer<Runnable> execute, Consumer<Runnable> queue) {
        // The owner of a position changes its blocks alone, so nothing can start to wait after this look.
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
