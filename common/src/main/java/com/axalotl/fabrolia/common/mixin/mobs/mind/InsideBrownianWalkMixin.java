package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.util.Util;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.behavior.InsideBrownianWalk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

@Mixin(InsideBrownianWalk.class)
abstract class InsideBrownianWalkMixin {
    // Collections.shuffle otherwise draws from one JVM-wide source in carrier order.
    @WrapOperation(method = "lambda$create$2", at = @At(value = "INVOKE",
            target = "Ljava/util/Collections;shuffle(Ljava/util/List;)V"))
    private static void fabrolia$shuffle(List<?> choices, Operation<Void> original, @Local(argsOnly = true) PathfinderMob actor) {
        if (MobTurn.active()) Util.shuffle(choices, actor.getRandom());
        else original.call(choices);
    }
}
