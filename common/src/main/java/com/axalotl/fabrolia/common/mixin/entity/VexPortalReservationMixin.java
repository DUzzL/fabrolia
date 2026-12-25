package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.entity.monster.Vex;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The life of an evoker's vex that has just entered a Nether portal goes on at its copy. The vex itself takes no damage
 * any more, so the one hit per second that is due in this tick would be lost.
 */
@Mixin(Vex.class)
public abstract class VexPortalReservationMixin {
    @ModifyExpressionValue(method = "tick", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/monster/Vex;hasLimitedLife:Z", opcode = Opcodes.GETFIELD))
    private boolean fabrolia$departedVexTakesItsLifeAlong(boolean limited) {
        return limited && !NetherPortalTransfers.hasDepartedThisTick(this);
    }
}
