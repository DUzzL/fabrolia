package com.axalotl.fabrolia.common.mixin.entity;

import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * CopyOnWriteArraySet preserves insertion order (equal-priority goals draw from RNG in that order)
 * while allowing cross-thread reads (e.g. {@code PathfinderMob.isPanicking}) under flat parallel ticking.
 */
@Mixin(GoalSelector.class)
public class GoalSelectorMixin {

    @Shadow
    @Final
    @Mutable
    private Set<WrappedGoal> availableGoals;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$orderedConcurrentGoals(CallbackInfo ci) {
        this.availableGoals = this.availableGoals.isEmpty()
                ? new CopyOnWriteArraySet<>()
                : new CopyOnWriteArraySet<>(this.availableGoals);
    }
}
