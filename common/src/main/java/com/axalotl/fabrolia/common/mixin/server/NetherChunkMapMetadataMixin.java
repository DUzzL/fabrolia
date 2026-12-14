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
 *
 * <p>The ordered membership body also begins the player's chunk-delivery membership
 * ({@link ChunkDelivery#beginTrackingLevel}). A session is opened there or, for a mark on
 * physical Main that comes before the membership (Carpet's fake-player teleport inside
 * placeNewPlayer), by that first mark; never anywhere else.
 * It runs here, inside the capture (a captured Nether join reaches it in the ordered Main
 * tail) and under ChunkMap's monitor, but before the vanilla body: an injection at the body's
 * HEAD would run after VMP's own HEAD handler, whose area map marks the joining player's view
 * ({@code markChunkPendingToSend}) right away.</p>
 *
 * <p>Wrap order: MixinExtras nests the {@code @WrapMethod}s of one target by mixin priority,
 * a higher priority outside a lower one (seen live: {@code ChunkMapMixin}'s 1500 monitor wrap
 * outside this one). Priority 1499 keeps these wraps inside {@code ChunkMapMixin}'s monitor and
 * outside every default-priority (1000) mod wrap of the same methods, so the membership begins
 * before any such wrap can mark the joining view, and a deferred status change or move replays
 * those wraps with the vanilla body. A mod wrap above 1499 would still sit outside.</p>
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
