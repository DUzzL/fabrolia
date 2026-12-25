package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import net.minecraft.world.entity.vehicle.minecart.MinecartSpawner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A spawner cart that has just entered a Nether portal takes its delay along as it is. Counted down here, a cart whose
 * delay ends in this tick would start a new one before it is copied, and nothing would spawn on the other side.
 */
@Mixin(MinecartSpawner.class)
public abstract class MinecartSpawnerPortalReservationMixin {
    @WrapWithCondition(method = "tick", at = @At(value = "INVOKE", target = "Ljava/lang/Runnable;run()V"))
    private boolean fabrolia$departedSpawnerWaits(Runnable ticker) {
        return !NetherPortalTransfers.hasDepartedThisTick(this);
    }
}
