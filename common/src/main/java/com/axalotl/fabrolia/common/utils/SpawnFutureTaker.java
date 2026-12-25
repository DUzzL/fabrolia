package com.axalotl.fabrolia.common.utils;

import java.util.concurrent.CompletableFuture;

/**
 * Duck interface on {@code ServerChunkCacheMixin} letting {@code ServerLevelMixin}'s entity
 * barrier await deferred spawn and per-region block-tick futures together with the entity batch.
 */
public interface SpawnFutureTaker {
    /** Returns and clears the level's in-flight spawn future, or null. */
    CompletableFuture<Void> fabrolia$takeSpawnFuture();

    /**
     * Returns and clears the per-region random/fluid-tick future, or null.
     * Region mode queues block ticks FIFO ahead of entity ticks so blocks precede entities per region.
     */
    CompletableFuture<Void> fabrolia$takeBlockTicksFuture();

    /**
     * Submits deferred spawn/random-tick work to region queues on Main after {@code runBlockEvents}
     * (avoiding overlap with pistons) and before {@code dispatchPreEntityWork}.
     */
    default void fabrolia$armDeferredChunkWork() {}
}
