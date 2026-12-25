package com.axalotl.fabrolia.common.parallelised.utils;

import java.util.concurrent.atomic.LongAdder;

/**
 * Global movement/tracker-change counter to short-circuit VMP's {@code NearbyEntityTracking.tick0}
 * when all dimensions are quiet (VMP does not expose a back-reference from tracking to level).
 */
public final class FabroliaTrackingDirtyFlag {
    private static final LongAdder COUNTER = new LongAdder();

    static {
        COUNTER.increment();
    }

    private FabroliaTrackingDirtyFlag() {}

    public static void markDirty() { COUNTER.increment(); }

    public static long current() { return COUNTER.sum(); }
}
