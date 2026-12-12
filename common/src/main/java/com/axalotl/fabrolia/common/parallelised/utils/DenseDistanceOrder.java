package com.axalotl.fabrolia.common.parallelised.utils;

import it.unimi.dsi.fastutil.longs.LongArrays;
import it.unimi.dsi.fastutil.longs.LongComparator;

import java.util.Arrays;

/**
 * Ranks captured distance keys, merging each pair on the second finisher of that
 * pair. The owner joins before merging the results and applying them to live objects.
 */
final class DenseDistanceOrder implements LongComparator {
    private final long[] keys, packed, paired;
    private final long ordinalMask, prefixMask;
    private final int size, runs, shift;
    private final boolean exactPrefix;
    private long halfReadyPairs; // One bit per pair; production ranks at most four runs.

    DenseDistanceOrder(long[] keys, long[] packed, long[] paired, int size, int runs, long variation) {
        this.keys = keys;
        this.packed = packed;
        this.paired = paired;
        this.size = size;
        this.runs = runs;
        int ordinalBits = Integer.SIZE - Integer.numberOfLeadingZeros(size - 1);
        this.ordinalMask = (1L << ordinalBits) - 1;
        this.prefixMask = ~ordinalMask;
        // Reclaim common high bits for the key without moving a varying bit into
        // the sign position. All words still have the same sign for Arrays.sort.
        this.shift = Math.min(ordinalBits, Long.numberOfLeadingZeros(variation) - 1);
        this.exactPrefix = ((variation << shift) & ordinalMask) == 0;
    }

    void rankRuns(int from, int to) {
        for (int run = from; run < to; run++) rankRun(run);
    }

    private void rankRun(int run) {
        int from = boundary(run), to = boundary(run + 1);
        long previous = 0;
        boolean sorted = true;
        for (int i = from; i < to; i++) {
            long key = keys[i];
            if (key < previous) sorted = false;
            previous = key;
            packed[i] = ((key << shift) & prefixMask) | i;
        }
        if (!sorted) {
            Arrays.sort(packed, from, to);
            if (!exactPrefix) refinePrefixes(from, to);
        }

        if ((run ^ 1) == runs) {
            System.arraycopy(packed, from, paired, from, to - from);
        } else if (secondInPair(run)) {
            int first = run & ~1;
            merge(packed, paired, boundary(first), boundary(first + 1), boundary(first + 2));
        }
    }

    private synchronized boolean secondInPair(int run) {
        // The first finisher publishes its slice through the monitor. No task
        // waits for a sibling, including when the coordinator runs the whole batch.
        long bit = 1L << (run >>> 1);
        halfReadyPairs ^= bit;
        return (halfReadyPairs & bit) == 0;
    }

    private void refinePrefixes(int from, int to) {
        // A shared prefix need not be an exact tie. Only revisit buckets with
        // inverted full keys; the primitive sort already ranked exact ties.
        int first = from;
        boolean inverted = false;
        for (int i = from + 1; i < to; i++) {
            long left = packed[i - 1], right = packed[i];
            if (((left ^ right) & prefixMask) != 0) {
                if (inverted) LongArrays.quickSort(packed, first, i, this);
                first = i;
                inverted = false;
            } else if (!inverted && keys[ordinal(left)] > keys[ordinal(right)]) {
                inverted = true;
            }
        }
        if (inverted) LongArrays.quickSort(packed, first, to, this);
    }

    static long squaredBits(double dx, double dy, double dz) {
        return Double.doubleToLongBits(dx * dx + dy * dy + dz * dz);
    }

    @Override public int compare(long left, long right) {
        int a = ordinal(left), b = ordinal(right);
        int byDistance = Long.compare(keys[a], keys[b]);
        return byDistance != 0 ? byDistance : Integer.compare(a, b);
    }

    private int ordinal(long word) {
        return (int) (word & ordinalMask);
    }

    private boolean leftFirst(long left, long right) {
        if (exactPrefix || ((left ^ right) & prefixMask) != 0) return left <= right;
        // The left run precedes the right run in encounter order.
        return keys[ordinal(left)] <= keys[ordinal(right)];
    }

    private int boundary(int run) {
        return (int) ((long) size * run / runs);
    }

    private void merge(long[] in, long[] out, int from, int mid, int to) {
        if (mid == to || leftFirst(in[mid - 1], in[mid])) {
            System.arraycopy(in, from, out, from, to - from);
            return;
        }
        int left = from, right = mid, dest = from;
        while (left < mid && right < to) {
            long a = in[left], b = in[right];
            if (leftFirst(a, b)) {
                out[dest++] = a;
                left++;
            } else {
                out[dest++] = b;
                right++;
            }
        }
        if (left < mid) System.arraycopy(in, left, out, dest, mid - left);
        else System.arraycopy(in, right, out, dest, to - right);
    }

    private long[] mergedOrder() {
        long[] in = paired, out = packed;
        for (int width = 2; width < runs; width *= 2) {
            if (width * 2 >= runs) {
                int mid = boundary(width);
                if (leftFirst(in[mid - 1], in[mid])) return in;
            }
            for (int run = 0; run < runs; run += width * 2) {
                int from = boundary(run);
                int mid = boundary(Math.min(run + width, runs));
                int to = boundary(Math.min(run + width * 2, runs));
                merge(in, out, from, mid, to);
            }
            long[] tmp = in;
            in = out;
            out = tmp;
        }
        return in;
    }

    /** After the join, apply destination-to-source order without retaining live objects. */
    void apply(Object[] values) {
        long[] order = mergedOrder();
        for (int start = 0; start < size; start++) {
            int from = ordinal(order[start]);
            if (from == start) continue;
            Object first = values[start];
            int dest = start;
            while (from != start) {
                values[dest] = values[from];
                order[dest] = dest;
                dest = from;
                from = ordinal(order[dest]);
            }
            values[dest] = first;
            order[dest] = dest;
        }
    }
}
