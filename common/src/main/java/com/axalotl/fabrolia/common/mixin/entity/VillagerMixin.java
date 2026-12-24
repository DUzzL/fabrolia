package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.axalotl.fabrolia.common.regions.FabroliaLocks;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(Villager.class)
public class VillagerMixin {

    @Unique
    private static final Object lock = new Object();

    @WrapMethod(method = "pickUpItem")
    private void pickUpItem(ServerLevel level, ItemEntity entity, Operation<Void> original) {
        SyncItemPickup.wrap(level, entity, () -> original.call(level, entity));
    }

    @WrapMethod(method = "spawnGolemIfNeeded")
    private void spawnGolemIfNeeded(ServerLevel level, long timestamp, int villagersNeededToAgree, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()
                && ((Villager) (Object) this).wantsToSpawnGolem(timestamp)) {
            CrowdPhase.runOnCoordinator(() -> fabrolia$spawnGolemLocked(level, timestamp, villagersNeededToAgree, original));
        } else {
            fabrolia$spawnGolemLocked(level, timestamp, villagersNeededToAgree, original);
        }
    }

    @org.spongepowered.asm.mixin.Unique
    private void fabrolia$spawnGolemLocked(ServerLevel level, long timestamp, int villagersNeededToAgree, Operation<Void> original) {
        synchronized (FabroliaLocks.tickLockOr(lock)) {
            original.call(level, timestamp, villagersNeededToAgree);
        }
    }
}