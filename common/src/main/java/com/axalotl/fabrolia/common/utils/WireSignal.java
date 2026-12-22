package com.axalotl.fabrolia.common.utils;

/**
 * This thread's {@code RedstoneWireBlock.shouldSignal}: false while it looks for the power around a wire,
 * so that no wire counts as a source.
 */
public final class WireSignal {

    private static final ThreadLocal<boolean[]> SUPPRESSED = ThreadLocal.withInitial(() -> new boolean[1]);

    private WireSignal() {
    }

    public static boolean get() {
        return !SUPPRESSED.get()[0];
    }

    public static void set(boolean shouldSignal) {
        SUPPRESSED.get()[0] = !shouldSignal;
    }
}
