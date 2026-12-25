package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.ChunkDelivery;
import com.axalotl.fabrolia.common.regions.NetherPortalPlayerAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Defers a player's ChunkMap status changes (and any subsequent move) during a captured Nether
 * transfer to the transfer's ordered Main tail (a move before the first of them runs inline: later
 * it would meet the source map with the destination position), and begins {@link ChunkDelivery#beginTrackingLevel}
 * before the vanilla body. Priority 1499 sits inside {@code ChunkMapMixin}'s 1500 monitor wrap and
 * outside default-priority (1000) mod wraps so VMP/mod HEAD handlers cannot mark chunks before
 * delivery membership begins.
 */
@Mixin(value = ChunkMap.class, priority = 1499)
public abstract class NetherChunkMapMetadataMixin {
    @Shadow @Final ServerLevel level;

    @WrapMethod(method = "updatePlayerStatus")
    private void fabrolia$orderedWatchedPlayerStatus(ServerPlayer player, boolean added, Operation<Void> original) {
        if (!NetherPortalPlayerAccess.capturesMetadata()
                || !NetherPortalPlayerAccess.deferPlayerStatus(player, () -> {
                    synchronized (this) { fabrolia$membershipBody(player, added, original); }
                })) {
            fabrolia$membershipBody(player, added, original);
        }
    }

    @Unique
    private void fabrolia$membershipBody(ServerPlayer player, boolean added, Operation<Void> original) {
        if (added) ChunkDelivery.beginTrackingLevel(player, this.level);
        original.call(player, added);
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
