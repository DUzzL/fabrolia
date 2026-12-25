package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import net.minecraft.world.entity.Leashable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.util.function.Predicate;

/**
 * A leashed mob that waits for its Nether side has left the level. A click on a fence or a knot could still find it
 * and tie it there, so that it arrived tied to a place in the level it had left.
 */
@Mixin(Leashable.class)
public interface LeashPortalReservationMixin {
    @ModifyVariable(method = "leashableInArea(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/phys/Vec3;"
            + "Ljava/util/function/Predicate;)Ljava/util/List;", at = @At("HEAD"), argsOnly = true)
    private static Predicate<Leashable> fabrolia$departedMobIsNotFound(Predicate<Leashable> test) {
        return mob -> test.test(mob) && !NetherPortalTransfers.isSourceMutationBlocked(mob);
    }
}
