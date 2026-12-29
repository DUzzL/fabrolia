package com.axalotl.fabrolia.neoforge.mixin.network;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.authlib.GameProfile;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;

@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class ServerCommonPacketListenerMixin {
    /** The listener posts a mod event after the thread check. The client chooses the id, not the window name. */
    @WrapOperation(method = "handleCustomClickAction", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;handleCustomClickAction("
                    + "Lnet/minecraft/resources/Identifier;Ljava/util/Optional;"
                    + "Lnet/minecraft/server/level/ServerPlayer;Lcom/mojang/authlib/GameProfile;)V"))
    private void fabrolia$ownClick(MinecraftServer server, Identifier id, Optional<Tag> payload, ServerPlayer player,
                                   GameProfile profile, Operation<Void> original) {
        ForeignMainWork.runEvent("CustomClickActionEvent", null,
                () -> original.call(server, id, payload, player, profile));
    }
}
