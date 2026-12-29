package com.axalotl.fabrolia.common.regions;

import com.google.common.collect.MapMaker;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Objects a mod keeps once per server and borrows for one call, such as the fake player its machines act with.
 * Islands use them at the same moment, and what they remember between two calls (position, item in hand, cooldown)
 * would come from another island: every island has its own. {@code ModSharedState} redirects the reads of the
 * mod's field here.
 *
 * <p>When two islands merge, the survivor keeps its objects until the destination level unloads.
 */
public final class IslandModState {

    private static final Object NEOFORGE = new Object();
    private static final String FABRIC = "net/fabricmc/fabric/api/entity/FakePlayer.FAKE_PLAYER_MAP";

    private IslandModState() {
    }

    /** The running island's map in place of {@code shared}, the one in {@code field}; elsewhere {@code shared}. */
    public static Map<?, ?> map(Map<?, ?> shared, ServerLevel level, String field) {
        IslandRegistry.PIsland island = IslandMainCall.runningIsland();
        if (island == null) return shared;
        if (field.equals(FABRIC)) {
            return island.modState.computeIfAbsent(level, ignored -> new MapMaker().weakValues().makeMap());
        }
        return island.modState.computeIfAbsent(NEOFORGE, ignored -> new NeoForgePlayers());
    }

    /** Factory cleanup on a worker already removed matches from its own NeoForge map. */
    public static void forget(ServerLevel level) {
        if (IslandMainCall.runningIsland() != null) return;
        for (RegionizedServer runtime : RegionScheduler.publishedLevels()) {
            for (IslandRegistry.PIsland island : runtime.islandRegistry.identitySnapshot()) {
                island.modState.remove(level);
                var players = island.modState.get(NEOFORGE);
                if (players != null) players.values().removeIf(player -> ((ServerPlayer) player).level() == level);
            }
        }
    }

    private static final class NeoForgePlayers extends ConcurrentHashMap<Object, Object> {
        @Override
        public Object computeIfAbsent(Object key, Function<? super Object, ?> factory) {
            Object value = get(key);
            if (value != null) return value;
            // Only the owner constructs players. Main may remove them while mod callbacks run.
            Object created = factory.apply(key);
            Object existing = putIfAbsent(key, created);
            return existing == null ? created : existing;
        }
    }
}
