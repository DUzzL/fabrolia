package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;

/** A cached nearest list can first evaluate sight many turns after its owner's last scan. */
public final class MobSensorRange {
    private MobSensorRange() {}

    public static TargetingConditions forObserver(TargetingConditions conditions, LivingEntity observer) {
        return conditions.range(observer.getAttributeValue(Attributes.FOLLOW_RANGE));
    }
}
