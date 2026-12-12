package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.NetherPortalPlayerAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;

/**
 * A player's ChunkMap membership is Main-only metadata of a captured Nether transfer: the
 * status changes of the teleport (leave the source map, join the destination map) and every
 * section move made in the same body go to the transfer's ordered tail, in vanilla order.
 * A move must never run ahead of the deferred status changes: a mod whose connection moves
 * the player during the teleport (Carpet's fake player, from {@code startRiding} on the new
 * vehicle) would otherwise move a player the destination map does not know yet and stop the
 * server ({@code DistanceManager.removePlayer} on the source section, or VMP's
 * "when not in map").
 */
@Mixin(ChunkMap.class)
public abstract class NetherChunkMapMetadataMixin {
    @WrapMethod(method = "updatePlayerStatus")
    private void fabrolia$orderedWatchedPlayerStatus(ServerPlayer player, boolean added, Operation<Void> original) {
        if (!NetherPortalPlayerAccess.capturesMetadata()
                || !NetherPortalPlayerAccess.deferMetadata(() -> {
                    synchronized (this) { original.call(player, added); }
                })) {
            original.call(player, added);
        }
    }

    @WrapMethod(method = "move")
    private void fabrolia$orderedWatchedPlayerMove(ServerPlayer player, Operation<Void> original) {
        if (!NetherPortalPlayerAccess.capturesMetadata()
                || !NetherPortalPlayerAccess.deferMetadata(() -> {
                    synchronized (this) { original.call(player); }
                })) {
            original.call(player);
        }
    }
}
