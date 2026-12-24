package com.axalotl.fabrolia.common.mixin.crowd.combat;

import com.axalotl.fabrolia.common.regions.crowd.CrowdCombat;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.cubemob.AbstractCubeMob;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(AbstractCubeMob.class)
abstract class CrowdCubeCombatMixin {
    @WrapMethod(method = "dealDamage(Lnet/minecraft/world/entity/LivingEntity;)V")
    private void fabrolia$contactAttack(LivingEntity victim, Operation<Void> original) {
        // Ordered contact only licenses the normal velocity push, not damage or its callbacks.
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(() -> original.call(victim));
        else original.call(victim);
    }

    @WrapMethod(method = "remove(Lnet/minecraft/world/entity/Entity$RemovalReason;)V")
    private void fabrolia$splitAndRemove(Entity.RemovalReason reason, Operation<Void> original) {
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(() -> original.call(reason));
        else original.call(reason);
    }
}
