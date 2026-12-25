package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import org.spongepowered.asm.mixin.Mixin;

/**
 * A trident with Loyalty that starts its way back inside a Nether portal has left the level. While its transfer
 * waited, the owner beside the portal picked up a copy, the trident's removal was refused, and it arrived in the
 * other dimension as well.
 */
@Mixin(AbstractArrow.class)
public abstract class ArrowPortalReservationMixin {
    @WrapMethod(method = "playerTouch")
    private void fabrolia$departedArrowIsGone(Player player, Operation<Void> original) {
        if (NetherPortalTransfers.isSourceMutationBlocked(this)) return;
        original.call(player);
    }
}
