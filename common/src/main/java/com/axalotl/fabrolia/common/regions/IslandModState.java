package com.axalotl.fabrolia.common.regions;

import com.google.common.collect.MapMaker;
import net.minecraft.server.level.ServerLevel;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Objects a mod keeps once per server and borrows for one call, such as the fake player its machines act with.
 * Islands use them at the same moment, and what they remember between two calls (position, item in hand, cooldown)
 * would come from another island: every island has its own. {@code ModSharedState} redirects the reads of the
 * mod's field here.
 *
 * <p>When two islands merge, the survivor keeps its objects until the destination level unloads.
 */
public final class IslandModState {

    private final Map<String, Map<Object, Object>> fields = new ConcurrentHashMap<>(1);

    private IslandModState() {
    }

    /** The running island's map in place of {@code shared}, the one in {@code field}; elsewhere {@code shared}. */
    public static Map<?, ?> map(Map<?, ?> shared, ServerLevel level, String field) {
        IslandRegistry.PIsland island = IslandMainCall.runningIsland();
        if (island == null) return shared;
        var state = island.modState.computeIfAbsent(level, ignored -> new IslandModState());
        return state.fields.computeIfAbsent(field, name ->
                name.equals("net/fabricmc/fabric/api/entity/FakePlayer.FAKE_PLAYER_MAP")
                        ? new MapMaker().weakValues().makeMap() : new ConcurrentHashMap<>());
    }

    /** Detach entire maps: never wait for a factory constructing a player inside computeIfAbsent. */
    public static void forget(ServerLevel level) {
        for (RegionizedServer runtime : RegionScheduler.publishedLevels()) {
            for (IslandRegistry.PIsland island : runtime.islandRegistry.identitySnapshot()) {
                island.modState.remove(level);
            }
        }
    }
}
