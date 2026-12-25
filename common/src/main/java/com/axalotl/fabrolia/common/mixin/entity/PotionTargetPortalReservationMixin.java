package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;

/**
 * A splash potion and the cloud of a lingering one ask this of everybody they reach. Who waits for the Nether side has
 * left the level: the effect would arrive with them, and the cloud would shrink for them.
 */
@Mixin(LivingEntity.class)
public abstract class PotionTargetPortalReservationMixin {
    @WrapMethod(method = "isAffectedByPotions")
    private boolean fabrolia$departedEntityIsOutOfReach(Operation<Boolean> original) {
        return original.call() && !NetherPortalTransfers.isSourceMutationBlocked(this);
    }
}
