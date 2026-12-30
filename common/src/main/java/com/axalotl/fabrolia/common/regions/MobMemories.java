package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.utils.PathDoorAccess;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemorySlot;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.BiConsumer;

/** Brain slots change in place. Keep the same slot identities for the owner and copy only occupied values. */
public interface MobMemories {
    void fabrolia$bindMind(LivingEntity owner);
    void fabrolia$publishSlots();
    void fabrolia$clearSlots();
    boolean fabrolia$readsPeer();
    boolean fabrolia$hasLiveOwner();
    PathDoorAccess.Step fabrolia$doorAtCut();

    final class Slots implements BiConsumer<MemoryModuleType<?>, MemorySlot<?>> {
        private static final MemorySlot<?> EMPTY = MemorySlot.create();
        private final IdentityHashMap<MemoryModuleType<?>, MemorySlot<Object>> held = new IdentityHashMap<>();
        private PathDoorAccess.Step door;

        public void publish(Map<MemoryModuleType<?>, MemorySlot<?>> memories) {
            memories.forEach(this);
        }

        @Override
        public void accept(MemoryModuleType<?> type, MemorySlot<?> slot) {
            if (!slot.hasValue()) return;
            MemorySlot<Object> copy = held.get(type);
            if (copy == null) held.put(type, copy = MemorySlot.create());
            copy.set(slot.value(), slot.timeToLive());
            if (type == MemoryModuleType.PATH) door = ((PathDoorAccess) slot.value()).fabrolia$doorStep();
        }

        public MemorySlot<?> read(MemoryModuleType<?> type) {
            MemorySlot<?> value = held.get(type);
            return value == null ? EMPTY : value;
        }

        public PathDoorAccess.Step door() { return door; }

        public void clear() {
            held.forEach((type, slot) -> slot.clear());
            door = null;
        }
    }
}
