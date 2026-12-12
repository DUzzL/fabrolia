package com.axalotl.fabrolia.common.parallelised.utils;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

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
            var runs = new DenseDistanceOrder(keys, IntStream.range(0, size).toArray(), size, count, new long[size]);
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
            DenseDistanceOrder.apply(result, size, runs.merge(new int[size]));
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
        var runs = new DenseDistanceOrder(keys, IntStream.range(0, size).toArray(), size, 3, new long[size]);
        runs.rankRuns(2, 3);
        runs.rankRuns(0, 2);
        DenseDistanceOrder.apply(candidates, size, runs.merge(new int[size]));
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
        long[] keys = new long[capacity], packed = new long[capacity];
        int[] order = new int[capacity], scratch = new int[capacity];
        Point[] result = new Point[capacity];
        // The smaller pass leaves stale data in the inactive suffix of the reused buffers.
        for (int size : new int[]{capacity, 83}) {
            for (int i = 0; i < size; i++) {
                double x = interleaved[(i + size) % interleaved.length];
                result[i] = new Point(i, x, 0, 0);
                keys[i] = DenseDistanceOrder.squaredBits(x, 0, 0);
                order[i] = i;
            }
            Point[] vanilla = result.clone();
            Arrays.sort(vanilla, 0, size, Comparator.comparingDouble(p -> p.squaredDistance(0, 0, 0)));

            var runs = new DenseDistanceOrder(keys, order, size, runCount, packed);
            runs.rankRuns(3, runCount);
            runs.rankRuns(0, 3);
            DenseDistanceOrder.apply(result, size, runs.merge(scratch));

            assertArrayEquals(vanilla, result, "stable order and unchanged inactive suffix for size " + size);
        }
    }
}
