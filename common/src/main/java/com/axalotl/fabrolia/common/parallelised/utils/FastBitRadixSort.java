package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import net.minecraft.world.entity.Entity;

import java.lang.ref.WeakReference;
import java.util.Arrays;

/**
 * Distance sort for the sensor mixins: squared distances as raw long bits
 * (order-preserving for non-negative doubles), SIMD batch distance when the
 * Vector API is available. A crowd spreads its squared distances fairly evenly,
 * so one stable scatter over the observed range leaves only close neighbours to
 * compare. Ranges that cannot be scaled use an MSB radix partition, or ranked
 * runs on regional workers when dense. Java ranks one capture of the positions
 * and applies the resulting order afterwards.
 *
 * <p><b>Stability:</b> vanilla sorts these lists with TimSort, which is
 * STABLE — equal distances keep encounter order, and ties are routine
 * (an item stack pile at one coordinate, paired mobs in one block). The scatter
 * and insertion passes are stable. The radix partition is not, so it tie-breaks
 * on the original index: the result is exactly TimSort's, including which item
 * of a same-position pile a mob picks.
 */
public final class FastBitRadixSort {
    private static final int SMALL_ARRAY_THRESHOLD = 6;
    // Up to this size moving candidates directly beats ranking them first.
    private static final int MAX_DIRECT_SORT = 16;
    // Larger buckets are partitioned by key instead of insertion-sorted.
    private static final int MAX_INSERTION_BUCKET = 48;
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
        int[] order, buckets, bucketEnds;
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

        int[] ensureOrder(int size) {
            if (order == null || order.length < size) order = new int[bits.length];
            return order;
        }

        void ensureBuckets(int size) {
            if (buckets == null || buckets.length < size) buckets = new int[bits.length];
            if (bucketEnds == null || bucketEnds.length < size * 2) bucketEnds = new int[bits.length * 2];
        }

        long[] ensurePacked(int size) {
            if (packed == null || packed.length < size) packed = new long[bits.length];
            return packed;
        }

        long[] ensureMergeScratch(int size) {
            if (mergeScratch == null || mergeScratch.length < size) mergeScratch = new long[bits.length];
            return mergeScratch;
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

    /**
     * The same stable order for keys the caller already captured with
     * {@link DenseDistanceOrder#squaredBits}. Reorders {@code entities}; {@code keys} is only read.
     */
    void sortKeyed(Object[] entities, long[] keys, int size) {
        if (size <= 1) {
            return;
        }
        Workspace scratch = size <= MAX_RETAINED ? LOCAL.get() : overflow();
        if (scratch.inUse) scratch = new Workspace();
        scratch.inUse = true;
        try {
            scratch.ensureJava(size, false);
            long[] bits = scratch.bits;
            long any = 0, all = -1L;
            for (int i = 0; i < size; i++) {
                long key = keys[i];
                bits[i] = key;
                any |= key;
                all &= key;
            }
            rank(scratch, entities, size, any ^ all, parallelWorker(size));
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
        if (DistanceSortBridge.available() && size <= Integer.MAX_VALUE / Double.BYTES) {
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
                    Arrays.fill(scratch, 0, size, null);
                }
                return;
            }
        }

        RegionWorkerThread worker = parallelWorker(size);
        // The bridge makes no input-buffer guarantees on a declined operation.
        workspace.ensureJava(size, VectorOpsBootstrap.AVAILABLE);
        long[] bits = workspace.bits;
        long any = 0, all = -1L;
        if (VectorOpsBootstrap.AVAILABLE) {
            double[] ex = workspace.x, ey = workspace.y, ez = workspace.z;
            for (int i = 0; i < size; i++) {
                Entity e = (Entity) entities[i];
                ex[i] = e.getX();
                ey[i] = e.getY();
                ez[i] = e.getZ();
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
                any |= key;
                all &= key;
            }
        }

        rank(workspace, entities, size, any ^ all, worker);
    }

