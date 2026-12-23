package com.axalotl.fabrolia.fabric.mixin.attachment;

import com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.fabricmc.fabric.impl.attachment.GlobalAttachmentsImpl;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerConnectionListener;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.ArrayList;
import java.util.List;

/**
 * A changed attachment of the server goes to every connection. Main holds the lock of that list for its whole
 * connection tick, in which a player's packet can wait for an island: an island that asked for the lock then
 * stopped the server for good. It takes the connections of the players instead, the only ones that are sent anything.
 */
@Mixin(GlobalAttachmentsImpl.class)
public abstract class GlobalAttachmentsImplMixin {
    @Shadow @Final
    private @Nullable MinecraftServer server;

    @WrapOperation(method = "fabric_syncChange", remap = false, require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerConnectionListener;getConnections()Ljava/util/List;"))
    private List<Connection> fabrolia$withoutTheLock(ServerConnectionListener listener,
                                                     Operation<List<Connection>> original) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) return original.call(listener);
        List<ServerPlayer> players = this.server.getPlayerList().getPlayers();
        List<Connection> connections = new ArrayList<>(players.size());
        for (ServerPlayer player : players) {
            connections.add(((ServerCommonPacketListenerAccessor) player.connection).fabrolia$getConnection());
        }
        return connections;
    }
}
