package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;

import java.util.function.LongPredicate;

/** The first ticket-level answer for each chunk visited by one region task. */
final class EntityChunkGate {
    private static final int WORD_SHIFT = RegionGrid.DEFAULT_SHIFT;
    private static final int COORD_MASK = (1 << WORD_SHIFT) - 1;

    private final long regionKey;
    private final boolean useWord;
    private long known;
    private long ticking;
    private Long2ByteOpenHashMap spill;

    EntityChunkGate(int regionShift, long regionKey) {
        this.regionKey = regionKey;
        useWord = regionShift == WORD_SHIFT;
    }

    /** {@code currentKey} is the grid key of {@code packed}, not the entity's captured region. */
    boolean permits(long packed, long currentKey, LongPredicate read) {
        if (!useWord || currentKey != regionKey) {
            return permitsSpill(packed, read);
        }
        int x = (int) packed & COORD_MASK;
        int z = (int) (packed >>> 32) & COORD_MASK;
        long bit = 1L << (x | (z << WORD_SHIFT));
        if ((known & bit) != 0) return (ticking & bit) != 0;

        // The resolver can reenter. Update only this bit, after it returns, so
        // the outer result wins for this chunk and preserves other nested writes.
        boolean result = read.test(packed);
        ticking = result ? ticking | bit : ticking & ~bit;
        known |= bit;
        return result;
    }

    private boolean permitsSpill(long packed, LongPredicate read) {
        byte answer = spill == null ? 0 : spill.get(packed);
        if (answer != 0) return answer == 1;

        boolean result = read.test(packed);
        // A nested query may already have allocated the spill while we resolved.
        if (spill == null) spill = new Long2ByteOpenHashMap();
        spill.put(packed, result ? (byte) 1 : (byte) 2);
        return result;
    }
}
