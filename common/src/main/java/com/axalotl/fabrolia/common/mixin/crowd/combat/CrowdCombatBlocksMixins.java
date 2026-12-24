package com.axalotl.fabrolia.common.mixin.crowd.combat;

import com.axalotl.fabrolia.common.regions.crowd.CrowdCombat;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.ai.goal.BreakDoorGoal;
import net.minecraft.world.entity.ai.goal.RemoveBlockGoal;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(BreakDoorGoal.class)
abstract class CrowdBreakDoorMixin {
    @Shadow protected int breakTime;
    @Shadow protected abstract int getDoorBreakTime();

    @WrapMethod(method = "tick()V")
    private void fabrolia$breakDoor(Operation<Void> original) {
        if (breakTime + 1 == getDoorBreakTime() && CrowdCombat.needsStop()) {
            CrowdPhase.runOnCoordinator(original::call);
        } else original.call();
    }
}

@Mixin(RemoveBlockGoal.class)
abstract class CrowdRemoveEggMixin {
    @Shadow private int ticksSinceReachedGoal;

    @WrapMethod(method = "tick()V")
    private void fabrolia$removeEgg(Operation<Void> original) {
        // The counter is tested before the increment. Move the live block selection too.
        if (ticksSinceReachedGoal > 60 && CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(targets = {"net.minecraft.world.entity.monster.Enderman$EndermanLeaveBlockGoal",
        "net.minecraft.world.entity.monster.Enderman$EndermanTakeBlockGoal"})
abstract class CrowdEndermanBlocksMixin {
    @WrapMethod(method = "tick()V")
    private void fabrolia$moveBlock(Operation<Void> original) {
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(targets = "net.minecraft.world.entity.monster.Silverfish$SilverfishMergeWithStoneGoal")
abstract class CrowdSilverfishBurrowMixin {
    @Shadow private boolean doMerge;

    @WrapMethod(method = "start()V")
    private void fabrolia$burrow(Operation<Void> original) {
        if (doMerge && CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(targets = "net.minecraft.world.entity.monster.Silverfish$SilverfishWakeUpFriendsGoal")
abstract class CrowdSilverfishWakeMixin {
    @Shadow private int lookForFriends;

    @WrapMethod(method = "tick()V")
    private void fabrolia$wakeFriends(Operation<Void> original) {
        if (lookForFriends == 1 && CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}
