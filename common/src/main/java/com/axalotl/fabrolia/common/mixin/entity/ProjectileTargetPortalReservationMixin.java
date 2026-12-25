package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;

/**
 * An entity that waits for its Nether side has left the level. It takes no damage, but it still stood in the way: an
 * arrow bounced off it that flies on through the portal in vanilla.
 */
@Mixin(Entity.class)
public abstract class ProjectileTargetPortalReservationMixin {
    @WrapMethod(method = "canBeHitByProjectile")
    private boolean fabrolia$departedEntityIsNoTarget(Operation<Boolean> original) {
        return original.call() && !NetherPortalTransfers.isSourceMutationBlocked(this);
    }
}
