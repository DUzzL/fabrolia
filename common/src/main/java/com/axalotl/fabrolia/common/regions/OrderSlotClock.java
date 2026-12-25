package com.axalotl.fabrolia.common.regions;

/**
 * Wall-time deadline grid published by Main and sampled by islands at unit admission (one slot = one
 * tick period). Global sprint drops the wall grid and assigns one shared slot per Main frame.
 * On Main's clock (the default), units use game ticks ({@link OrderIds#islandSlot}) and this grid
 * serves write-landing boundaries and traces.
 */
final class OrderSlotClock {
    static final long SLOT_NANOS = 50_000_000L;
    record Frame(long slot, long originNanos, long offset, boolean sprinting, int serverTick, long slotNanos) {
        long wallSlot(long now) {
            return sprinting ? slot : Math.max(slot, project(originNanos, offset, now, slotNanos));
        }

        long islandSlot(long previous, long deadline, long now) {
            if (sprinting) return Math.max(previous, slot);
            long wall = wallSlot(now);
            long projected = project(originNanos, offset, deadline, slotNanos);
            // Clamp stale deadlines to wall - 2 and early releases to wall + 1.
            long bounded = Math.clamp(projected, Math.max(0, wall - 2), wall + 1);
            return Math.max(previous, bounded);
        }
    }

    private volatile Frame frame;

    Frame frame() {
        return frame;
    }

    void publish(long deadline, boolean sprinting, int serverTick) {
        publish(deadline, sprinting, serverTick, SLOT_NANOS, deadline);
    }

    void publish(long deadline, boolean sprinting, int serverTick, long slotNanos) {
        publish(deadline, sprinting, serverTick, slotNanos, deadline);
    }

    void publish(long deadline, boolean sprinting, int serverTick, long slotNanos, long now) {
        Frame previous = frame;
        if (slotNanos <= 0) slotNanos = previous == null ? SLOT_NANOS : previous.slotNanos();
        long origin = previous == null ? deadline : previous.originNanos();
        long offset = previous == null ? 0 : previous.offset();
        long slot;
        if (previous == null) {
            slot = 0;
        } else if (sprinting) {
            // Start lockstep past any island's wall + 1 slot.
            slot = previous.wallSlot(now) + 1;
            slotNanos = previous.slotNanos();
        } else if (previous.slotNanos() != slotNanos) {
            // Rate change starts a new grid from the current wall slot.
            slot = Math.max(previous.slot() + 1, previous.wallSlot(now));
            origin = deadline;
            offset = slot;
        } else if (previous.sprinting()) {
            slot = previous.slot() + 1;
            offset += slot - project(origin, offset, deadline, slotNanos);
        } else {
            slot = Math.max(previous.slot(), project(origin, offset, Math.max(deadline, now), slotNanos));
        }
        frame = new Frame(slot, origin, offset, sprinting, serverTick, slotNanos);
    }

    private static long project(long origin, long offset, long instant, long slotNanos) {
        return Math.floorDiv(instant - origin, slotNanos) + offset;
    }
}
