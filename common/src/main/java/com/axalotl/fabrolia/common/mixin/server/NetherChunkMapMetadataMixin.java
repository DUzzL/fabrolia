package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.NetherPortalPlayerAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;

/**
 * A player's ChunkMap membership is Main-only metadata of a captured Nether transfer: the
 * status changes of the teleport (leave the source map, join the destination map) go to the
 * transfer's ordered tail, in vanilla order. A section move of that player made after one of
 * them follows it into the tail: a mod whose connection moves the player during the teleport
 * (Carpet's fake player, from {@code startRiding} on the new vehicle) would otherwise move a
 * player the destination map does not know yet and stop the server
 * ({@code DistanceManager.removePlayer} on the source section, or VMP's "when not in map").
 * A move made before any status change of the player (Carpet's dismount on the source side,
 * ahead of the dimension change) runs inline, at its vanilla position against the map the
 * player is still in; deferred, it would replay on Main with the destination position against
 * the source map.
 */
@Mixin(ChunkMap.class)
public abstract class NetherChunkMapMetadataMixin {
    @WrapMethod(method = "updatePlayerStatus")
    private void fabrolia$orderedWatchedPlayerStatus(ServerPlayer player, boolean added, Operation<Void> original) {
        if (!NetherPortalPlayerAccess.capturesMetadata()
                || !NetherPortalPlayerAccess.deferPlayerStatus(player, () -> {
                    synchronized (this) { original.call(player, added); }
                })) {
            original.call(player, added);
        }
    }

    @WrapMethod(method = "move")
    private void fabrolia$orderedWatchedPlayerMove(ServerPlayer player, Operation<Void> original) {
        if (!NetherPortalPlayerAccess.capturesMetadata()
                || !NetherPortalPlayerAccess.deferPlayerMove(player, () -> {
                    synchronized (this) { original.call(player); }
                })) {
            original.call(player);
        }
    }
}
