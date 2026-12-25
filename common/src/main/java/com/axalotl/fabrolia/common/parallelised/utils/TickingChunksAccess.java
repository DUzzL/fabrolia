package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.api.fastutil.Long2IntConcurrentHashMap;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySectionStorage;

/**
 * Duck on {@code PersistentEntitySectionManager}: entity-ticking chunk map, section storage, and status-transition
 * flush.
 */
public interface TickingChunksAccess {
    Long2IntConcurrentHashMap fabrolia$tickingChunks();

    EntitySectionStorage<EntityAccess> fabrolia$sectionStorage();

    void fabrolia$finishStatusTransitions(boolean healthy);
}