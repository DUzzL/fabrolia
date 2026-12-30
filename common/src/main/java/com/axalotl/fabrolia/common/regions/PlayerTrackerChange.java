package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerPlayer;

/**
 * Routes external {@code ServerChunkCache.removeEntity}/{@code addEntity} calls on a player
 * (outside a portal transfer or held hard-lifecycle fence) through Main under a HARD_EXIT lease.
 * Treated like a dimension change: the call ends the player's tracker and changes Main's chunk view.
 */
public final class PlayerTrackerChange {

    private PlayerTrackerChange() {}

    public static void run(ServerPlayer player, Runnable vanillaCall) {
        if (NetherPortalTransfers.currentTransfer() != null) {
            vanillaCall.run();
        } else if (IslandMainCall.besideMain()) {
            IslandMainCall.run("the tracking of a player", () -> run(player, vanillaCall));
        } else if (AsyncIslandPlayerTicks.hardLifecycleBodyRunning(player) && IslandCommands.fenceWindowHeld()) {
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
