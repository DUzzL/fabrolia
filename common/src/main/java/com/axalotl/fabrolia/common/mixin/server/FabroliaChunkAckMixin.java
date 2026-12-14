package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.ChunkDelivery;
import com.axalotl.fabrolia.common.regions.FabroliaDeliveryListener;
import com.axalotl.fabrolia.common.regions.FabroliaSenderPlayer;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Delivery acknowledgement ownership transfer.
 *
 * <p>The ACK venue split itself lives around PlayerChunkSender's vanilla ACK
 * method so physical-Main execution composes with every other transformation
 * of that method (notably C2ME's TAIL). This listener mixin only binds the
 * sender and tears its bounded mailbox down with the connection or when the
 * connection leaves the world for reconfiguration. It also carries the
 * listener's delivery retirement tombstone ({@link FabroliaDeliveryListener}).</p>
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class FabroliaChunkAckMixin implements FabroliaDeliveryListener {

    @Shadow public ServerPlayer player;

    @Unique private volatile boolean fabrolia$deliveryRetired;

    @Override
    public void fabrolia$markDeliveryRetired() {
        fabrolia$deliveryRetired = true;
    }

    @Override
    public boolean fabrolia$deliveryRetired() {
        return fabrolia$deliveryRetired;
    }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$bindSenderPlayer(net.minecraft.server.MinecraftServer server,
                                           net.minecraft.network.Connection connection,
                                           ServerPlayer player,
                                           net.minecraft.server.network.CommonListenerCookie cookie,
                                           CallbackInfo ci) {
        ((com.axalotl.fabrolia.common.regions.FabroliaSenderPlayer) (Object)
                ((ServerGamePacketListenerImpl) (Object) this).chunkSender).fabrolia$setPlayer(player);
    }

    /**
     * Retires at HEAD, before removePlayerFromWorld. Its chunk drops then find no
     * session and offer no Forget: vanilla's Forget sends of this path cannot reach
     * the client either (onDisconnect runs once the channel is closed, and
     * Connection.send on a closed connection only queues to pendingActions).
     */
    @Inject(method = "onDisconnect", at = @At("HEAD"))
    private void fabrolia$quit(DisconnectionDetails details, CallbackInfo ci) {
        PlayerChunkSender sender = ((ServerGamePacketListenerImpl) (Object) this).chunkSender;
        ((FabroliaSenderPlayer) (Object) sender).fabrolia$discardChunkBatchAcks();
        ChunkDelivery.quit(player);
    }

    /**
     * Reconfiguration removes the player from the world without onDisconnect; the
     * connection re-enters later with a new player, listener and sender. Retire this
     * listener's session right after the removal (its drops already ran against it)
     * and before StartConfiguration is queued, with the disconnect's ACK discipline:
     * vanilla stops handling this listener's batch ACKs from here on.
     */
    @Inject(method = "switchToConfig",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;removePlayerFromWorld()V",
                    shift = At.Shift.AFTER),
            require = 1, allow = 1)
    private void fabrolia$leaveForConfiguration(CallbackInfo ci) {
        PlayerChunkSender sender = ((ServerGamePacketListenerImpl) (Object) this).chunkSender;
        ((FabroliaSenderPlayer) (Object) sender).fabrolia$discardChunkBatchAcks();
        ChunkDelivery.leaveForConfiguration(player);
    }
}
