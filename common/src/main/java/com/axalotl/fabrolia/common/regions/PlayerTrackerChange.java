package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerPlayer;

/**
 * {@code ServerChunkCache.removeEntity} and {@code addEntity} of a player.
 *
 * <p>Vanilla makes these calls when a player joins, leaves, respawns or changes dimension, always under a
 * lifecycle lease of Fabrolia. A call without one is another mod's: it takes a player out of the chunk
 * tracker and puts them back to show them anew, after a change of skin or of visibility.
 *
 * <p>The call ends the player's own tracker, from which their island sends after the second half of their
 * turn, and changes the player's chunk view, which is Main's. So it is treated as a change of dimension:
 * Main makes it while all islands rest, the rest of a turn that has begun is Main's, and an island admits
 * the player again with the new tracker.
 */
public final class PlayerTrackerChange {

    private PlayerTrackerChange() {}

    public static void run(ServerPlayer player, Runnable vanillaCall) {
        if (IslandMainCall.inIslandTick()) {
            IslandMainCall.run("the tracking of a player", () -> run(player, vanillaCall));
        } else if (NetherPortalTransfers.currentTransfer() != null
                || AsyncIslandPlayerTicks.hardLifecycleBodyRunning(player) && IslandCommands.fenceWindowHeld()) {
            vanillaCall.run();
        } else {
            leased(player, vanillaCall);
        }
    }

    private static void leased(ServerPlayer player, Runnable vanillaCall) {
        var scope = RegionalPlayerEntityTicksV2.beginLifecycleMutation(
                RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT, player);
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(vanillaCall));
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        try {
            failure = scope.finish(failure);
        } catch (Throwable cleanup) {
            failure = FailStops.publishMergedFailure(failure, cleanup);
        }
        if (failure != null) IslandCommands.publishAndPropagate(failure);
        outcome.get();
    }
}
