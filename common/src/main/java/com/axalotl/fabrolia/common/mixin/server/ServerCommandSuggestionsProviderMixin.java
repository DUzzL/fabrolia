package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommandSuggestionsProvider;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Re-posts command-suggestion parsing to the server thread when driven from an island worker's
 * listener tick, since dispatcher parsing and suggestion providers are main-thread-only.
 */
@Mixin(ServerCommandSuggestionsProvider.class)
public abstract class ServerCommandSuggestionsProviderMixin {
    @Shadow @Final private ServerPlayer player;

    @WrapMethod(method = "tryProcessRequest")
    private void fabrolia$parseOnServerThread(Operation<Void> original) {
        MinecraftServer server = this.player.level().getServer();
        if (server != null && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            server.execute(() -> original.call());
            return;
        }
        original.call();
    }
}
