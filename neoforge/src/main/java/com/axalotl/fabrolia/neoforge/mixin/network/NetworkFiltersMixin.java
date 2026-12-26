package com.axalotl.fabrolia.neoforge.mixin.network;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.network.Connection;
import net.neoforged.neoforge.network.filters.NetworkFilters;
import org.spongepowered.asm.mixin.Mixin;

/**
 * At the end of a login NeoForge replaces the packet filters of a client without NeoForge twice at the same time, on
 * the network thread and on the server thread. When both add them, the client is thrown out with "Network Protocol
 * Error". It is NeoForge's own race, but Fabrolia's threads made it more frequent: one thread at a time per connection.
 */
@Mixin(NetworkFilters.class)
public abstract class NetworkFiltersMixin {
    @WrapMethod(method = "injectIfNecessary")
    private static void fabrolia$injectAlone(Connection connection, Operation<Void> original) {
        synchronized (connection) {
            original.call(connection);
        }
    }

    @WrapMethod(method = "cleanIfNecessary")
    private static void fabrolia$cleanAlone(Connection connection, Operation<Void> original) {
        synchronized (connection) {
            original.call(connection);
        }
    }
}
