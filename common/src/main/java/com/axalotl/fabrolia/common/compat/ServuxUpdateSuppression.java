package com.axalotl.fabrolia.common.compat;

/**
 * This thread's Servux {@code servux_preventBlockUpdates} flag: true only while this thread pastes or fills
 * an area, so other islands in the same dimension keep their block drops and {@code onPlace} updates.
 */
public final class ServuxUpdateSuppression {

    private static final ThreadLocal<boolean[]> PREVENT = ThreadLocal.withInitial(() -> new boolean[1]);

    private ServuxUpdateSuppression() {
    }

    public static boolean get() {
        return PREVENT.get()[0];
    }

    public static void set(boolean prevent) {
        PREVENT.get()[0] = prevent;
    }
}
