package com.axalotl.fabrolia.common.utils;

import net.minecraft.world.level.ChunkPos;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * Column lifecycle shared by vanilla storage, Lithium query adapters, and C2ME unload/residency
 * adapters so all three share one admission and result-acquisition fence.
 */
public interface FabroliaPoiLoadGate {

    /** Lease the column through result acquisition, without holding a lock. */
    <T> T fabrolia$acquirePoiColumn(long chunkKey, Supplier<T> body);

    /** Main-only unload request; deferred while a column result is being acquired. */
    void fabrolia$unloadPoiColumn(long chunkKey, Runnable body);

    /** A C2ME disk upgrade, not an ordinary query/prefetch, begins a new residency. */
    void fabrolia$beginPoiResidency(long chunkKey);

    /** Null means not fully materialized; empty means a known absent section. */
    Optional<PoiSectionReadSnapshot> fabrolia$portalSectionSnapshot(long sectionKey);

    /** Called only after prefetch completion, outside transfer claims. */
    void fabrolia$materializePortalColumn(ChunkPos chunk, int sectionY);
}
