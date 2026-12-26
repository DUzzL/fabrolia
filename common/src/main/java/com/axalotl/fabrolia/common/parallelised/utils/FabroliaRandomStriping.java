package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-worker LCG stripes for explicitly opted-in shared world RNGs only.
 * New stripes mix a nonce into the master seed so cache clears never replay an unadvanced base;
 * explicit {@code setSeed} revokes the opt-in instead of using a reseed epoch.
 */
public final class FabroliaRandomStriping {

    /** Opt-in called by the owning level constructor before publishing its RNG. */
    public interface SharedWorldSource {
        /** Explicit setSeed after this restores canonical behavior. */
        void fabrolia$markSharedWorldRandom();

        /** Whether each worker draws from a stream of its own. */
        boolean fabrolia$striped();

        /** Sets the current worker's stream and returns the state it had. */
        long fabrolia$swapStream(long state);
    }

    private static final long MULTIPLIER = 25214903917L;
    private static final long INCREMENT = 11L;
    private static final long MASK = (1L << 48) - 1;

    static final int MAX_SOURCES = 256;
    private static final AtomicLong SEED_NONCE = new AtomicLong(1);

    /** Carrier-owned private LCG states keyed by source identity (short scan avoids hashing). */
    static final class Stripes {
        Object[] sources = new Object[4];
        long[] seeds = new long[4];
        int size;
    }

    private static final ThreadLocal<Stripes> STRIPES = ThreadLocal.withInitial(Stripes::new);

    private FabroliaRandomStriping() {}

    public static boolean onWorker() {
        return ParallelProcessor.isServerExecutionThread();
    }

    /** Region workers keep stripes in a thread field to avoid ThreadLocal lookup per draw. */
    private static Stripes currentStripes() {
        if (Thread.currentThread() instanceof RegionWorkerThread worker) {
            Stripes stripes = (Stripes) worker.randomStripes;
            if (stripes == null) {
                stripes = new Stripes();
                worker.randomStripes = stripes;
            }
            return stripes;
        }
        return STRIPES.get();
    }

    public static int next(Object instance, AtomicLong masterSeed, int bits) {
        return draw(currentStripes(), instance, masterSeed, bits);
    }

    public static long swap(Object instance, AtomicLong masterSeed, long state) {
        Stripes stripes = currentStripes();
        int slot = slot(stripes, instance, masterSeed);
        long previous = stripes.seeds[slot];
        stripes.seeds[slot] = state & MASK;
        return previous;
    }

    static int draw(Stripes stripes, Object instance, AtomicLong masterSeed, int bits) {
        int slot = slot(stripes, instance, masterSeed);
        long next = (stripes.seeds[slot] * MULTIPLIER + INCREMENT) & MASK;
        stripes.seeds[slot] = next;
        return (int) (next >>> (48 - bits));
    }

    private static int slot(Stripes stripes, Object instance, AtomicLong masterSeed) {
        Object[] sources = stripes.sources;
        int size = stripes.size;
        for (int i = 0; i < size; i++) {
            if (sources[i] == instance) return i;
        }
        return cut(stripes, instance, masterSeed);
    }

    private static int cut(Stripes stripes, Object instance, AtomicLong masterSeed) {
        int size = stripes.size;
        if (size == MAX_SOURCES) {
            // Bound retained sources across world reloads; fresh nonce avoids replaying masterSeed.
            Arrays.fill(stripes.sources, null);
            size = 0;
        } else if (size == stripes.sources.length) {
            int grown = Math.min(MAX_SOURCES, size * 2);
            stripes.sources = Arrays.copyOf(stripes.sources, grown);
            stripes.seeds = Arrays.copyOf(stripes.seeds, grown);
        }
        stripes.sources[size] = instance;
        stripes.seeds[size] = (masterSeed.get() ^ mix64(SEED_NONCE.getAndIncrement())) & MASK;
        stripes.size = size + 1;
        return size;
    }

    public static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
