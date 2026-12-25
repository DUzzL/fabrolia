package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.ChunkDelivery;
import com.axalotl.fabrolia.common.regions.FabroliaDeliveryListener;
import com.axalotl.fabrolia.common.regions.FabroliaSenderPlayer;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Binds {@code PlayerChunkSender} to its player, carries the listener's delivery retirement
 * tombstone ({@link FabroliaDeliveryListener}), and tears down the ACK mailbox on disconnect
 * or reconfiguration.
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
    private void fabrolia$bindSenderPlayer(MinecraftServer server, Connection connection,
                                           ServerPlayer player, CommonListenerCookie cookie, CallbackInfo ci) {
        ((FabroliaSenderPlayer) (Object) ((ServerGamePacketListenerImpl) (Object) this).chunkSender)
                .fabrolia$setPlayer(player);
    }

    /** Retires before removePlayerFromWorld so its chunk drops emit no Forget on the already-closed channel. */
    @Inject(method = "onDisconnect", at = @At("HEAD"))
    private void fabrolia$quit(DisconnectionDetails details, CallbackInfo ci) {
        PlayerChunkSender sender = ((ServerGamePacketListenerImpl) (Object) this).chunkSender;
        ((FabroliaSenderPlayer) (Object) sender).fabrolia$discardChunkBatchAcks();
        ChunkDelivery.quit(player);
    }

    /** Retires the session after removePlayerFromWorld (drops already ran) and before StartConfiguration is queued. */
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
