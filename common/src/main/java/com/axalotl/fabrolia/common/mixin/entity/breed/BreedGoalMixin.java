package com.axalotl.fabrolia.common.mixin.entity.breed;

import com.axalotl.fabrolia.common.parallelised.utils.FlatBreeding;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.ai.goal.BreedGoal;
import net.minecraft.world.entity.animal.Animal;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** Covers every goal that overrides {@code breed()}, such as those of the turtle and the fox. */
@Mixin(BreedGoal.class)
public abstract class BreedGoalMixin {

    @Shadow
    protected @Nullable Animal partner;

    @WrapOperation(method = "tick",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/ai/goal/BreedGoal;breed()V"))
    private void fabrolia$oneBirthPerPair(BreedGoal goal, Operation<Void> original) {
        FlatBreeding.run(this.partner, () -> original.call(goal));
    }
}
