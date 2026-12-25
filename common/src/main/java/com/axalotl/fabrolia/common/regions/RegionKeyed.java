package com.axalotl.fabrolia.common.regions;

/**
 * Duck interface implemented by {@code EntityMixin}: stores the entity's current region grid key
 * for O(1) index updates and per-epoch tick deduplication marks.
 */
public interface RegionKeyed {
    long NO_REGION = Long.MIN_VALUE;

    /** Flag bit meaning the entity has already ticked through the encoded token ({@link EpochDomain#tokenAfter}). */
    long UP_TO = 1L << 47;

    static boolean hasHadTick(long mark, long token) {
        if (mark == token) return true;
        if ((mark & UP_TO) == 0L) return false;
        long ahead = (mark ^ UP_TO) - token;
        return ahead >= 0L && ahead < MainClock.OVERLOAD_LAG;
    }

    long fabrolia$getRegionKey();

    void fabrolia$setRegionKey(long key);

    /** Deduplicates region dispatch so an entity moved across regions cannot tick twice in one epoch. */
    boolean fabrolia$tryMarkRegionTick(long token);

    /** Atomically CAS-moves a tick mark from {@code expectedFrom} to {@code newToken} across an island merge. */
    // Must be CAS, not read then mark: marking a never-ticked entity would drop a tick it is owed.
    boolean fabrolia$carryRegionTickMark(long expectedFrom, long newToken);
}
