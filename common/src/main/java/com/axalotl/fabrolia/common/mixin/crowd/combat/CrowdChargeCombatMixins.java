package com.axalotl.fabrolia.common.mixin.crowd.combat;

import com.axalotl.fabrolia.common.regions.crowd.CrowdCombat;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.ChargeAttack;
import net.minecraft.world.entity.ai.behavior.RamTarget;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.goat.Goat;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.KineticWeapon;
import net.minecraft.world.item.component.PiercingWeapon;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(ChargeAttack.class)
abstract class CrowdChargeAttackMixin {
    @WrapMethod(method = "tick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/animal/Animal;J)V")
    private void fabrolia$charge(ServerLevel level, Animal attacker, long tick, Operation<Void> original) {
        // The active charge performs a live contact search, hurt, and a separate knockback.
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(() -> original.call(level, attacker, tick));
        else original.call(level, attacker, tick);
    }
}

@Mixin(RamTarget.class)
abstract class CrowdRamTargetMixin {
    @WrapMethod(method = "tick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/animal/goat/Goat;J)V")
    private void fabrolia$ram(ServerLevel level, Goat goat, long tick, Operation<Void> original) {
        // Shield wear, post-attack effects and knockback must observe the same victim as the hit.
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(() -> original.call(level, goat, tick));
        else original.call(level, goat, tick);
    }
}

@Mixin(KineticWeapon.class)
abstract class CrowdKineticWeaponMixin {
    @WrapMethod(method = "damageEntities(Lnet/minecraft/world/item/ItemStack;ILnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;)V")
    private void fabrolia$chargeWithSpear(ItemStack weapon, int remaining, LivingEntity attacker, EquipmentSlot slot,
                                         Operation<Void> original) {
        // Hit scan, victim velocity/rider changes, durability and the weapon's hit bookkeeping belong together.
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(() -> original.call(weapon, remaining, attacker, slot));
        else original.call(weapon, remaining, attacker, slot);
    }
}

@Mixin(PiercingWeapon.class)
abstract class CrowdPiercingWeaponMixin {
    @WrapMethod(method = "attack(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;)V")
    private void fabrolia$pierce(LivingEntity attacker, EquipmentSlot slot, Operation<Void> original) {
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(() -> original.call(attacker, slot));
        else original.call(attacker, slot);
    }
}
