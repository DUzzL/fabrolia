package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Thread-confined per-{@link RegionWorkerThread} FULL-chunk cache bypassing C2ME's {@code shortcutGetChunk}
 * locks/allocations, cleared after every worker step.
 *
 * <p>Coherence uses a per-position stripe seqlock ({@link #beginTransition}/{@link #endTransition} around
 * holder, ticket and visibility updates), shared with {@link IslandChunks}. {@link #arm} snapshots {@code finished == started};
 * {@link #lookup} requires {@code started} unchanged. Disabled inside datapack function scopes.
 * A transition that throws stays in flight, so arm() refuses its stripe (never a stale answer); one lookup is
 * armed at a time and a nested getChunk disarms it.
 */
public final class WorkerChunkCache {
    private static final int SIDE_BITS = 3;
    private static final int SIDE_MASK = (1 << SIDE_BITS) - 1;
    private static final int SLOTS = 1 << (2 * SIDE_BITS);
    private static final int STRIPE_BITS = 16;

    /** [2s] = transitions begun, [2s + 1] = transitions finished, for stripe s. */
    private static final AtomicLongArray TRANSITIONS = new AtomicLongArray(2 << STRIPE_BITS);

    private final Object[] sources = new Object[SLOTS];
    private final long[] keys = new long[SLOTS];
    private final long[] stamps = new long[SLOTS];
    private final Object[] values = new Object[SLOTS];
    private boolean populated;

    private Object armedSource;
    private long armedKey;
    private long armedStamp;
    private IslandChunks.Column armedColumn;
    private int armedRequest;

    /** Calling worker's cache, or null when the uncached path must run. */
    public static WorkerChunkCache forCurrentThread() {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return null;
        WorkerChunkCache cache = worker.chunkCache;
        if (worker.functionScope != null) {
            cache.armedSource = null;
            cache.armedColumn = null;
            return null;
        }
        return cache;
    }

    public static void beginTransition(long chunkPos) {
        TRANSITIONS.getAndIncrement(stripe(chunkPos) << 1);
    }

    public static void endTransition(long chunkPos) {
        TRANSITIONS.getAndIncrement((stripe(chunkPos) << 1) + 1);
    }

    static long stableStamp(int stripe) {
        int base = stripe << 1;
        long finished = TRANSITIONS.get(base + 1);
        return finished == TRANSITIONS.get(base) ? finished : -1;
    }

    static boolean unchanged(int stripe, long stamp) {
        return TRANSITIONS.get(stripe << 1) == stamp;
    }

    public Object lookup(Object source, int x, int z) {
        int slot = slot(x, z);
        Object value = values[slot];
        if (value == null || sources[slot] != source) return null;
        long key = ChunkPos.pack(x, z);
        if (keys[slot] != key) return null;
        if (!unchanged(stripe(key), stamps[slot])) {
            values[slot] = null;
            sources[slot] = null;
            return null;
        }
        return value;
    }

    public void arm(Object source, int x, int z) {
        armedColumn = null;
        armedKey = ChunkPos.pack(x, z);
        armedStamp = stableStamp(stripe(armedKey));
        armedSource = armedStamp < 0 ? null : source;
    }

    public void armColumn(Object source, int x, int z, IslandChunks.Column column, int request) {
        armedSource = source;
        armedKey = ChunkPos.pack(x, z);
        armedColumn = column;
        armedRequest = request;
    }

    public void captureShortcut(Object source, int x, int z, ChunkStatus status, LevelChunk value) {
        boolean matches = armedColumn == null ? status == ChunkStatus.FULL : IslandChunks.request(status) == armedRequest;
        capture(source, x, z, matches ? value : null);
    }

    public void capture(Object source, int x, int z, Object value) {
        Object armed = armedSource;
        IslandChunks.Column column = armedColumn;
        armedSource = null;
        armedColumn = null;
        if (armed != source || value == null) return;
        long key = ChunkPos.pack(x, z);
        if (armedKey != key) return;
        if (column != null) {
            column.recordRequest((ServerChunkCache) source, key, armedRequest, (LevelChunk) value);
            return;
        }
        if (!unchanged(stripe(key), armedStamp)) return;
        int slot = slot(x, z);
        sources[slot] = source;
        keys[slot] = key;
        stamps[slot] = armedStamp;
        values[slot] = value;
        populated = true;
    }

    public void clear() {
        armedSource = null;
        armedColumn = null;
        if (!populated) return;
        Arrays.fill(values, null);
        Arrays.fill(sources, null);
        populated = false;
    }

    private static int slot(int x, int z) {
        return ((x & SIDE_MASK) << SIDE_BITS) | (z & SIDE_MASK);
    }

    static int stripe(long chunkPos) {
        return (int) ((chunkPos * 0x9E3779B97F4A7C15L) >>> (64 - STRIPE_BITS));
    }
}
