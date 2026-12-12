package com.axalotl.fabrolia.common.mixin.network;

import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Immutable listener identity, available before any player-state access is legal. */
@Mixin(ServerCommonPacketListenerImpl.class)
public interface ServerCommonPacketListenerAccessor {
    @Accessor("server")
    MinecraftServer fabrolia$getServer();

    /** FIX11 26.4 (owner question 13): the connection's own open check, as the connection loop reads it. */
    @Accessor("connection")
    Connection fabrolia$getConnection();
}
