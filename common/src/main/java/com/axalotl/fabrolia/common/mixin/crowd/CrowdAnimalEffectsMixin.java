package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.goal.BreedGoal;
import net.minecraft.world.entity.ai.goal.EatBlockGoal;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.chicken.Chicken;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(Animal.class)
abstract class CrowdAnimalEffectsMixin {
    @WrapMethod(method = "spawnChildFromBreeding")
    private void fabrolia$birth(ServerLevel level, Animal partner, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(() -> original.call(level, partner));
        else original.call(level, partner);
    }
}

@Mixin(BreedGoal.class)
abstract class CrowdAnimalBreedGoalEffectsMixin {
    @Shadow @Final protected Animal animal;
    @Shadow protected Animal partner;

    @WrapMethod(method = "breed")
    private void fabrolia$breed(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            CrowdPhase.runOnCoordinator(() -> {
                // Two distant goals can have selected the same partner. Do not commit a
                // second birth after the earlier birth changed age/love while we waited.
                if (partner.isAlive() && !partner.isPanicking() && animal.canMate(partner)
                        && animal.distanceToSqr(partner) < 9.0) original.call();
            });
        } else {
            original.call();
        }
    }
}

@Mixin(EatBlockGoal.class)
abstract class CrowdGrazingEffectsMixin extends Goal {
    @Shadow private int eatAnimationTick;

    @WrapMethod(method = "tick")
    private void fabrolia$graze(Operation<Void> original) {
        // Vanilla decrements before the bite. The animation is entirely local outside its bite window.
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()
                && Math.max(0, eatAnimationTick - 1) == adjustedTickDelay(4)) {
            CrowdPhase.runOnCoordinator(original::call);
        } else {
            original.call();
        }
    }
}

@Mixin(Chicken.class)
abstract class CrowdChickenEffectsMixin {
    @Shadow public int eggTime;

    @WrapMethod(method = "aiStep")
    private void fabrolia$layEgg(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive() && eggTime <= 1) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}
