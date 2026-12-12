package com.axalotl.fabrolia.common.parallelised.utils;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class DenseDistanceOrderTest {
    private record Point(int encounter, double x, double y, double z) {
        double squaredDistance(double tx, double ty, double tz) {
            double dx = x - tx, dy = y - ty, dz = z - tz;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    @Test
    void unevenRunsKeepVanillaEncounterOrderAcrossEqualDistances() throws Exception {
        var points = new ArrayList<Point>();
        for (int i = 0; i < 2051; i++) {
            double x = switch (i % 7) {
                case 0 -> Double.NaN;
                case 1 -> Double.POSITIVE_INFINITY;
                case 2 -> Double.NEGATIVE_INFINITY;
                case 3 -> -0.0;
                default -> (i * 13) % 17 - 8;
            };
            points.add(new Point(i, x, i % 3, -(i % 4)));
        }
        // Equal finite keys, as well as infinities and canonical NaNs, cross every batch.
        points.set(3, new Point(3, -0.0, 0, 0));
        points.set(1789, new Point(1789, 0.0, 0, 0));
        double tx = 0, ty = -3, tz = 5;
        var vanilla = new ArrayList<>(points);
        vanilla.sort(Comparator.comparingDouble(p -> p.squaredDistance(tx, ty, tz)));
        int size = points.size();
        var keys = new long[size];
        for (int i = 0; i < size; i++) {
            Point p = points.get(i);
            keys[i] = DenseDistanceOrder.squaredBits(p.x() - tx, p.y() - ty, p.z() - tz);
        }
        for (int count : List.of(2, 3, 4, 5)) {
            var runs = ranking(keys, new long[size], new long[size], size, count);
            var tasks = new ArrayList<FutureTask<Void>>(count);
            for (int i = count - 1; i >= 0; i--) {
                int run = i;
                var task = new FutureTask<Void>(() -> runs.rankRuns(run, run + 1), null);
                tasks.add(task);
                Thread.ofPlatform().daemon().start(task);
            }
            for (var task : tasks) task.get(5, TimeUnit.SECONDS);
            Object[] result = Arrays.copyOf(points.toArray(), size + 1);
            Object tail = new Object();
            result[size] = tail;
            runs.apply(result);
            assertArrayEquals(vanilla.toArray(), Arrays.copyOf(result, size), "stable order for " + count + " ranges");
            assertSame(tail, result[size]);
        }
    }

    @Test
    void allCandidatesAtTheSameDistanceRemainInOrder() {
        Object[] candidates = {"a", "b", "c", "d", "e", "f", "g"};
        int size = candidates.length;
        var keys = new long[size];
        for (int i = 0; i < size; i++) keys[i] = DenseDistanceOrder.squaredBits(i % 2 == 0 ? 1 : -1, 0, 0);
        var runs = ranking(keys, new long[size], new long[size], size, 3);
        runs.rankRuns(2, 3);
        runs.rankRuns(0, 2);
        runs.apply(candidates);
        assertEquals(List.of("a", "b", "c", "d", "e", "f", "g"), Arrays.asList(candidates));
    }

    @Test
    void lowBitDistanceDifferencesAndExactTiesMatchVanillaWithReusedBuffers() {
        double next = Math.nextUp(1.0);
        double overflow = 0x1.0p512;
        double huge = Math.nextDown(overflow);
        double negativeNaN = Double.longBitsToDouble(0xfff8_0000_0000_0001L);
        // The near-one and near-overflow squares differ in only a few low bits.
        // Interleave larger keys, smaller keys and distinct points with identical keys.
        double[] interleaved = {
                Math.nextUp(next), Double.NaN, -next, huge, overflow,
                -1.0, -huge, 0x1.0p-537, next, Math.nextDown(huge),
                Double.NEGATIVE_INFINITY, -0.0, negativeNaN, 1.0, 0.0
        };
        int capacity = 257;
        int runCount = 5;
        long[] keys = new long[capacity], packed = new long[capacity], paired = new long[capacity];
        Point[] result = new Point[capacity];
        // The smaller pass leaves stale data in the inactive suffix of the reused buffers.
        for (int size : new int[]{capacity, 83}) {
            for (int i = 0; i < size; i++) {
                double x = interleaved[(i + size) % interleaved.length];
                result[i] = new Point(i, x, 0, 0);
                keys[i] = DenseDistanceOrder.squaredBits(x, 0, 0);
            }
            Point[] vanilla = result.clone();
            Arrays.sort(vanilla, 0, size, Comparator.comparingDouble(p -> p.squaredDistance(0, 0, 0)));

            var runs = ranking(keys, packed, paired, size, runCount);
            runs.rankRuns(3, runCount);
            runs.rankRuns(0, 3);
            runs.apply(result);

            assertArrayEquals(vanilla, result, "stable order and unchanged inactive suffix for size " + size);
        }
    }

    @Test
    void descendingFiniteKeysInTheLastPrefixOfEachRunAreRefinedBeforeMerging() {
        double base = 4.0, next = Math.nextUp(base), far = Math.nextUp(next);
        // Zero makes the high key bits vary; the three near-16 squares differ
        // only in the bottom three bits occupied by ordinals.
        double[] x = {0, far, next, base, 3, far, next, base};
        int size = x.length;
        var points = new Point[size];
        var keys = new long[size];
        for (int i = 0; i < size; i++) {
            points[i] = new Point(i, x[i], 0, 0);
            keys[i] = DenseDistanceOrder.squaredBits(x[i], 0, 0);
        }
        Point[] vanilla = points.clone();
        Arrays.sort(vanilla, Comparator.comparingDouble(p -> p.squaredDistance(0, 0, 0)));

        var runs = ranking(keys, new long[size], new long[size], size, 2);
        runs.rankRuns(1, 2);
        runs.rankRuns(0, 1);
        runs.apply(points);

        assertArrayEquals(vanilla, points);
    }

    @Test
    void exactKeysWithACommonPrefixMergeStablyRegardlessOfWhichRunFinishesFirst() {
        int size = 2051;
        var points = new Point[size];
        var keys = new long[size];
        for (int i = 0; i < size; i++) {
            // Squared distances all lie in [16, 32); shifting the common bits
            // can set the sign on every packed word without changing their order.
            int y = i % 4, z = (i / 3) % 2;
            points[i] = new Point(i, 4, y, z);
            keys[i] = DenseDistanceOrder.squaredBits(4, y, z);
        }
        Point[] vanilla = points.clone();
        Arrays.sort(vanilla, Comparator.comparingDouble(p -> p.squaredDistance(0, 0, 0)));

        var runs = ranking(keys, new long[size], new long[size], size, 4);
        runs.rankRuns(1, 2);
        runs.rankRuns(2, 3);
        runs.rankRuns(0, 1);
        runs.rankRuns(3, 4);
        runs.apply(points);

        assertArrayEquals(vanilla, points);
    }

    private static DenseDistanceOrder ranking(long[] keys, long[] packed, long[] paired, int size, int runs) {
        long variation = 0;
        for (int i = 1; i < size; i++) variation |= keys[0] ^ keys[i];
        return new DenseDistanceOrder(keys, packed, paired, size, runs, variation);
    }
}
