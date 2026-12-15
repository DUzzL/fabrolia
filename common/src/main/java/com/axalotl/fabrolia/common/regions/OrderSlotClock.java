package com.axalotl.fabrolia.common.regions;

/**
 * Main publishes a deadline grid; an island samples it at unit admission. One slot is one tick
 * period of the running tick rate, so every count in slots (admission delay, maximum age, the
 * island clamp, detector epochs) is a count of ticks at any rate.
 *
 * <p>Slots follow wall time on that grid, not Main's frame count. A Main frame that starts late
 * takes the slot of its start time, and an island takes the slot of its own deadline, bounded
 * by the wall slot at its start. A slow or stalled Main therefore does not put several units of
 * one island into one slot. Islands whose deadlines lie at different phases of the period can take
 * adjacent slots for one tick of their clocks (README limit 2). Global sprint has no wall grid: one
 * slot per Main frame, shared by every island, starting after any slot an island could have taken.
 *
 * <p>On Main's clock (the default) island units and detector epochs use game ticks instead
 * ({@link OrderIds#islandSlot}); the grid then serves write landing's boundaries and traces.
 */
final class OrderSlotClock {
    static final long SLOT_NANOS = 50_000_000L;
    record Frame(long slot, long originNanos, long offset, boolean sprinting, int serverTick, long slotNanos) {
        /** The wall slot at {@code now}; never before this frame's slot. */
        long wallSlot(long now) {
            return sprinting ? slot : Math.max(slot, project(originNanos, offset, now, slotNanos));
        }

        long islandSlot(long previous, long deadline, long now) {
            if (sprinting) return Math.max(previous, slot);
            long wall = wallSlot(now);
            long projected = project(originNanos, offset, deadline, slotNanos);
            // A stale deadline (thaw, overload re-anchor) counts as at most two slots old; a
            // unit released just ahead of its deadline may be one slot ahead of the wall.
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

    /**
     * {@code slotNanos} is the tick period that advanced the deadline to this frame, {@code now}
     * the time the frame starts (at or after its deadline).
     */
    void publish(long deadline, boolean sprinting, int serverTick, long slotNanos, long now) {
        Frame previous = frame;
        if (slotNanos <= 0) slotNanos = previous == null ? SLOT_NANOS : previous.slotNanos();
        long origin = previous == null ? deadline : previous.originNanos();
        long offset = previous == null ? 0 : previous.offset();
        long slot;
        if (previous == null) {
            slot = 0;
        } else if (sprinting) {
            // The first sprint frame continues one slot after the wall slot the grid has reached:
            // an island may already hold that next slot (islandSlot admits up to the wall + 1),
            // and every island must share the first lockstep frame.
            slot = previous.wallSlot(now) + 1;
            slotNanos = previous.slotNanos();
        } else if (previous.slotNanos() != slotNanos) {
            // A tick rate change starts a new grid at this deadline, numbered on from the
            // wall slot the old grid has reached.
            slot = Math.max(previous.slot() + 1, previous.wallSlot(now));
            origin = deadline;
            offset = slot;
        } else if (previous.sprinting()) {
            slot = previous.slot() + 1;
            // Keep the physical grid's phase and shift only its numbering.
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
