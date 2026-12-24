package com.axalotl.fabrolia.common.mixin.crowd.passive;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.TryLaySpawnOnFluidNearLand;
import net.minecraft.world.entity.ai.behavior.declarative.MemoryAccessor;
import net.minecraft.world.entity.animal.bee.Bee;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Bee.class)
abstract class CrowdBeeHiveStatusMixin {
    @Shadow public abstract boolean hasHive();

    @WrapMethod(method = "isHiveValid")
    private boolean fabrolia$validateHive(Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive() && hasHive()
                ? CrowdPhase.callOnCoordinator(original::call) : original.call();
    }
}

@Mixin(targets = "net.minecraft.world.entity.animal.bee.Bee$BeeEnterHiveGoal")
abstract class CrowdBeeEnterHiveMixin {
    @Shadow @Final private Bee this$0;
    @Shadow public abstract boolean canBeeUse();

    @WrapMethod(method = "canBeeUse")
    private boolean fabrolia$inspectHive(Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive() && this$0.hasHive()
                ? CrowdPhase.callOnCoordinator(original::call) : original.call();
    }

    @WrapMethod(method = "start")
    private void fabrolia$occupyHive(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            CrowdPhase.runOnCoordinator(() -> {
                // Another bee may have taken the last place since this goal was selected.
                if (canBeeUse()) original.call();
            });
        } else {
            original.call();
        }
    }
}

@Mixin(targets = {
        "net.minecraft.world.entity.animal.bee.Bee$BeeLocateHiveGoal",
        "net.minecraft.world.entity.animal.bee.Bee$BeeGoToHiveGoal"
})
abstract class CrowdBeeWantsHiveMixin {
    // Enter before BeeMixin acquires its region monitor; the body can look up a hive BE.
    @WrapOperation(method = "canBeeUse", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/entity/animal/bee/Bee;wantsToEnterHive()Z"))
    private boolean fabrolia$wantsHive(Bee bee, Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(bee)) : original.call(bee);
    }
}

@Mixin(targets = "net.minecraft.world.entity.animal.bee.Bee$BeeLocateHiveGoal")
abstract class CrowdBeeFindHiveMixin {
    @WrapMethod(method = "start")
    private void fabrolia$findHive(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(targets = {
        "net.minecraft.world.entity.animal.bee.Bee$BeeGrowCropGoal",
        "net.minecraft.world.entity.animal.rabbit.Rabbit$RaidGardenGoal",
        "net.minecraft.world.entity.animal.turtle.Turtle$TurtleLayEggGoal"
})
abstract class CrowdCropAndEggGoalMixin {
    // The effective goals read the block, decide and change it; a fence only at setBlock
    // would keep two readers from seeing each other's writes until too late.
    @WrapMethod(method = "tick")
    private void fabrolia$editBlock(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(targets = "net.minecraft.world.entity.animal.fox.Fox$FoxEatBerriesGoal")
abstract class CrowdFoxHarvestMixin {
    @WrapMethod(method = "onReachedTarget")
    private void fabrolia$harvest(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(TryLaySpawnOnFluidNearLand.class)
abstract class CrowdFrogspawnMixin {
    @WrapMethod(method = "lambda$create$2")
    private static boolean fabrolia$laySpawn(Block block, MemoryAccessor<?, ?> pregnancy, ServerLevel level,
                                            LivingEntity frog, long time, Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive() && frog.onGround() && !frog.isInWater()
                ? CrowdPhase.callOnCoordinator(() -> original.call(block, pregnancy, level, frog, time))
                : original.call(block, pregnancy, level, frog, time);
    }
}
