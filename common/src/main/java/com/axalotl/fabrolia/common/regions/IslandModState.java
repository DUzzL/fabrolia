package com.axalotl.fabrolia.common.regions;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Objects a mod keeps once per server and borrows for one call, such as the fake player its machines act with.
 * Islands use them at the same moment, and what they remember between two calls (position, item in hand, cooldown)
 * would come from another island: every island has its own. {@code ModSharedState} redirects the reads of the
 * mod's field here.
 *
 * <p>An island's objects live as long as the island. When two islands merge, those of the survivor stay.
 */
public final class IslandModState {

    private IslandModState() {
    }

    /** The running island's map in place of {@code shared}, the one in {@code field}; elsewhere {@code shared}. */
    public static Map<?, ?> map(Map<?, ?> shared, String field) {
        IslandRegistry.PIsland island = IslandMainCall.runningIsland();
        return island == null ? shared : island.modState.computeIfAbsent(field, name -> new ConcurrentHashMap<>());
    }
}
