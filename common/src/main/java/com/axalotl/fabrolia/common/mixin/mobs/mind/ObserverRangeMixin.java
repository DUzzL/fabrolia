package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobSensorRange;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Sensor.class)
abstract class ObserverRangeMixin {
    @WrapOperation(method = {"isEntityTargetable", "isEntityAttackable", "isEntityAttackableIgnoringLineOfSight"},
            require = 6, at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/ai/targeting/TargetingConditions;test(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/LivingEntity;)Z"))
    private static boolean fabrolia$testObserverRange(TargetingConditions conditions, ServerLevel level,
            LivingEntity observer, LivingEntity target, Operation<Boolean> test) {
        return test.call(MobSensorRange.forObserver(conditions, observer), level, observer, target);
    }
}
