package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.NetherPortalPlayerAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.EntityCallbacks.class)
public class ServerLevelEntityCallbacksMixin {

    @Unique
    private final Object fabrolia$lock = new Object();

    @WrapMethod(method = "onTickingStart(Lnet/minecraft/world/entity/Entity;)V")
    private void onTickingStart(Entity entity, Operation<Void> original) {
        synchronized (fabrolia$lock) {
            original.call(entity);
        }
    }

    @WrapMethod(method = "onTickingEnd(Lnet/minecraft/world/entity/Entity;)V")
    private void onTickingEnd(Entity entity, Operation<Void> original) {
        synchronized (fabrolia$lock) {
            original.call(entity);
        }
    }

    @Inject(method = "onTrackingStart(Lnet/minecraft/world/entity/Entity;)V", at = @At("RETURN"))
    private void fabrolia$publishCameraMembership(Entity entity, CallbackInfo ci) {
        if (entity instanceof ServerPlayer player) {
            NetherPortalPlayerAccess.publishTrackedCamera(player);
        }
    }

    @Inject(method = "onTrackingEnd(Lnet/minecraft/world/entity/Entity;)V", at = @At("HEAD"))
    private void fabrolia$retireCameraMembership(Entity entity, CallbackInfo ci) {
        if (entity instanceof ServerPlayer player) {
            NetherPortalPlayerAccess.forgetCamera(player);
        }
    }
}