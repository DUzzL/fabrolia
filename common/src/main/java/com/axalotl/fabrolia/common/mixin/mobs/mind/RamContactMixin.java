package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.RamTarget;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

@Mixin(RamTarget.class)
abstract class RamContactMixin {
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;getNearbyEntities(Ljava/lang/Class;Lnet/minecraft/world/entity/ai/targeting/TargetingConditions;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/phys/AABB;)Ljava/util/List;"))
    private List<LivingEntity> fabrolia$contact(ServerLevel level, Class<LivingEntity> type, TargetingConditions test,
            LivingEntity goat, AABB area, Operation<List<LivingEntity>> original) {
        List<LivingEntity> hits = original.call(level, type, test, goat, area);
        if (hits.isEmpty() || !MobTurn.gate("ram")) return hits;
        return original.call(level, type, test, goat, area);
    }
}
