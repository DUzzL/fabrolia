package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongList;
import net.minecraft.server.level.ChunkLevel;

import java.util.function.IntPredicate;
import java.util.function.LongConsumer;

/** Visit the entity-ticking keys of an immutable simulation cut in island encounter order. */
public final class RegionalTickingCells {
    private static final int SHIFT = RegionGrid.DEFAULT_SHIFT;

    private RegionalTickingCells() {}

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
