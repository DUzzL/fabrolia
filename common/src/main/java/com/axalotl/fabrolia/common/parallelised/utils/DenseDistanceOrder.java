package com.axalotl.fabrolia.common.parallelised.utils;

import it.unimi.dsi.fastutil.ints.IntArrays;
import it.unimi.dsi.fastutil.ints.IntComparator;

import java.util.Arrays;

/**
 * Independent runs over exact distance keys and encounter ordinals captured by
 * the owner. Helpers only write disjoint slices of packed and order. The owner
 * merges after the physical join, before applying the permutation to live objects.
 */
final class DenseDistanceOrder implements IntComparator {
    private final long[] keys, packed;
    private final long ordinalMask;
    private final int[] order;
    private final int size, runs;

    DenseDistanceOrder(long[] keys, int[] order, int size, int runs, long[] packed) {
        this.keys = keys;
        this.packed = packed;
        this.ordinalMask = (1L << (Integer.SIZE - Integer.numberOfLeadingZeros(size - 1))) - 1;
        this.order = order;
        this.size = size;
        this.runs = runs;
    }

    void rankRuns(int from, int to) {
        for (int run = from; run < to; run++) rankRun(run);
    }

    private void rankRun(int run) {
        int from = boundary(run), to = boundary(run + 1);
        // Squared distances are non-negative, including canonical NaN. Sort
        // primitive words, not indirect comparator calls. The ordinal gives
        // exact ties their encounter order even with an unstable primitive sort.
        long previous = 0;
        boolean sorted = true;
        for (int i = from; i < to; i++) {
            long key = keys[i];
            if (key < previous) sorted = false;
            previous = key;
            packed[i] = (key & ~ordinalMask) | i;
        }
        if (sorted) return;
        Arrays.sort(packed, from, to);
        // Distinct doubles may share the same prefix. Refine only buckets
        // with a real inversion, never approximate or round a distance.
        int first = from;
        boolean inverted = false;
        for (int i = from; i < to; i++) {
            int index = (int) (packed[i] & ordinalMask);
            order[i] = index;
            if (((packed[first] ^ packed[i]) & ~ordinalMask) != 0) {
                if (inverted) IntArrays.quickSort(order, first, i, this);
                first = i;
                inverted = false;
            } else if (i > first && keys[order[i - 1]] > keys[index]) {
                inverted = true;
            }
        }
        if (inverted) IntArrays.quickSort(order, first, to, this);
    }

    static long squaredBits(double dx, double dy, double dz) {
        return Double.doubleToLongBits(dx * dx + dy * dy + dz * dz);
    }

    @Override public int compare(int left, int right) {
        int byDistance = Long.compare(keys[left], keys[right]);
        return byDistance != 0 ? byDistance : Integer.compare(left, right);
    }

    private int boundary(int run) {
        return (int) ((long) size * run / runs);
    }

    int[] merge(int[] scratch) {
        int[] in = order, out = scratch;
        for (int width = 1; width < runs; width *= 2) {
            for (int run = 0; run < runs; run += width * 2) {
                int from = boundary(run);
                int mid = boundary(Math.min(run + width, runs));
                int to = boundary(Math.min(run + width * 2, runs));
                if (mid == to || compare(in[mid - 1], in[mid]) <= 0) {
                    System.arraycopy(in, from, out, from, to - from);
                    continue;
                }
                int left = from, right = mid, dest = from;
                while (left < mid && right < to) {
                    out[dest++] = compare(in[left], in[right]) <= 0 ? in[left++] : in[right++];
                }
                if (left < mid) System.arraycopy(in, left, out, dest, mid - left);
                else System.arraycopy(in, right, out, dest, to - right);
            }
            int[] tmp = in;
            in = out;
            out = tmp;
        }
        return in;
    }

    /** Apply destination-to-source order in place without retaining any entity references. */
    static void apply(Object[] values, int size, int[] order) {
        for (int start = 0; start < size; start++) {
            int from = order[start];
            if (from == start) continue;
            Object first = values[start];
            int dest = start;
            while (from != start) {
                values[dest] = values[from];
                order[dest] = dest;
                dest = from;
                from = order[dest];
            }
            values[dest] = first;
            order[dest] = dest;
        }
    }
}
