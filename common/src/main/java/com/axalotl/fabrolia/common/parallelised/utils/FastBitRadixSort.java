package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.regions.IslandEntityPhaseScope;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import net.minecraft.world.entity.Entity;

import java.lang.ref.WeakReference;

/**
 * Distance sort for the sensor mixins: squared distances as raw long bits
 * (order-preserving for non-negative doubles), MSB radix partitioning, SIMD
 * batch distance when the Vector API is available.
 * Dense Java sorts rank and merge pairs of runs on regional workers. The owner
 * reads each position once and applies the resulting order after the join.
 *
 * <p><b>Stability:</b> vanilla sorts these lists with TimSort, which is
 * STABLE — equal distances keep encounter order, and ties are routine
 * (an item stack pile at one coordinate, paired mobs in one block). The radix
 * partition alone is not stable, so every comparison tie-breaks on the
 * original index: the result is exactly TimSort's, including which item of a
 * same-position pile a mob picks.
 */
public final class FastBitRadixSort {
    private static final int SMALL_ARRAY_THRESHOLD = 6;
    // Below this size publishing and joining runs costs more than sorting locally.
    private static final int MIN_DENSE_SORT = 2048;
    private static final int MAX_DENSE_RUNS = 4;

    // A coordinate hook can synchronously sort another sensor's candidates on this thread.
    private static final int MAX_RETAINED = 4096;
    private static final ThreadLocal<Workspace> LOCAL = ThreadLocal.withInitial(Workspace::new);
    // Reuse a run of dense sorts without pinning a peak or its direct buffers until worker shutdown.
    private static final ThreadLocal<WeakReference<Workspace>> OVERFLOW = new ThreadLocal<>();

    private static int capacityFor(int size) {
        if (size <= MAX_RETAINED) return Integer.highestOneBit(size - 1) << 1;
        // Give a growing pile some headroom without doubling a large direct allocation.
        int extra = size >>> 3;
        return size <= Integer.MAX_VALUE / Double.BYTES - extra ? size + extra : size;
    }

    /** Rust path scratch: coordinate + permutation direct buffers and an
     *  Object[] for applying the permutation. */
    private static final class NativeBufs {
        java.nio.ByteBuffer xs, ys, zs, perm;
        Object[] scratch;

        void ensure(int n) {
            if (xs == null || xs.capacity() / Double.BYTES < n) {
                int cap = capacityFor(Math.max(64, n));
                ys = java.nio.ByteBuffer.allocateDirect(cap * 8).order(java.nio.ByteOrder.nativeOrder());
                zs = java.nio.ByteBuffer.allocateDirect(cap * 8).order(java.nio.ByteOrder.nativeOrder());
                perm = java.nio.ByteBuffer.allocateDirect(cap * 4).order(java.nio.ByteOrder.nativeOrder());
                scratch = new Object[cap];
                xs = java.nio.ByteBuffer.allocateDirect(cap * 8).order(java.nio.ByteOrder.nativeOrder());
            }
        }
    }

    private static final class Workspace {
        boolean inUse;
        long[] bits;
        int[] idx;
        long[] packed, mergeScratch;
        double[] x, y, z;
        NativeBufs nativeBufs;

        void ensureJava(int size, boolean capturePositions) {
            if (bits == null || bits.length < size) bits = new long[capacityFor(size)];
            if (capturePositions && (x == null || x.length < size)) {
                int capacity = bits.length;
                y = new double[capacity];
                z = new double[capacity];
                x = new double[capacity];
            }
        }

        int[] ensureOrdinals(int size) {
            if (idx == null || idx.length < size) idx = new int[bits.length];
            return idx;
        }

        void ensureDense(int size) {
            if (packed == null || packed.length < size) {
                mergeScratch = new long[bits.length];
                packed = new long[bits.length];
            }
        }
    }

    public void sort(Object[] entities, int size, net.minecraft.core.Position target) {
        if (size <= 1) {
            return;
        }

        double tx = target.x();
        double ty = target.y();
        double tz = target.z();
        Workspace scratch = size <= MAX_RETAINED ? LOCAL.get() : overflow();
        if (scratch.inUse) {
            sort(new Workspace(), entities, size, tx, ty, tz);
            return;
        }
        scratch.inUse = true;
        try {
            sort(scratch, entities, size, tx, ty, tz);
        } finally {
            scratch.inUse = false;
        }
    }

    private static Workspace overflow() {
        WeakReference<Workspace> idle = OVERFLOW.get();
        Workspace scratch = idle == null ? null : idle.get();
        if (scratch == null) {
            scratch = new Workspace();
            OVERFLOW.set(new WeakReference<>(scratch));
        }
        return scratch;
    }

