package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

/**
 * A monitor-free read copy of one published {@code ChunkMap.visibleChunkMap}.
 *
 * <p>Vanilla publishes a new visible map by replacing the field with a fresh clone
 * ({@code promoteChunkMap}) and never mutates a published map. This holder pairs the exact map it
 * copies ({@link #source}) with the copy, and is itself published with one volatile write. A reader
 * uses the copy only while the field still holds that same map ({@link #covers}); otherwise it reads
 * the field as vanilla does. A reader can therefore never combine a field value and a copy of
 * different promotions, and it answers every key with the holder vanilla's map holds for it.
 */
public final class VisibleChunkReadSnapshot<V> {
    private final Object source;
    private final Long2ObjectOpenHashMap<V> copy;

    private VisibleChunkReadSnapshot(Object source, Long2ObjectOpenHashMap<V> copy) {
        this.source = source;
        this.copy = copy;
    }

    /** Copies {@code published}; call before {@code published} becomes visible or while it is immutable. */
    public static <V> VisibleChunkReadSnapshot<V> of(Long2ObjectMap<V> published) {
        return new VisibleChunkReadSnapshot<>(published, new Long2ObjectOpenHashMap<>(published));
    }

    /** Whether this is the copy of exactly {@code current}, the map the field holds now. */
    public boolean covers(Object current) {
        return current == source;
    }

    /** On a region worker the last answer is memoized per thread: consecutive block reads mostly hit one chunk. */
    @SuppressWarnings("unchecked")
    public V get(long key) {
        if (Thread.currentThread() instanceof RegionWorkerThread worker) {
            if (worker.visibleMemoSnapshot == this && worker.visibleMemoKey == key) {
                return (V) worker.visibleMemoValue;
            }
            V value = copy.get(key);
            worker.visibleMemoSnapshot = this;
            worker.visibleMemoKey = key;
            worker.visibleMemoValue = value;
            return value;
        }
        return copy.get(key);
    }

    /** Parallel preparation must not displace the worker's own last lookup. */
    public V probe(long key) {
        return copy.get(key);
    }

    public int size() {
        return copy.size();
    }
}
