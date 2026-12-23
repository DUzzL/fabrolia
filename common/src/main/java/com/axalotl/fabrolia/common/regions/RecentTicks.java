package com.axalotl.fabrolia.common.regions;

/** A set of ticks which remembers the 64 up to the latest one added. Its owner guards it. */
final class RecentTicks {
    private static final long NONE = Long.MIN_VALUE;

    private long latest = NONE;
    /** Bit i stands for tick {@code latest - i}. */
    private long bits;

    void add(long tick) {
        if (tick == NONE) return;
        if (latest == NONE || tick - latest >= Long.SIZE) {
            latest = tick;
            bits = 1L;
            return;
        }
        if (tick > latest) {
            bits <<= tick - latest;
            latest = tick;
        }
        long back = latest - tick;
        if (back < Long.SIZE) bits |= 1L << back;
    }

    boolean contains(long tick) {
        if (latest == NONE || tick == NONE) return false;
        long back = latest - tick;
        return back >= 0L && back < Long.SIZE && (bits & 1L << back) != 0L;
    }

    /** Whether the tick was in the set, which it leaves. */
    boolean remove(long tick) {
        if (!contains(tick)) return false;
        bits &= ~(1L << latest - tick);
        return true;
    }

    void clear() {
        latest = NONE;
        bits = 0L;
    }
}
