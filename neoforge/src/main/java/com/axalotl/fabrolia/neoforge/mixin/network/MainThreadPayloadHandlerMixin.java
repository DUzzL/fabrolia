package com.axalotl.fabrolia.neoforge.mixin.network;

import com.axalotl.fabrolia.common.regions.PlayerRemoteState;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.handling.MainThreadPayloadHandler;
import net.neoforged.neoforge.network.handling.ServerPayloadContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CompletableFuture;

/** NeoForge queues only the handler, so a requeued play payload never re-enters the packet wrapper. */
@Mixin(MainThreadPayloadHandler.class)
public abstract class MainThreadPayloadHandlerMixin {
    @WrapOperation(method = "handle", at = @At(value = "INVOKE",
            target = "Lnet/neoforged/neoforge/network/handling/IPayloadContext;enqueueWork(Ljava/lang/Runnable;)"
                    + "Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Void> fabrolia$ownCallback(IPayloadContext context, Runnable task,
            Operation<CompletableFuture<Void>> original, @Local(argsOnly = true) CustomPacketPayload payload) {
        if (context instanceof ServerPayloadContext server && server.listener() instanceof PlayerRemoteState.PayloadOwner owner
                && !server.listener().getPacketProcessor().isSameThread()) {
            return original.call(context, (Runnable) () -> owner.fabrolia$ownMenuPayload(payload, task));
        }
        return original.call(context, task);
    }
}
