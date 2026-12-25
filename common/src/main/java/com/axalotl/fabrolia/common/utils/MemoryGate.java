package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.api.utils.AtomicMemoryStorage;
import com.google.common.collect.ImmutableMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemorySlot;
import net.minecraft.world.entity.ai.memory.MemoryStatus;

import java.util.Map;

/**
 * Memory conditions that all have to hold, in the order they are checked. The arrays are never
 * written after construction. The answer is read from the brain's live memory slots every time, so
 * there is nothing to keep in step with set, erase or expiry.
 */
public final class MemoryGate {

    /** The entry condition may change after it was read: keep asking the map itself. */
    public static final MemoryGate UNCACHEABLE = new MemoryGate(new MemoryModuleType<?>[0], new MemoryStatus[0]);

    /** Implemented on OneShot by its memory gate mixin. */
    public interface Gated {
        MemoryGate fabrolia$memoryGate();

        void fabrolia$memoryGate(MemoryGate gate);
    }

    /** Implemented on Brain: its slot array, or {@code null} when another map was installed. */
    public interface Slots {
        AtomicMemoryStorage fabrolia$memorySlots();
    }

    private final MemoryModuleType<?>[] types;
    private final MemoryStatus[] statuses;
    /** Registry ids of {@code types}, the indexes of an {@link AtomicMemoryStorage}. */
    private final int[] ids;

    public MemoryGate(MemoryModuleType<?>[] types, MemoryStatus[] statuses) {
        this.types = types;
        this.statuses = statuses;
        this.ids = new int[types.length];
        for (int i = 0; i < types.length; i++) ids[i] = BuiltInRegistries.MEMORY_MODULE_TYPE.getId(types[i]);
    }

    public MemoryModuleType<?>[] types() {
        return types;
    }

    public MemoryStatus[] statuses() {
        return statuses;
    }

    /**
     * {@code checkMemory} for each condition, stopping at the first that fails. An unpatched
     * brain's slots are indexed directly instead of through the map interface.
     */
    public boolean holds(Brain<?> brain) {
        if (brain.getClass() == Brain.class && BrainCompatibility.nativeBrainReads()
                && (Object) brain instanceof Slots own) {
            AtomicMemoryStorage storage = own.fabrolia$memorySlots();
            if (storage != null) return holds(storage);
        }
        for (int i = 0; i < types.length; i++) {
            if (!brain.checkMemory(types[i], statuses[i])) return false;
        }
        return true;
    }

    private boolean holds(AtomicMemoryStorage storage) {
        for (int i = 0; i < ids.length; i++) {
            MemorySlot<?> slot = storage.slot(ids[i]);
            if (slot == null) return false;
            MemoryStatus status = statuses[i];
            if (status != MemoryStatus.REGISTERED && slot.hasValue() != (status == MemoryStatus.VALUE_PRESENT)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether {@code oneShot.tryStart} is certain to answer {@code false} without any effect,
     * because a memory condition read before the first effect fails.
     */
    public static boolean rejects(OneShot<?> oneShot, LivingEntity body) {
        MemoryGate gate = oneShot instanceof Gated gated ? gated.fabrolia$memoryGate() : null;
        if (gate == null || !BrainCompatibility.nativeDeclarative()) return false;
        Brain<?> brain = body.getBrain();
        return brain.getClass() == Brain.class && !gate.holds(brain);
    }

    /** The gate of a behavior's or gate's entry condition, or {@link #UNCACHEABLE}. */
    public static MemoryGate of(Map<MemoryModuleType<?>, MemoryStatus> entryCondition) {
        if (!(entryCondition instanceof ImmutableMap)
                && !entryCondition.getClass().getName().startsWith("java.util.ImmutableCollections$")) {
            return UNCACHEABLE;
        }
        int size = entryCondition.size();
        MemoryModuleType<?>[] types = new MemoryModuleType<?>[size];
        MemoryStatus[] statuses = new MemoryStatus[size];
        int i = 0;
        for (var entry : entryCondition.entrySet()) {
            types[i] = entry.getKey();
            statuses[i++] = entry.getValue();
        }
        return new MemoryGate(types, statuses);
    }
}
