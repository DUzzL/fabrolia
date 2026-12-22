package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;

import java.util.Arrays;
import java.util.Comparator;
import java.util.Spliterator;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/** Rank the full candidate set before AcquirePoi limits it to five path targets. */
public final class PathPoiOrder {
    private static final int RUNS = 4;
    private static final int MIN_CANDIDATES = 2048;

    private PathPoiOrder() {}

    public static <T> Stream<Pair<T, BlockPos>> closestFirst(Stream<Pair<T, BlockPos>> candidates,
            Comparator<? super Pair<T, BlockPos>> comparator, BlockPos center, RegionWorkerThread owner) {
        // As with Stream.sorted, traversing the input (including retry filters and ticket
        // predicates) must wait for a terminal operation. Never feed the stream to a worker.
        return StreamSupport.<Pair<T, BlockPos>>stream(() -> {
            @SuppressWarnings("unchecked")
            Pair<T, BlockPos>[] pairs = candidates.toArray(Pair[]::new);
            if (pairs.length >= MIN_CANDIDATES && Thread.currentThread() == owner
                    && owner.allowsParallelCalculations() && rank(pairs, center, owner)) {
                return Arrays.spliterator(pairs);
            }
            Arrays.sort(pairs, comparator);
            return Arrays.spliterator(pairs);
        }, Spliterator.ORDERED | Spliterator.SIZED | Spliterator.SUBSIZED | Spliterator.IMMUTABLE, false)
                .onClose(candidates::close);
    }

    private static boolean rank(Pair<?, BlockPos>[] pairs, BlockPos center, RegionWorkerThread owner) {
        int size = pairs.length;
        long[] keys = new long[size];
        long any = 0, all = -1;
        boolean sorted = true;
        for (int i = 0; i < size; i++) {
            BlockPos pos = pairs[i].getSecond();
            if (pos.getClass() != BlockPos.class) return false;
            long key = Double.doubleToLongBits(pos.distSqr(center));
            if (i != 0 && key < keys[i - 1]) sorted = false;
            keys[i] = key;
            any |= key;
            all &= key;
        }
        if (sorted) return true;
        var order = new DenseDistanceOrder(keys, new long[size], new long[size], size, RUNS, any ^ all);
        if (!owner.tryCalculatePath(RUNS, 1, order::rankRuns)) return false;
        order.apply(pairs);
        return true;
    }
}
