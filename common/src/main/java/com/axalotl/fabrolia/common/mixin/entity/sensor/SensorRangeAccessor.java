package com.axalotl.fabrolia.common.mixin.entity.sensor;

import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(TargetingConditions.class)
public interface SensorRangeAccessor {
    @Accessor("fabrolia$useBodyRange")
    void fabrolia$setUseBodyRange(boolean useBodyRange);
}
