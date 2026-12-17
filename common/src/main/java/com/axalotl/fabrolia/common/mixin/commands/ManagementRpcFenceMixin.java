package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.regions.ManagementRpcFence;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.resources.Identifier;
import net.minecraft.server.jsonrpc.Connection;
import net.minecraft.server.jsonrpc.internalapi.MinecraftApi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** The Main task of a JSON-RPC management method takes the all-island fence ({@link ManagementRpcFence}). */
@Mixin(Connection.class)
public abstract class ManagementRpcFenceMixin {

    @SuppressWarnings({"rawtypes", "unchecked"})
    @WrapOperation(
            method = "dispatchIncomingRequest(Ljava/lang/String;Lcom/google/gson/JsonElement;)"
                    + "Lcom/google/gson/JsonElement;",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/jsonrpc/internalapi/MinecraftApi;"
                            + "submit(Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;"),
            require = 1,
            allow = 1)
    private CompletableFuture fabrolia$fenceManagementMethod(
            MinecraftApi api, Supplier body, Operation<CompletableFuture> original,
            @Local Identifier method) {
        return original.call(api, ManagementRpcFence.wrap(method, body));
    }
}
