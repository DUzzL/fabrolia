package com.axalotl.fabrolia.common.commands;

import com.axalotl.fabrolia.common.platform.PlatformPermission;
import com.axalotl.fabrolia.common.regions.IslandMetrics;
import com.axalotl.fabrolia.common.regions.IslandRegistry.PIsland;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;

/**
 * What one command sender reads about who is where. Everybody may look at the islands, but
 * only a sender who may ask for another player's place ({@code command.regions.player})
 * gets the full labels: who stands on an island, or the coordinates of one without players.
 * Everybody else reads names only on the island they stand on, and only of players they can
 * see ({@link IslandMetrics#canSee}); any other island is its alias, "Spawn" or its handle.
 */
final class IslandNames {

    private final boolean everything;
    private final ServerPlayer viewer;

    private IslandNames(boolean everything, ServerPlayer viewer) {
        this.everything = everything;
        this.viewer = viewer;
    }

    static IslandNames forSender(CommandSourceStack src) {
        return new IslandNames(PlatformPermission.check(src, "command.regions.player", 2), src.getPlayer());
    }

    boolean everything() {
        return everything;
    }

    String label(RegionizedServer rs, PIsland island) {
        if (everything) return IslandMetrics.label(rs, island);
        List<ServerPlayer> named = viewerStandsOn(rs, island) ? players(rs, island) : List.of();
        return IslandMetrics.reducedLabel(rs, island, named);
    }

    /** The players on the island this sender may read about. */
    List<ServerPlayer> players(RegionizedServer rs, PIsland island) {
        List<ServerPlayer> players = IslandMetrics.playersOn(rs, island);
        if (!everything) players.removeIf(player -> !IslandMetrics.canSee(viewer, player));
        return players;
    }

    private boolean viewerStandsOn(RegionizedServer rs, PIsland island) {
        return viewer != null && viewer.level() == rs.level
                && rs.islandOwnerOfChunk(viewer.chunkPosition().pack()) == island;
    }
}
