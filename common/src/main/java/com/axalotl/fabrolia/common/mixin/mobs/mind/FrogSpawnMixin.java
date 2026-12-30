package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.ai.behavior.TryLaySpawnOnFluidNearLand;
import net.minecraft.world.level.BlockGetter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(TryLaySpawnOnFluidNearLand.class)
abstract class FrogSpawnMixin {
    // A source can freeze after the first search. Repeat both support tests, then let vanilla check the air above.
    @WrapOperation(method = "lambda$create$2", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/FrogspawnBlock;supportsFrogSpawn(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)Z"))
    private static boolean fabrolia$liveWater(BlockGetter level, BlockPos pos, Operation<Boolean> original) {
        if (!original.call(level, pos)) return false;
        if (!MobTurn.gate("frogspawn")) return true;
        return level.getBlockState(pos).getCollisionShape(level, pos).getFaceShape(Direction.UP).isEmpty()
                && original.call(level, pos);
    }
}
