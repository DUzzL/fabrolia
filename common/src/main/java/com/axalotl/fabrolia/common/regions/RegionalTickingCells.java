package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.utils.IslandReadGuards;
import com.axalotl.fabrolia.common.utils.VisibleChunkReadSnapshot;
import it.unimi.dsi.fastutil.longs.LongList;
import net.minecraft.server.level.ChunkLevel;

import java.util.Arrays;
import java.util.function.IntPredicate;
import java.util.function.LongConsumer;

/** Visit the entity-ticking keys of an immutable simulation cut in island encounter order. */
public final class RegionalTickingCells {
    private static final int SHIFT = RegionGrid.DEFAULT_SHIFT;

    private RegionalTickingCells() {}

    /** Prepare disjoint cells of a large island, not world callbacks. The owner
     * still enters the actual holder lookup for every key, including misses. */
    public static boolean tryForEach(CompletedChunkLevels levels, NaturalSpawnChunks.OwnedCells cells,
                                     int shift, VisibleChunkReadSnapshot<?> snapshot, LongConsumer visitOnOwner) {
        if (shift != SHIFT) return false;
        LongList ordered = cells.ordered();
        int count = ordered.size();
        // Only the stock threshold is pure. With a transformed ChunkLevel,
        // keep predicate calls on the owner, interleaved with the live visits.
        if (snapshot != null && count >= 64 && count <= 512 && IslandReadGuards.unmodifiedThreshold()
                && Thread.currentThread() instanceof RegionWorkerThread owner && owner.allowsParallelCalculations()) {
            Batch batch = owner.idleTickingCells;
            owner.idleTickingCells = null;
            if (batch == null || batch.masks.length < count) batch = new Batch(count);
            try {
                if (batch.run(owner, levels, ordered, snapshot, visitOnOwner)) return true;
            } finally {
                // The calculation pool physically joins on failure as well as success.
                Arrays.fill(batch.holders, 0, count * 64, null);
                owner.idleTickingCells = batch;
            }
        }
        return tryForEach(levels, cells, shift, visitOnOwner);
    }

    static final class Batch {
        final long[] masks;
        final Object[] holders;

        Batch(int count) {
            masks = new long[Integer.highestOneBit(count - 1) << 1];
            holders = new Object[masks.length * 64];
        }

        private static long key(long cell, int bit) {
            return CompletedChunkLevels.pack(((int) cell << SHIFT) + (bit & 7),
                    ((int) (cell >>> 32) << SHIFT) + (bit >>> 3));
        }

        boolean run(RegionWorkerThread owner, CompletedChunkLevels levels, LongList cells,
                    VisibleChunkReadSnapshot<?> snapshot, LongConsumer visit) {
            int count = cells.size();
            int runs = Math.min(4, count / 32);
            if (!owner.tryPrepareHolderRanges(runs, (start, end) -> {
                var reader = levels.reader();
                for (int i = start * count / runs, stop = end * count / runs; i < stop; i++) {
                    long cell = cells.getLong(i);
                    long mask = masks[i] = reader.tickingMask(cell);
                    for (; mask != 0; mask &= mask - 1) {
                        int bit = Long.numberOfTrailingZeros(mask);
                        holders[i * 64 + bit] = snapshot.probe(key(cell, bit));
                    }
                }
            })) return false;
            for (int i = 0; i < count; i++) {
                long cell = cells.getLong(i);
                for (long mask = masks[i]; mask != 0; mask &= mask - 1) {
                    int bit = Long.numberOfTrailingZeros(mask);
                    long key = key(cell, bit);
                    // The native lookup checks both map and snapshot identity. A promotion
                    // or a nested visit can displace the hint, never make a stale answer valid.
                    owner.visibleMemoSnapshot = snapshot;
                    owner.visibleMemoKey = key;
                    owner.visibleMemoValue = holders[i * 64 + bit];
                    visit.accept(key);
                }
            }
            return true;
        }
    }

    /** False leaves the caller's original traversal untouched, with no visited keys. */
    public static boolean tryForEach(CompletedChunkLevels levels, NaturalSpawnChunks.OwnedCells cells,
                                     int shift, LongConsumer visitOnOwner) {
        return tryForEach(levels, cells, shift, ChunkLevel::isEntityTicking, visitOnOwner);
    }

    static boolean tryForEach(CompletedChunkLevels levels, NaturalSpawnChunks.OwnedCells cells,
                              int shift, IntPredicate include, LongConsumer visitOnOwner) {
        if (shift != SHIFT) return false;
        LongList ordered = cells.ordered();
        CompletedChunkLevels.Reader reader = levels.reader();
        for (int i = 0, size = ordered.size(); i < size; i++) {
            reader.forEachInCell(ordered.getLong(i), include, visitOnOwner);
        }
        return true;
    }
}
