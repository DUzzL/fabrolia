package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.OrderIds;
import net.minecraft.world.attribute.EnvironmentAttribute;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(EnvironmentAttributeSystem.class)
interface EnvironmentOrderAccessor extends OrderIds.EnvironmentAccess {
    @Override
    @Invoker("isAffectedByPosition")
    boolean fabrolia$isOrderAttributePositional(EnvironmentAttribute<?> attribute);
}
