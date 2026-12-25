package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.world.level.redstone.CollectingNeighborUpdater;

/**
 * Level duck: one vanilla {@link CollectingNeighborUpdater} per worker thread.
 * The level's own field instance never runs updates; it only carries the debug listener.
 */
public interface FabroliaThreadNeighborUpdaters {
    CollectingNeighborUpdater fabrolia$threadNeighborUpdater();

    /** Drop every worker thread's updater on level unload. */
    void fabrolia$releaseThreadNeighborUpdaters();

    /** Indirection so unload clears the updater/level reference without waiting for ThreadLocalMap expunging. */
    final class Slot {
        public CollectingNeighborUpdater updater;
    }
}
