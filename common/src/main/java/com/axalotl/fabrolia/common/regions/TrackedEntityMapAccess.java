package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ChunkMap;

import java.util.Collection;

/** ChunkMap -> its live entity trackers (implemented by ChunkMapMixin). */
public interface TrackedEntityMapAccess {
    /** A weakly consistent view of the tracker map; read on physical Main. */
    Collection<ChunkMap.TrackedEntity> fabrolia$trackedEntities();
}
