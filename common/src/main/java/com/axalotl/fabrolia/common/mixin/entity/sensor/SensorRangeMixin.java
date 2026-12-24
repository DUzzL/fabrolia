package com.axalotl.fabrolia.common.mixin.entity.sensor;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(Sensor.class)
abstract class SensorRangeMixin {
    @Shadow
    private void updateTargetingConditionRanges(LivingEntity body) {
        throw new AssertionError();
    }

    @ModifyExpressionValue(method = "<clinit>", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/entity/ai/targeting/TargetingConditions;range(D)Lnet/minecraft/world/entity/ai/targeting/TargetingConditions;"),
            require = 6, allow = 6)
    private static TargetingConditions fabrolia$useBodyRange(TargetingConditions conditions) {
        ((SensorRangeAccessor) conditions).fabrolia$setUseBodyRange(true);
        return conditions;
    }

    @Redirect(method = "tick", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/entity/ai/sensing/Sensor;updateTargetingConditionRanges(Lnet/minecraft/world/entity/LivingEntity;)V"))
    private void fabrolia$updateSerialRange(Sensor<?> sensor, LivingEntity body) {
        if (!CrowdPhase.active()) {
            updateTargetingConditionRanges(body);
        }
    }
}
