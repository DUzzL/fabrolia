package com.axalotl.fabrolia.compat.client;

import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Connection.class)
public abstract class LocalDisconnectMixin {
    @Unique
    private static final Logger fabroliaSmoke$logger = LoggerFactory.getLogger("Fabrolia/SingleplayerSmoke");

    @Inject(method = "exceptionCaught", at = @At("HEAD"))
    private void fabroliaSmoke$logLocalException(ChannelHandlerContext context, Throwable cause, CallbackInfo ci) {
        Connection connection = (Connection) (Object) this;
        if (connection.isMemoryConnection()) {
            fabroliaSmoke$logger.atWarn().setCause(cause).addArgument(connection.getReceiving())
                    .log("In-memory connection exception (receiving {})");
        }
    }

    @Inject(method = {
            "disconnect(Lnet/minecraft/network/DisconnectionDetails;)V",
            "disconnectNonBlocking(Lnet/minecraft/network/DisconnectionDetails;)V"
    }, at = @At("HEAD"))
    private void fabroliaSmoke$logLocalClose(DisconnectionDetails details, CallbackInfo ci) {
        Connection connection = (Connection) (Object) this;
        if (connection.isMemoryConnection()) {
            fabroliaSmoke$logger.info("In-memory disconnect (receiving {}): {} [{}]",
                    connection.getReceiving(), details.reason().getString(), details.reason().getContents());
        }
    }
}