    private static RegionWorkerThread parallelWorker(int size) {
        return size >= MIN_DENSE_SORT
                && Thread.currentThread() instanceof RegionWorkerThread current
                && current.allowsParallelCalculations() ? current : null;
    }

    /** {@code workspace.bits} holds the keys; {@code variation} the bits that differ between them. */
    private static void rank(Workspace workspace, Object[] entities, int size, long variation,
                             RegionWorkerThread worker) {
        // A pile of identical keys is already stable; don't publish any work.
        if (variation == 0) return;
        long[] bits = workspace.bits;
        if (size <= MAX_DIRECT_SORT) {
            sortDirectly(entities, bits, size);
            return;
        }
        if (rankByRange(workspace, bits, size, worker != null)) {
            apply(entities, workspace.order, size);
            return;
        }
        if (worker != null) {
            var ranking = new DenseDistanceOrder(bits, workspace.ensurePacked(size),
                    workspace.ensureMergeScratch(size), size, MAX_DENSE_RUNS, variation);
            if (worker.tryRankSensor(MAX_DENSE_RUNS, ranking::rankRuns)) {
                ranking.apply(entities);
                return;
            }
        }

        int[] order = workspace.ensureOrder(size);
        for (int i = 0; i < size; i++) order[i] = i;
        fastRadixSort(bits, order, 0, size - 1, highestBit(variation));
        apply(entities, order, size);
    }

    private static int highestBit(long variation) {
        return Long.SIZE - 1 - Long.numberOfLeadingZeros(variation);
    }

    private static void sortDirectly(Object[] entities, long[] bits, int size) {
        for (int i = 1; i < size; i++) {
            long key = bits[i];
            if (bits[i - 1] <= key) continue;
            Object entity = entities[i];
            int j = i;
            do {
                bits[j] = bits[j - 1];
                entities[j] = entities[j - 1];
            } while (--j > 0 && bits[j - 1] > key);
            bits[j] = key;
            entities[j] = entity;
        }
    }

    /**
     * Scatter keys stably into equal slices of their numeric range, then finish on the
     * exact keys. Scaling is monotonic, so it can merge distinct keys into one bucket
     * but never reorder buckets. Leaves {@code bits} untouched. Declines a range without
     * a finite scale, or a dominant bucket when other workers can rank the runs.
     */
    private static boolean rankByRange(Workspace workspace, long[] bits, int size, boolean canShare) {
        if (bits.length > Integer.MAX_VALUE / 2) return false; // two bucket ends per workspace slot
        long min = bits[0], max = min;
        for (int i = 1; i < size; i++) {
            min = Math.min(min, bits[i]);
            max = Math.max(max, bits[i]);
        }
        int count = size * 2;
        double base = Double.longBitsToDouble(min);
        double scale = (count - 1) / (Double.longBitsToDouble(max) - base);
        // An infinite or NaN distance gives 0 or NaN; a subnormal range can overflow.
        if (!(scale > 0 && scale < Double.POSITIVE_INFINITY)) return false;

        workspace.ensureBuckets(size);
        int[] buckets = workspace.buckets, ends = workspace.bucketEnds;
        Arrays.fill(ends, 0, count, 0);
        for (int i = 0; i < size; i++) {
            int bucket = (int) ((Double.longBitsToDouble(bits[i]) - base) * scale);
            buckets[i] = bucket;
            ends[bucket]++;
        }
        int start = 0, largest = 0;
        for (int bucket = 0; bucket < count; bucket++) {
            int length = ends[bucket];
            ends[bucket] = start;
            start += length;
            largest = Math.max(largest, length);
        }
        if (canShare && largest > size >>> 2) return false;

        long[] keys = workspace.ensurePacked(size);
        int[] order = workspace.ensureOrder(size);
        for (int i = 0; i < size; i++) {
            int dest = ends[buckets[i]]++;
            keys[dest] = bits[i];
            order[dest] = i;
        }
        if (largest <= MAX_INSERTION_BUCKET) {
            finishEncounterOrdered(keys, order, 0, size);
            return true;
        }
        int from = 0;
        for (int bucket = 0; bucket < count; bucket++) {
            int to = ends[bucket];
            if (to - from <= MAX_INSERTION_BUCKET) {
                finishEncounterOrdered(keys, order, from, to);
            } else {
                long first = keys[from], variation = 0;
                for (int i = from + 1; i < to; i++) variation |= first ^ keys[i];
                // The scatter already left exact ties in encounter order. The radix
                // partition consumes tied keys, so only the order is valid after it.
                if (variation != 0) fastRadixSort(keys, order, from, to - 1, highestBit(variation));
            }
            from = to;
        }
        return true;
    }

