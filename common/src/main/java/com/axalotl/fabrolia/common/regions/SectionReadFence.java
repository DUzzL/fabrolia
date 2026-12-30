package com.axalotl.fabrolia.common.regions;

/** Lithium can rebuild a section's counters on the first read after a tag rebind. */
public final class SectionReadFence {
    private static final Object[] LOCKS = new Object[64];
    static {
        for (int i = 0; i < LOCKS.length; i++) LOCKS[i] = new Object();
    }

    private SectionReadFence() {}

    public static boolean reading() {
        return Thread.currentThread() instanceof RegionWorkerThread worker && worker.islandDispatchInFlight;
    }

    /** Recounting can look up the same section's data again. Both calls must use the section, not its data. */
    public static Object lock(Object section) {
        return LOCKS[System.identityHashCode(section) & (LOCKS.length - 1)];
    }

    public static void rebind(Runnable action) {
        rebind(0, action);
    }

    // Only the rebind takes more than one stripe, and always in the same order.
    private static void rebind(int index, Runnable action) {
        if (index == LOCKS.length) {
            action.run();
        } else {
            synchronized (LOCKS[index]) {
                rebind(index + 1, action);
            }
        }
    }
}
