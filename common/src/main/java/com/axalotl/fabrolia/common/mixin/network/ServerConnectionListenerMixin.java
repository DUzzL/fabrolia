package com.axalotl.fabrolia.common.mixin.network;

import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.network.Connection;
import net.minecraft.server.network.ServerConnectionListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Keeps a connection in the tick loop until the next tick if its listener tick already ran
 * on its island while the channel was still open ({@link AsyncIslandPlayerTicks#connectedForConnectionTick}).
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
