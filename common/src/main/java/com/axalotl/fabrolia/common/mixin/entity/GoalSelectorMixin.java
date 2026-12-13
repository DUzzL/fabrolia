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
 * Preserve insertion order: equal-priority goals compete in that order, and
 * each {@code canUse} call can draw from the mob's random.
 *
 * <p>Without regions, {@code PathfinderMob.isPanicking} can traverse a peer's
 * goals while their owner edits membership. Use the same ordered snapshot set
 * for the selector's lifetime, since runtime toggles can take an existing mob
 * into flat parallel ticking.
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