    private static void sort(Workspace workspace, Object[] entities, int size, double tx, double ty, double tz) {
        // Batch-FFI path: one Rust call computes squared distances AND the
        // stable permutation (ties by encounter index — TimSort-equivalent);
        // only the Object[] shuffle stays in Java.
        if (DistanceSortBridge.available()) {
            NativeBufs nb = workspace.nativeBufs;
            if (nb == null) workspace.nativeBufs = nb = new NativeBufs();
            nb.ensure(size);
            for (int i = 0; i < size; i++) {
                Entity e = (Entity) entities[i];
                nb.xs.putDouble(i * 8, e.getX());
                nb.ys.putDouble(i * 8, e.getY());
                nb.zs.putDouble(i * 8, e.getZ());
            }
            if (DistanceSortBridge.sort(nb.xs, nb.ys, nb.zs, tx, ty, tz, size, nb.perm)) {
                Object[] scratch = nb.scratch;
                try {
                    for (int k = 0; k < size; k++) {
                        scratch[k] = entities[nb.perm.getInt(k * 4)];
                    }
                    System.arraycopy(scratch, 0, entities, 0, size);
                } finally {
                    // Worker-local buffers outlive entities and their levels.
                    java.util.Arrays.fill(scratch, 0, size, null);
                }
                return;
            }
        }

        RegionWorkerThread worker = size >= MIN_DENSE_SORT
                && Thread.currentThread() instanceof RegionWorkerThread current
                && IslandEntityPhaseScope.allowsParallelCalculations(current) ? current : null;
        workspace.ensureJava(size, VectorOpsBootstrap.AVAILABLE);
        long[] bits = workspace.bits;
        int[] idx = worker == null ? workspace.ensureOrdinals(size) : null;
        long any = 0, all = -1L;
        if (VectorOpsBootstrap.AVAILABLE) {
            double[] ex = workspace.x, ey = workspace.y, ez = workspace.z;
            for (int i = 0; i < size; i++) {
                Entity e = (Entity) entities[i];
                ex[i] = e.getX();
                ey[i] = e.getY();
                ez[i] = e.getZ();
                if (idx != null) idx[i] = i;
            }
            VectorOps.batchDistanceSquaredBits(ex, ey, ez, tx, ty, tz, bits, size);
            for (int i = 0; i < size; i++) {
                any |= bits[i];
                all &= bits[i];
            }
        } else {
            for (int i = 0; i < size; i++) {
                Entity e = (Entity) entities[i];
                long key = DenseDistanceOrder.squaredBits(e.getX() - tx, e.getY() - ty, e.getZ() - tz);
                bits[i] = key;
                if (idx != null) idx[i] = i;
                any |= key;
                all &= key;
            }
        }

        // A pile of identical keys is already stable; don't publish any work.
        long variation = any ^ all;
        if (variation == 0) return;
        if (worker != null) {
            workspace.ensureDense(size);
            var ranking = new DenseDistanceOrder(bits, workspace.packed, workspace.mergeScratch,
                    size, MAX_DENSE_RUNS, variation);
            if (worker.tryRankSensor(MAX_DENSE_RUNS, ranking::rankRuns)) {
                ranking.apply(entities);
                return;
            }
            idx = workspace.ensureOrdinals(size);
            for (int i = 0; i < size; i++) idx[i] = i;
        }

        int varyingBit = Long.SIZE - 1 - Long.numberOfLeadingZeros(variation);
        fastRadixSort(entities, bits, idx, 0, size - 1, varyingBit);
    }

    private static void fastRadixSort(Object[] ents, long[] bits, int[] idx, int low, int high, int bit) {
        if (low >= high) {
            return;
        }
        if (high - low <= SMALL_ARRAY_THRESHOLD) {
            insertionSort(ents, bits, idx, low, high);
            return;
        }
        if (bit < 0) {
            // This block's distances are identical. Reuse its retired keys to
            // radix-sort the ordinals instead of insertion-sorting a large tie.
            int first = idx[low], previous = first, variation = 0;
            boolean ordered = true;
            for (int k = low; k <= high; k++) {
                int ordinal = idx[k];
                ordered &= previous <= ordinal;
                previous = ordinal;
                variation |= first ^ ordinal;
                bits[k] = ordinal;
            }
            if (ordered) return;
            bit = Integer.SIZE - 1 - Integer.numberOfLeadingZeros(variation);
        }

        int i = low;
        int j = high;
        final long mask = 1L << bit;

        while (i <= j) {
            while (i <= j && (bits[i] & mask) == 0) i++;
            while (i <= j && (bits[j] & mask) != 0) j--;
            if (i < j) swap(ents, bits, idx, i++, j--);
        }

        if (low < j) fastRadixSort(ents, bits, idx, low, j, bit - 1);
        if (i < high) fastRadixSort(ents, bits, idx, i, high, bit - 1);
    }

    /** Insertion sort on (distanceBits, originalIndex) — the stable order. */
    private static void insertionSort(Object[] ents, long[] bits, int[] idx, int low, int high) {
        for (int i = low + 1; i <= high; i++) {
            int j = i;
            Object currentEntity = ents[j];
            long currentBits = bits[j];
            int currentIdx = idx[j];
            while (j > low && (bits[j - 1] > currentBits
                    || (bits[j - 1] == currentBits && idx[j - 1] > currentIdx))) {
                ents[j] = ents[j - 1];
                bits[j] = bits[j - 1];
                idx[j] = idx[j - 1];
                j--;
            }
            ents[j] = currentEntity;
            bits[j] = currentBits;
            idx[j] = currentIdx;
        }
    }

    private static void swap(Object[] ents, long[] bits, int[] idx, int a, int b) {
        Object tempEntity = ents[a];
        ents[a] = ents[b];
        ents[b] = tempEntity;
        long tempBits = bits[a];
        bits[a] = bits[b];
        bits[b] = tempBits;
        int tempIdx = idx[a];
        idx[a] = idx[b];
        idx[b] = tempIdx;
    }
}
