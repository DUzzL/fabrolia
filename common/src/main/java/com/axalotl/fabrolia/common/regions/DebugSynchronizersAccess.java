package com.axalotl.fabrolia.common.regions;

import net.minecraft.util.debug.ServerDebugSubscribers;

/** The state of a level's {@code LevelDebugSynchronizers}: the server side of vanilla's debug renderers. */
public interface DebugSynchronizersAccess {

    /** An operator has a debug renderer or chart open, so every level keeps the sources of all of them. */
    boolean fabrolia$awake();

    /** Whether the next tick reads live mobs, block entities and chunks, and so needs the islands at rest. */
    boolean fabrolia$readsWorldNext(ServerDebugSubscribers subscribers);
}
