package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.utils.OwnOneShot;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.entity.monster.warden.WardenAi;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Every warden puts off its digging with its own behaviour, see {@link OwnOneShot}. */
@Mixin(WardenAi.class)
public abstract class WardenAiMixin {

    @ModifyExpressionValue(method = "initFightActivity", at = @At(value = "FIELD", opcode = Opcodes.GETSTATIC,
            target = "Lnet/minecraft/world/entity/monster/warden/WardenAi;"
                    + "DIG_COOLDOWN_SETTER:Lnet/minecraft/world/entity/ai/behavior/BehaviorControl;"))
    private static BehaviorControl<Warden> fabrolia$ownDigCooldownSetter(BehaviorControl<Warden> shared) {
        return shared instanceof OneShot<Warden> oneShot ? new OwnOneShot<>(oneShot) : shared;
    }
}