    /** Insertion sort for a range whose equal keys already have ascending ordinals. */
    private static void finishEncounterOrdered(long[] keys, int[] order, int from, int to) {
        for (int i = from + 1; i < to; i++) {
            long key = keys[i];
            if (keys[i - 1] <= key) continue;
            int ordinal = order[i], j = i;
            do {
                keys[j] = keys[j - 1];
                order[j] = order[j - 1];
            } while (--j > from && keys[j - 1] > key);
            keys[j] = key;
            order[j] = ordinal;
        }
    }

    /** Follow each cycle of the destination-to-source order, without copying live objects to scratch. */
    private static void apply(Object[] entities, int[] order, int size) {
        for (int start = 0; start < size; start++) {
            int from = order[start];
            if (from == start) continue;
            Object first = entities[start];
            int dest = start;
            do {
                entities[dest] = entities[from];
                order[dest] = dest;
                dest = from;
                from = order[dest];
            } while (from != start);
            entities[dest] = first;
            order[dest] = dest;
        }
    }

    private static void fastRadixSort(long[] bits, int[] idx, int low, int high, int bit) {
        if (low >= high) {
            return;
        }
        if (high - low <= SMALL_ARRAY_THRESHOLD) {
            insertionSort(bits, idx, low, high);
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

        while (i <= j && (bits[i] & mask) == 0) i++;
        while (i <= j && (bits[j] & mask) != 0) j--;
        if (i < j) {
            do {
                swap(bits, idx, i++, j--);
                while (i <= j && (bits[i] & mask) == 0) i++;
                while (i <= j && (bits[j] & mask) != 0) j--;
            } while (i < j);
        } else if (i > high || j < low) {
            // An empty side means no entries moved. Skip the whole common
            // prefix rather than repeatedly partitioning this same block.
            long first = bits[low], variation = 0;
            for (int k = low + 1; k <= high; k++) variation |= first ^ bits[k];
            fastRadixSort(bits, idx, low, high, highestBit(variation));
            return;
        }
        if (low < j) fastRadixSort(bits, idx, low, j, bit - 1);
        if (i < high) fastRadixSort(bits, idx, i, high, bit - 1);
    }

    /** Insertion sort on (distanceBits, originalIndex) — the stable order. */
    private static void insertionSort(long[] bits, int[] idx, int low, int high) {
        for (int i = low + 1; i <= high; i++) {
            int j = i;
            long currentBits = bits[j];
            int currentIdx = idx[j];
            while (j > low && (bits[j - 1] > currentBits
                    || (bits[j - 1] == currentBits && idx[j - 1] > currentIdx))) {
                bits[j] = bits[j - 1];
                idx[j] = idx[j - 1];
                j--;
            }
            bits[j] = currentBits;
            idx[j] = currentIdx;
        }
    }

    private static void swap(long[] bits, int[] idx, int a, int b) {
        long tempBits = bits[a];
        bits[a] = bits[b];
        bits[b] = tempBits;
        int tempIdx = idx[a];
        idx[a] = idx[b];
        idx[b] = tempIdx;
    }
}
