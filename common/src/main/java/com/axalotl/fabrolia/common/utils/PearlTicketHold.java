package com.axalotl.fabrolia.common.utils;

/**
 * Pure policy for holding an {@code ENDER_PEARL} ticket at zero ticks left.
 * On region workers, pearl renewals are deferred to Main and can miss vanilla's 2-purge
 * margin, causing a one-way freeze. Holding at zero while a live pearl sits in the chunk
 * lets it self-heal once the renewal lands; {@link #HOLD_BUDGET} bounds wedged pearls.
 */
public final class PearlTicketHold {

    /** Max consecutive suppressed purge passes per ticket (~5 min at 20 TPS). */
    public static final int HOLD_BUDGET = 6000;

    private PearlTicketHold() {}

    /** True to suppress this purge's decrement and keep the ticket alive at 0. */
    public static boolean shouldHold(boolean regionsActive, long ticksLeft,
                                     boolean livePearlInChunk, int suppressedSoFar) {
        return regionsActive
                && ticksLeft <= 0
                && livePearlInChunk
                && suppressedSoFar < HOLD_BUDGET;
    }
}
