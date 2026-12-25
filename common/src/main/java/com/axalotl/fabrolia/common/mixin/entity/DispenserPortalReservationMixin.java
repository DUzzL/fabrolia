package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.core.dispenser.BrushArmadilloDispenseBehavior;
import net.minecraft.core.dispenser.EquipChestBehavior;
import net.minecraft.core.dispenser.EquipDispenseBehavior;
import net.minecraft.core.dispenser.EquipSulfurCubeDispenseBehavior;
import net.minecraft.core.dispenser.IgniteDispenseBehavior;
import net.minecraft.core.dispenser.ShearDispenseBehavior;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.ArrayList;
import java.util.List;

/**
 * A mob that waits for its place behind a Nether portal has left the level in vanilla. A dispenser in front
 * of the portal does not shear, brush, equip, feed or light it any more.
 */
@Mixin({ShearDispenseBehavior.class, BrushArmadilloDispenseBehavior.class, EquipDispenseBehavior.class,
        EquipChestBehavior.class, EquipSulfurCubeDispenseBehavior.class, IgniteDispenseBehavior.class})
public abstract class DispenserPortalReservationMixin {

    @ModifyExpressionValue(method = {"execute", "tryShearEntity", "tryIgniteExplosiveEntities"},
            at = @At(value = "INVOKE", target = "getEntitiesOfClass"), require = 1, allow = 1)
    private static List<Entity> fabrolia$withoutDepartedMobs(List<Entity> mobs) {
        List<Entity> present = null;
        for (int i = 0; i < mobs.size(); i++) {
            Entity mob = mobs.get(i);
            if (NetherPortalTransfers.isSourceMutationBlocked(mob)) {
                if (present == null) present = new ArrayList<>(mobs.subList(0, i));
            } else if (present != null) {
                present.add(mob);
            }
        }
        return present == null ? mobs : present;
    }
}
