package com.axalotl.fabrolia.common.mixin.network;

import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.network.Connection;
import net.minecraft.server.network.ServerConnectionListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * FIX11 26.4 (owner question 13, the logout tick): the connection loop's open check. A connection
 * whose listener tick of this tick ran outside the loop (on its island) on
 * a channel still open after it stays until the next tick, as in vanilla when the channel closes
 * after the loop ({@link AsyncIslandPlayerTicks#connectedForConnectionTick}).
 */
@Mixin(ServerConnectionListener.class)
public abstract class ServerConnectionListenerMixin {

    @WrapOperation(
            method = "tick()V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/network/Connection;isConnected()Z",
                    ordinal = 0),
            require = 1,
            allow = 1)
    private boolean fabrolia$connectedForLoop(Connection connection, Operation<Boolean> original) {
        return AsyncIslandPlayerTicks.connectedForConnectionTick(connection, original.call(connection), true);
    }
}
