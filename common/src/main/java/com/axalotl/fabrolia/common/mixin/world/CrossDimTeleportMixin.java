package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.CrossDimArrivals;
import com.axalotl.fabrolia.common.regions.EndArrivalSavedData;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.StagedEntityArrival;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Defers cross-dimension teleport arrivals to the destination owner's next phase head so source
 * threads never mutate destination entity structures mid-phase. Players, main-thread teleports
 * into GLOBAL destinations, and fenced commands pass through directly.
 */
@Mixin(ServerLevel.class)
public abstract class CrossDimTeleportMixin {

    /** Vanilla discards the admission result; mark a rejected staged member removed so nothing awaits it. */
    @WrapOperation(
            method = "addDuringTeleport",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;addEntity(Lnet/minecraft/world/entity/Entity;)Z"))
    private boolean fabrolia$observeArrivalAdmission(ServerLevel level, Entity entity, Operation<Boolean> original) {
        boolean accepted = original.call(level, entity);
        if (!accepted && CrossDimArrivals.PUBLISHING.get()) {
            CrossDimArrivals.discardRejectedArrival(level, entity);
        }
        return accepted;
    }

    @Inject(method = "addDuringTeleport", at = @At("HEAD"), cancellable = true)
    private void fabrolia$stageArrival(Entity entity, CallbackInfo ci) {
        ServerLevel self = (ServerLevel) (Object) this;
        if (NetherPortalTransfers.admitArrival(self, entity)) {
            return; // Nether transfer owns both endpoints.
        }
        long chunkKey = entity.chunkPosition().pack();
        if (CrossDimArrivals.PUBLISHING.get()) {
            return;
        }
        if (entity instanceof ServerPlayer) {
            return;
        }
        if (!RegionScheduler.isActive()) {
            if (EndArrivalSavedData.hasFallback(self)) {
                CrossDimArrivals.stage(self, chunkKey,
                        () -> StagedEntityArrival.publish(self, chunkKey, entity),
                        "entity", entity);
                ci.cancel();
            }
            return;
        }
        RegionizedServer destRs = RegionScheduler.forLevel(self);
        if (destRs == null) {
            return;
        }
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) {
            if (CrossDimArrivals.mainInsertsAtOnce(destRs, chunkKey)) {
                return;
            }
        }
        // Re-mint the entity id at publish so destination writes (e.g. createEndPlatform item drops)
        // mint ids first, preserving vanilla creation and tick order.
        CrossDimArrivals.stage(self, chunkKey,
                () -> StagedEntityArrival.publish(self, chunkKey, entity),
                "entity", entity);
        ci.cancel();
    }
}
