package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.common.regions.EnchantmentFunctionRouting;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ConversionParams;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;

@Mixin(Mob.class)
abstract class CrowdMobEffectsMixin {
    @Shadow public abstract boolean wantsToPickUp(ServerLevel level, ItemStack stack);
    @Shadow protected abstract void pickUpItem(ServerLevel level, ItemEntity item);

    @WrapOperation(method = "aiStep", at = @At(value = "INVOKE", target = "Ljava/util/List;iterator()Ljava/util/Iterator;"))
    private Iterator<ItemEntity> fabrolia$scanSharedLoot(List<ItemEntity> items, Operation<Iterator<ItemEntity>> original) {
        if (!CrowdPhase.active() || CrowdPhase.inExclusive() || items.isEmpty()) return original.call(items);
        ServerLevel level = (ServerLevel) ((Mob) (Object) this).level();
        CrowdPhase.runOnCoordinator(() -> {
            // The iterator is already a candidate cut. Move the vanilla live tests and
            // virtual pickup together, outside SyncItemPickup and equipment locks.
            Iterator<ItemEntity> candidates = original.call(items);
            while (candidates.hasNext()) {
                ItemEntity item = candidates.next();
                if (item.isRemoved()) continue;
                if (!item.getItem().isEmpty() && !item.hasPickUpDelay() && wantsToPickUp(level, item.getItem())) {
                    if (EnchantmentFunctionRouting.mayRunFunction(item.getItem())) {
                        CrowdPhase.runInvalidatingContactPlan(() -> pickUpItem(level, item));
                    } else {
                        pickUpItem(level, item);
                    }
                }
            }
        });
        return Collections.emptyIterator();
    }

    @WrapMethod(method = "doHurtTarget")
    private boolean fabrolia$attack(ServerLevel level, Entity target, Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(level, target)) : original.call(level, target);
    }

    @WrapMethod(method = "convertTo(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/world/entity/ConversionParams;Lnet/minecraft/world/entity/EntitySpawnReason;Lnet/minecraft/world/entity/ConversionParams$AfterConversion;)Lnet/minecraft/world/entity/Mob;")
    private <T extends Mob> T fabrolia$convert(EntityType<T> type, ConversionParams params, EntitySpawnReason reason,
                                              ConversionParams.AfterConversion<T> after, Operation<T> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(type, params, reason, after))
                : original.call(type, params, reason, after);
    }
}
