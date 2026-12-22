package com.axalotl.fabrolia.common.mixin.world;

import net.minecraft.util.debug.TrackingDebugSynchronizer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Islands ask who subscribed to a debug renderer while Main adds and removes subscribers. */
@Mixin(TrackingDebugSynchronizer.class)
public abstract class TrackingDebugSynchronizerMixin {

    @Shadow @Final @Mutable private Set<UUID> subscribedPlayers;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$concurrentSubscribers(CallbackInfo ci) {
        this.subscribedPlayers = ConcurrentHashMap.newKeySet();
    }
}
