package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.raid.Raider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = "net.minecraft.world.entity.raid.Raider$ObtainRaidLeaderBannerGoal")
abstract class RaidBannerMixin {
    @Shadow protected abstract boolean cannotPickUpBanner();

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/raid/Raider;pickUpItem(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/item/ItemEntity;)V"))
    private void fabrolia$banner(Raider raider, ServerLevel level, ItemEntity banner, Operation<Void> original) {
        if (MobTurn.active()) {
            MobTurn.record(() -> {
                if (raider.isAlive() && banner.isAlive() && !banner.getItem().isEmpty()
                        && !banner.hasPickUpDelay() && !cannotPickUpBanner() && banner.closerThan(raider, 1.414)) {
                    original.call(raider, level, banner);
                }
            });
        } else original.call(raider, level, banner);
    }
}
