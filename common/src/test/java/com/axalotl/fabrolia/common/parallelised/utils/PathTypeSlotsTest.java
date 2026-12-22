package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.world.level.pathfinder.PathType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class PathTypeSlotsTest {
    private final PathTypeSlots slots = new PathTypeSlots(new long[1], new PathType[1]);

    private PathType read(long key) {
        return slots.get(0, key, slots.beginRead(0));
    }

    @Test void collidingFillCannotPairOnePositionWithTheOtherType() {
        long first = slots.beginRead(0);
        slots.publish(0, 41, slots.beginRead(0), PathType.WATER);
        slots.publish(0, 19, first, PathType.BLOCKED);
        assertNull(read(19));
        assertSame(PathType.WATER, read(41));
        long reader = slots.beginRead(0);
        slots.publish(0, 19, reader, PathType.BLOCKED);
        assertNull(slots.get(0, 19, reader));
        assertNull(read(41));
        assertSame(PathType.BLOCKED, read(19));
    }

    @Test void invalidateDuringAnEmptySlotFillPreventsStaleRepopulation() {
        long filling = slots.beginRead(0);
        slots.invalidate(0, 0);
        slots.invalidate(0, 0);
        slots.publish(0, 0, filling, PathType.WATER);
        assertNull(read(0));
        slots.publish(0, 0, slots.beginRead(0), PathType.OPEN);
        assertSame(PathType.OPEN, read(0));
        slots.invalidate(0, 0);
        assertNull(read(0));
    }

    @Test void invalidateDuringACollidingFillPreservesTheUnrelatedEntry() {
        slots.publish(0, -1, slots.beginRead(0), PathType.BLOCKED);
        long filling = slots.beginRead(0);
        slots.invalidate(0, 72);
        slots.publish(0, 72, filling, PathType.WATER);
        assertNull(read(72));
        assertSame(PathType.BLOCKED, read(-1));
    }
}
