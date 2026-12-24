package com.axalotl.fabrolia.fabric.mixin.server;

import com.axalotl.fabrolia.common.ParallelProcessor;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The islands end before any other mod hears that the server stops: what a mod changes then must not meet an island
 * that still runs its last tick. Fabric API calls its SERVER_STOPPING listeners from the head of {@code stopServer}
 * too, from a mixin of the default priority; a lower one comes first. A listener of our own could only be ordered
 * ahead of the event's default phase, not ahead of the phases that other mods add in front of it.
 */
@Mixin(value = MinecraftServer.class, priority = 500)
public abstract class ServerStopRuntimeMixin {

    @Inject(method = "stopServer", at = @At("HEAD"))
    private void fabrolia$stopRuntimeFirst(CallbackInfo ci) {
        ParallelProcessor.stopServerRuntime();
    }
}
