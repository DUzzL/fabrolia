package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.Arrays;
import java.util.function.LongFunction;

/** Region workers resolve table entries; only the backend can validate a recorded answer at
 * the original lookup, and only the coordinator may run the game operation that consumes it. */
public final class RegionalHolderLookup implements AutoCloseable {
    public interface Provider {
        Source fabrolia$regionalHolderSource();
    }

    public interface Source {
        /** No chunk loads, world calls, ticket changes or callbacks. Record opaque table entries
         * for this disjoint range, or leave them unanswered. Release backend locks before return. */
        void prepare(RegionalHolderLookup batch, int from, int to);
    }

    private static final int GRAIN = 512;
    private static final int MAX_STRIPES = 64;
    private static final int RETAIN = 32_768;
    private final RegionWorkerThread owner;
    private final int[] starts = new int[MAX_STRIPES + 1];
    private int[] order = new int[0];
    private byte[] groups = new byte[0];
    private long[] stamps = new long[0];
    private Object[] answers = new Object[0];
    private long[] spawnKeys = new long[0];
    private long[] keys;
    private Source source;
    private int size;
    private int selected = -1;

    private RegionalHolderLookup(RegionWorkerThread owner) { this.owner = owner; }

    public static RegionalHolderLookup forChunks(Object provider, LongArrayList positions,
            RegionGrid grid, NaturalSpawnChunks.OwnedCells cut) {
        var batch = borrow(provider, positions.size());
        if (batch == null) return null;
        try {
            // Main publishes a new, never-mutated list; a nested publication cannot change this cut.
            batch.keys = positions.elements();
            return batch.schedule(grid, cut);
        } catch (Throwable t) {
            batch.close();
            throw t;
        }
    }

    public static RegionalHolderLookup forSpawn(Object provider, NaturalSpawnChunks.Sequence candidates,
            RegionGrid grid, NaturalSpawnChunks.OwnedCells cut) {
        var batch = borrow(provider, candidates.size());
        if (batch == null) return null;
        try {
            if (batch.spawnKeys.length < batch.size) batch.spawnKeys = new long[batch.size];
            var it = candidates.iterator();
            batch.keys = batch.spawnKeys;
            for (int i = 0; i < batch.size; i++) batch.keys[i] = it.nextLong();
            return batch.schedule(grid, cut);
        } catch (Throwable t) {
            batch.close();
            throw t;
        }
    }

    private static RegionalHolderLookup borrow(Object provider, int size) {
        if (size < 2 * GRAIN || !(provider instanceof Provider p)
                || !(Thread.currentThread() instanceof RegionWorkerThread worker)
                || !worker.allowsParallelCalculations()) return null;
        Source source = p.fabrolia$regionalHolderSource();
        if (source == null) return null;
        var batch = worker.idleHolderLookup;
        worker.idleHolderLookup = null;
        if (batch == null) batch = new RegionalHolderLookup(worker);
        if (batch.order.length < size) {
            batch.order = new int[size];
            batch.groups = new byte[size];
            batch.stamps = new long[size];
            batch.answers = new Object[size];
        }
        batch.source = source;
        batch.size = size;
        return batch;
    }

    private RegionalHolderLookup schedule(RegionGrid grid, NaturalSpawnChunks.OwnedCells cut) {
        int stripes = Integer.highestOneBit(Math.min(MAX_STRIPES, size / GRAIN));
        Arrays.fill(starts, 0, stripes, 0);
        for (int i = 0; i < size; i++) {
            long cell = grid.keyFor(keys[i]);
            if (!cut.contains(cell)) { groups[i] = -1; continue; }
            int stripe = (int) it.unimi.dsi.fastutil.HashCommon.mix(cell) & (stripes - 1);
            groups[i] = (byte) stripe;
            starts[stripe]++;
        }
        int populated = 0, total = 0;
        for (int i = 0; i < stripes; i++) {
            if (starts[i] != 0) populated++;
            total += starts[i];
            starts[i] = total;
        }
        if (populated > 1 && total >= 2 * GRAIN) {
            starts[stripes] = total;
            // Different occurrences of a position have different output slots. Group complete
            // grid cells for the workers, never the game callbacks or the mob-cap denominator.
            for (int i = size - 1; i >= 0; i--) {
                int stripe = groups[i];
                if (stripe >= 0) order[--starts[stripe]] = i;
            }
            if (owner.tryPrepareHolderRanges(stripes, (from, to) ->
                    source.prepare(this, starts[from], starts[to]))) return this;
        }
        close();
        return null;
    }

    /** Source-only: worker order, not game order. A zero stamp means no prediction. */
    public long key(int index) { return keys[order[index]]; }
    public void record(int index, Object raw, long stamp) {
        int ordinal = order[index];
        answers[ordinal] = raw;
        stamps[ordinal] = stamp;
    }

    /** Coordinator-only, in the unmodified encounter order. */
    public long originalKey(int ordinal) { return keys[ordinal]; }
    public boolean owned(int ordinal) { return groups[ordinal] >= 0; }

    public <T> T resolve(int ordinal, long key, LongFunction<T> nativeLookup) {
        RegionalHolderLookup previous = owner.activeHolderLookup;
        int previousIndex = selected;
        selected = ordinal;
        owner.activeHolderLookup = stamps[ordinal] == 0 ? null : this;
        try { return nativeLookup.apply(key); }
        finally { owner.activeHolderLookup = previous; selected = previousIndex; }
    }

    public static RegionalHolderLookup current() {
        return Thread.currentThread() instanceof RegionWorkerThread w ? w.activeHolderLookup : null;
    }
    public Source source() { return source; }
    public boolean matches(Source candidate, long key) {
        return source == candidate && selected >= 0 && keys[selected] == key;
    }
    public long stamp() { return stamps[selected]; }
    public Object answer() { return answers[selected]; }

    @Override public void close() {
        // Never recycle a working set until all its producers have physically left. The pool's
        // calculation join covers exceptions too. Nested callbacks borrow another working set.
        keys = null;
        source = null;
        if (order.length <= RETAIN && owner.idleHolderLookup == null) {
            Arrays.fill(answers, 0, size, null);
            Arrays.fill(stamps, 0, size, 0L);
            owner.idleHolderLookup = this;
        }
        size = 0;
    }
}
