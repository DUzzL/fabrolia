package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LivingEntity.class)
abstract class CrowdLivingEffectsMixin {
    @WrapOperation(method = "pushEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/LivingEntity;doPush(Lnet/minecraft/world/entity/Entity;)V"))
    private void fabrolia$pushContact(LivingEntity self, Entity other, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive() && !CrowdPhase.pushIsOrdered(self, other)) {
            CrowdPhase.runOnCoordinator(() -> original.call(self, other));
        } else {
            original.call(self, other);
        }
    }

    @WrapMethod(method = "remove(Lnet/minecraft/world/entity/Entity$RemovalReason;)V")
    private void fabrolia$removeLiving(Entity.RemovalReason reason, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(() -> original.call(reason));
        else original.call(reason);
    }

    @WrapMethod(method = "startSleeping")
    private boolean fabrolia$occupyBed(BlockPos pos, Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(pos)) : original.call(pos);
    }

    @WrapMethod(method = "stopSleeping")
    private void fabrolia$leaveBed(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}
