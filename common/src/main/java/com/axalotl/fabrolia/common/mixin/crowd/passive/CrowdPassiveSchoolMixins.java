package com.axalotl.fabrolia.common.mixin.crowd.passive;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.ai.goal.FollowFlockLeaderGoal;
import net.minecraft.world.entity.animal.fish.AbstractSchoolingFish;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import static com.axalotl.fabrolia.common.regions.crowd.CrowdPassive.SCHOOL_MEMBERSHIP;

@Mixin(FollowFlockLeaderGoal.class)
abstract class CrowdFishSchoolGoalMixin {
    @Shadow private int nextStartTick;

    @WrapMethod(method = "canUse")
    private boolean fabrolia$chooseSchool(Operation<Boolean> original) {
        // A positive countdown cannot scan or join; its membership reads still need
        // the same lock as a discovery initiated by another fish.
        if (CrowdPhase.active() && !CrowdPhase.inExclusive() && nextStartTick <= 0) {
            return CrowdPhase.callOnCoordinator(() -> fabrolia$checkSchool(original));
        }
        return fabrolia$checkSchool(original);
    }

    @Unique
    private static boolean fabrolia$checkSchool(Operation<Boolean> original) {
        synchronized (SCHOOL_MEMBERSHIP) {
            return original.call();
        }
    }

    @WrapMethod(method = "canContinueToUse")
    private boolean fabrolia$checkLeader(Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(original::call) : original.call();
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/entity/animal/fish/AbstractSchoolingFish;pathToLeader()V"))
    private void fabrolia$pathToLeader(AbstractSchoolingFish fish, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(() -> original.call(fish));
        else original.call(fish);
    }

    @WrapMethod(method = "stop")
    private void fabrolia$leaveSchool(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(AbstractSchoolingFish.class)
abstract class CrowdFishSchoolStateMixin {
    @WrapMethod(method = {"hasFollowers", "isFollower", "canBeFollowed"})
    private boolean fabrolia$schoolState(Operation<Boolean> original) {
        synchronized (SCHOOL_MEMBERSHIP) {
            return original.call();
        }
    }

    @WrapMethod(method = "startFollowing")
    private AbstractSchoolingFish fabrolia$join(AbstractSchoolingFish leader, Operation<AbstractSchoolingFish> original) {
        synchronized (SCHOOL_MEMBERSHIP) {
            return original.call(leader);
        }
    }

    @WrapMethod(method = "stopFollowing")
    private void fabrolia$leave(Operation<Void> original) {
        synchronized (SCHOOL_MEMBERSHIP) {
            original.call();
        }
    }

    @WrapOperation(method = {"inRangeOfLeader", "pathToLeader"}, at = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
            target = "Lnet/minecraft/world/entity/animal/fish/AbstractSchoolingFish;leader:Lnet/minecraft/world/entity/animal/fish/AbstractSchoolingFish;"))
    private AbstractSchoolingFish fabrolia$readLeader(AbstractSchoolingFish fish, Operation<AbstractSchoolingFish> original) {
        synchronized (SCHOOL_MEMBERSHIP) {
            return original.call(fish);
        }
    }

    @WrapOperation(method = "tick", at = @At(value = "FIELD", opcode = Opcodes.PUTFIELD,
            target = "Lnet/minecraft/world/entity/animal/fish/AbstractSchoolingFish;schoolSize:I"))
    private void fabrolia$repairSchool(AbstractSchoolingFish fish, int size, Operation<Void> original) {
        Runnable repair = () -> {
            synchronized (SCHOOL_MEMBERSHIP) {
                // After the first, unlocked isolation probe, a different fish may have joined.
                if (fish.level().getEntitiesOfClass(fish.getClass(), fish.getBoundingBox().inflate(8.0)).size() <= 1) {
                    original.call(fish, size);
                }
            }
        };
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(repair);
        else repair.run();
    }
}
