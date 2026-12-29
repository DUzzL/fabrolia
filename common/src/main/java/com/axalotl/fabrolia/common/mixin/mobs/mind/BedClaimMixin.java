package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.ValidateNearbyPoi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ValidateNearbyPoi.class)
abstract class BedClaimMixin {
    // Occupation discovered by this behavior can clear HOME and release the ticket.
    @WrapOperation(method = "lambda$create$2", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/behavior/ValidateNearbyPoi;bedIsOccupied(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/LivingEntity;)Z"))
    private static boolean fabrolia$occupied(ServerLevel level, BlockPos pos, LivingEntity body,
            Operation<Boolean> original) {
        if (!original.call(level, pos, body)) return false;
        return !MobTurn.gate("occupied bed") || original.call(level, pos, body);
    }
}
