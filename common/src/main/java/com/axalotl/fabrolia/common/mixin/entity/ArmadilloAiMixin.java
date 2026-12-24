package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.utils.OwnOneShot;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.animal.armadillo.Armadillo;
import net.minecraft.world.entity.animal.armadillo.ArmadilloAi;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Every armadillo unrolls with its own behaviour, see {@link OwnOneShot}. */
@Mixin(ArmadilloAi.class)
public abstract class ArmadilloAiMixin {

    @ModifyExpressionValue(method = "initCoreActivity", at = @At(value = "FIELD", opcode = Opcodes.GETSTATIC,
            target = "Lnet/minecraft/world/entity/animal/armadillo/ArmadilloAi;"
                    + "ARMADILLO_ROLLING_OUT:Lnet/minecraft/world/entity/ai/behavior/OneShot;"))
    private static OneShot<Armadillo> fabrolia$ownRollingOut(OneShot<Armadillo> shared) {
        return new OwnOneShot<>(shared);
    }
}
