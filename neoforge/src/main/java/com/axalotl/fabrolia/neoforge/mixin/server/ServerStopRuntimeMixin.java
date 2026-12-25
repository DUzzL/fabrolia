package com.axalotl.fabrolia.neoforge.mixin.server;

import com.axalotl.fabrolia.common.ParallelProcessor;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Stops the Fabrolia runtime before NeoForge fires ServerStoppingEvent on normal shutdown,
 * and at the head of {@code stopServer} so crash shutdowns also quiesce islands first.
 */
@Mixin(MinecraftServer.class)
public abstract class ServerStopRuntimeMixin {

    @Inject(method = "runServer", at = @At(value = "INVOKE",
            target = "Lnet/neoforged/neoforge/server/ServerLifecycleHooks;handleServerStopping(Lnet/minecraft/server/MinecraftServer;)V"))
    private void fabrolia$stopRuntimeBeforeTheModsHear(CallbackInfo ci) {
        ParallelProcessor.stopServerRuntime();
    }

    @Inject(method = "stopServer", at = @At("HEAD"))
    private void fabrolia$stopRuntimeFirst(CallbackInfo ci) {
        ParallelProcessor.stopServerRuntime();
    }
}
