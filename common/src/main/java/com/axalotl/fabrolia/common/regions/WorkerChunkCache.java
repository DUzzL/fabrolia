package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Thread-confined per-{@link RegionWorkerThread} FULL-chunk cache bypassing C2ME's {@code shortcutGetChunk}
 * locks/allocations, cleared after every worker step.
 *
 * <p>Coherence uses a per-position stripe seqlock ({@link #beginTransition}/{@link #endTransition} around
 * C2ME status demotions out of FULL and deferred-status updates). {@link #arm} snapshots {@code finished == started};
 * {@link #lookup} requires {@code started} unchanged. Disabled inside datapack function scopes.
 * A transition that throws stays in flight, so arm() refuses its stripe (never a stale answer); one lookup is
 * armed at a time and a nested getChunk disarms it.
 */
public final class WorkerChunkCache {
    private static final int SIDE_BITS = 3;
    private static final int SIDE_MASK = (1 << SIDE_BITS) - 1;
    private static final int SLOTS = 1 << (2 * SIDE_BITS);
    private static final int STRIPE_BITS = 12;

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

    /** Calling worker's cache, or null when the uncached path must run. */
    public static WorkerChunkCache forCurrentThread() {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return null;
        WorkerChunkCache cache = worker.chunkCache;
        if (worker.functionScope != null) {
            cache.armedSource = null;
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

    /** True iff {@code newStatus} is the single-step demotion out of C2ME's FULL status. */
    public static boolean demotesFullShortcut(Object newStatus) {
        return newStatus == C2meFullStatus.PREVIOUS;
    }

    private static final class C2meFullStatus {
        static final Object PREVIOUS = resolve();

        private static Object resolve() {
            ClassLoader loader = WorkerChunkCache.class.getClassLoader();
            try {
                Class<?> newStatus = Class.forName(
                        "com.ishland.c2me.rewrites.chunksystem.common.NewChunkStatus", true, loader);
                Class<?> itemStatus = Class.forName(
                        "com.ishland.flowsched.scheduler.ItemStatus", true, loader);
                Object full = newStatus.getMethod("fromVanillaStatus", ChunkStatus.class)
                        .invoke(null, ChunkStatus.FULL);
                Object previous = itemStatus.getMethod("getPrev").invoke(full);
                if (previous == null) throw new IllegalStateException("C2ME FULL status has no predecessor");
                return previous;
            } catch (ReflectiveOperationException | RuntimeException e) {
                Throwable winner = RegionScheduler.publishFatalAndSelectWinner(
                        new IllegalStateException("C2ME chunk-status surface changed", e));
                throw winner instanceof RuntimeException r ? r : new IllegalStateException(winner);
            }
        }
    }

    public Object lookup(Object source, int x, int z) {
        int slot = slot(x, z);
        Object value = values[slot];
        if (value == null || sources[slot] != source) return null;
        long key = ChunkPos.pack(x, z);
        if (keys[slot] != key) return null;
        if (TRANSITIONS.get(stripe(key) << 1) != stamps[slot]) {
            values[slot] = null;
            sources[slot] = null;
            return null;
        }
        return value;
    }

    public void arm(Object source, int x, int z) {
        long key = ChunkPos.pack(x, z);
        int base = stripe(key) << 1;
        long finished = TRANSITIONS.get(base + 1);
        long started = TRANSITIONS.get(base);
        if (finished != started) {
            armedSource = null;
            return;
        }
        armedSource = source;
        armedKey = key;
        armedStamp = started;
    }

    public void capture(Object source, int x, int z, Object value) {
        Object armed = armedSource;
        armedSource = null;
        if (armed != source || value == null) return;
        long key = ChunkPos.pack(x, z);
        if (armedKey != key || TRANSITIONS.get(stripe(key) << 1) != armedStamp) return;
        int slot = slot(x, z);
        sources[slot] = source;
        keys[slot] = key;
        stamps[slot] = armedStamp;
        values[slot] = value;
        populated = true;
    }

    public void clear() {
        armedSource = null;
        if (!populated) return;
        Arrays.fill(values, null);
        Arrays.fill(sources, null);
        populated = false;
    }

    private static int slot(int x, int z) {
        return ((x & SIDE_MASK) << SIDE_BITS) | (z & SIDE_MASK);
    }

    private static int stripe(long chunkPos) {
        return (int) ((chunkPos * 0x9E3779B97F4A7C15L) >>> (64 - STRIPE_BITS));
    }
}
