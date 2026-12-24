package com.axalotl.fabrolia.common.mixin.entity.sensor;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(TargetingConditions.class)
abstract class SensorTargetingConditionsMixin {
    @Unique private boolean fabrolia$useBodyRange;

    @Shadow private double range;

    @Redirect(method = "test", at = @At(value = "FIELD", target =
            "Lnet/minecraft/world/entity/ai/targeting/TargetingConditions;range:D"), require = 2, allow = 2)
    private double fabrolia$bodyRange(TargetingConditions conditions, ServerLevel level,
                                      LivingEntity body, LivingEntity target) {
        // Outside a crowd window retain vanilla history; inside, the observer owns the range.
        return fabrolia$useBodyRange && CrowdPhase.active()
                ? body.getAttributeValue(Attributes.FOLLOW_RANGE) : range;
    }
}
