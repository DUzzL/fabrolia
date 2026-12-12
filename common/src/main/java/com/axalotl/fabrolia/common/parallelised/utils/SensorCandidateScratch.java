package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Internal snapshot storage shared by the nearest-living and nearest-item sensors. */
public final class SensorCandidateScratch {
    private static final int MAX_RETAINED = 256;
    private static final Object[] EMPTY = {};
    // Null while borrowed: a coordinate or sensor hook can tick another sensor on this thread.
    private static final ThreadLocal<Object[]> IDLE = ThreadLocal.withInitial(() -> EMPTY);
    private static final FastBitRadixSort SORTER = new FastBitRadixSort();

    private SensorCandidateScratch() {}

    @FunctionalInterface
    public interface SortedAction<B extends LivingEntity, R> {
        R apply(Object[] candidates, int size, ServerLevel level, B body);
    }

    /** The action must not retain the array. Only its first {@code size} elements are candidates. */
    public static <B extends LivingEntity, R> R withSortedSnapshot(
            List<?> list, boolean ownsList, ServerLevel level, B body, SortedAction<B, R> action) {
        // A fresh vanilla query builds an ArrayList. Do not expose scratch or add list
        // observations to provider results or modded implementations (including subclasses).
        if (ownsList && list.getClass() == ArrayList.class) {
            int size = list.size();
            if (size <= MAX_RETAINED) {
                Object[] scratch = IDLE.get();
                if (scratch != null) {
                    if (scratch.length < size) scratch = new Object[size];
                    IDLE.set(null);
                    try {
                        Object[] snapshot = list.toArray(scratch);
                        return sortAndApply(snapshot, snapshot == scratch ? size : snapshot.length, level, body, action);
                    } finally {
                        Arrays.fill(scratch, 0, size, null);
                        IDLE.set(scratch);
                    }
                }
            }
        }
        Object[] snapshot = list.toArray();
        return sortAndApply(snapshot, snapshot.length, level, body, action);
    }

    private static <B extends LivingEntity, R> R sortAndApply(
            Object[] candidates, int size, ServerLevel level, B body, SortedAction<B, R> action) {
        SORTER.sort(candidates, size, body.position());
        return action.apply(candidates, size, level, body);
    }
}
