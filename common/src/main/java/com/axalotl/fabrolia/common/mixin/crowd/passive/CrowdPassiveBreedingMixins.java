package com.axalotl.fabrolia.common.mixin.crowd.passive;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.AnimalMakeLove;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.goal.BreedGoal;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.frog.Frog;
import net.minecraft.world.entity.animal.sniffer.Sniffer;
import org.spongepowered.asm.mixin.Mixin;

@Mixin({Frog.class, Sniffer.class})
abstract class CrowdBirthOverrideMixin {
    // Both overrides bypass Animal.spawnChildFromBreeding; the frog writes pregnancy memory
    // and the sniffer spawns the egg item after finalizing the live pair.
    @WrapMethod(method = "spawnChildFromBreeding")
    private void fabrolia$birth(ServerLevel level, Animal partner, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            CrowdPhase.runOnCoordinator(() -> original.call(level, partner));
        } else {
            original.call(level, partner);
        }
    }
}

@Mixin(targets = {
        "net.minecraft.world.entity.animal.fox.Fox$FoxBreedGoal",
        "net.minecraft.world.entity.animal.turtle.Turtle$TurtleBreedGoal"
})
abstract class CrowdBreedGoalOverrideMixin extends BreedGoal {
    protected CrowdBreedGoalOverrideMixin(Animal animal, double speed) {
        super(animal, speed);
    }

    // These overrides do not call BreedGoal.breed or Animal.spawnChildFromBreeding.
    @WrapMethod(method = "breed")
    private void fabrolia$breed(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            CrowdPhase.runOnCoordinator(() -> {
                if (partner.isAlive() && !partner.isPanicking() && animal.canMate(partner)
                        && animal.distanceToSqr(partner) < 9.0) original.call();
            });
        } else {
            original.call();
        }
    }
}

@Mixin(Behavior.class)
abstract class CrowdBrainBreedingMixin {
    // AnimalMakeLove.start assumes its earlier partner search still succeeds. Protect the
    // Behavior entry, not just the birth: the two partners' memories change in start and tick.
    @WrapMethod(method = "tryStart")
    private boolean fabrolia$selectPartner(ServerLevel level, LivingEntity body, long time, Operation<Boolean> original) {
        return (Object) this instanceof AnimalMakeLove && ((Animal) body).isInLove()
                && CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(level, body, time))
                : original.call(level, body, time);
    }

    @WrapMethod(method = "tickOrStop")
    private void fabrolia$breedPair(ServerLevel level, LivingEntity body, long time, Operation<Void> original) {
        if ((Object) this instanceof AnimalMakeLove && body.getBrain().hasMemoryValue(MemoryModuleType.BREED_TARGET)
                && CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            CrowdPhase.runOnCoordinator(() -> original.call(level, body, time));
        } else {
            original.call(level, body, time);
        }
    }
}
