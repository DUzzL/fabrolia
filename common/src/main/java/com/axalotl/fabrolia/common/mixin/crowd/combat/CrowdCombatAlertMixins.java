package com.axalotl.fabrolia.common.mixin.crowd.combat;

import com.axalotl.fabrolia.common.regions.crowd.CrowdCombat;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.ai.goal.target.HurtByTargetGoal;
import net.minecraft.world.entity.ai.goal.target.ResetUniversalAngerTargetGoal;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.entity.monster.zombie.ZombifiedPiglin;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin({HurtByTargetGoal.class, ZombifiedPiglin.class})
abstract class CrowdTargetAlertMixin {
    @WrapMethod(method = "alertOthers()V")
    private void fabrolia$alertOthers(Operation<Void> original) {
        // The receivers are live mobs, not necessarily contact-plan predecessors.
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(ResetUniversalAngerTargetGoal.class)
abstract class CrowdUniversalAngerMixin {
    @Shadow @Final private boolean alertOthersOfSameType;

    @WrapMethod(method = "start()V")
    private void fabrolia$resetAnger(Operation<Void> original) {
        if (alertOthersOfSameType && CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(targets = "net.minecraft.world.entity.raid.Raider$HoldGroundAttackGoal")
abstract class CrowdRaiderShoutMixin {
    @WrapMethod(method = {"start()V", "stop()V"})
    private void fabrolia$shareTarget(Operation<Void> original) {
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(targets = "net.minecraft.world.entity.monster.PatrollingMonster$LongDistancePatrolGoal")
abstract class CrowdPatrolTargetMixin {
    @WrapMethod(method = "tick()V")
    private void fabrolia$choosePatrolRoute(Operation<Void> original) {
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(targets = "net.minecraft.world.entity.monster.Vex$VexCopyOwnerTargetGoal")
abstract class CrowdVexOwnerTargetMixin {
    @Shadow @Final private Vex this$0;

    @WrapMethod(method = "canUse()Z")
    private boolean fabrolia$readOwnerTarget(Operation<Boolean> original) {
        return this$0.getOwnerReference() != null && CrowdCombat.needsStop()
                ? CrowdPhase.callOnCoordinator(original::call) : original.call();
    }

    @WrapMethod(method = "start()V")
    private void fabrolia$copyOwnerTarget(Operation<Void> original) {
        if (this$0.getOwnerReference() != null && CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}
