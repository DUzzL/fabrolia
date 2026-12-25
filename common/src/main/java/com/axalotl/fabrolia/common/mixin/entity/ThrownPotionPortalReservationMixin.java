package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.entity.projectile.throwableitemprojectile.AbstractThrownPotion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/** Water puts out no fire of an entity that waits for its Nether side, and gives no axolotl there its air back. */
@Mixin(AbstractThrownPotion.class)
public abstract class ThrownPotionPortalReservationMixin {
    @ModifyExpressionValue(method = "affectEntitiesAround", require = 2, at = {
            @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getEntitiesOfClass(Ljava/lang/Class;"
                    + "Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;)Ljava/util/List;"),
            @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getEntitiesOfClass(Ljava/lang/Class;"
                    + "Lnet/minecraft/world/phys/AABB;)Ljava/util/List;")})
    private List<?> fabrolia$waterMissesDepartedEntities(List<?> found) {
        for (Object entity : found) {
            if (NetherPortalTransfers.isSourceMutationBlocked(entity)) {
                return found.stream().filter(other -> !NetherPortalTransfers.isSourceMutationBlocked(other)).toList();
            }
        }
        return found;
    }
}
