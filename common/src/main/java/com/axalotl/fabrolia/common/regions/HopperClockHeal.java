package com.axalotl.fabrolia.common.regions;

/** Duck on {@code HopperBlockEntity} ({@code FabroliaLithiumHopperSleepMixin}) to clamp Lithium's
 *  future failed-search stamps after a clock-domain change; see {@link BlockEntitySleepDomains#healSearchStamp}. */
public interface HopperClockHeal {
    void fabrolia$healSearchStamps(long evaluatorNow);
}
