package com.axalotl.fabrolia.common.mixin.crowd.combat;

import com.axalotl.fabrolia.common.regions.crowd.CrowdCombat;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.entity.animal.golem.SnowGolem;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.monster.illager.Illusioner;
import net.minecraft.world.entity.monster.illager.Pillager;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
import net.minecraft.world.entity.monster.zombie.Drowned;
import net.minecraft.world.entity.monster.zombie.Frostbite;
import org.spongepowered.asm.mixin.Mixin;

@Mixin({AbstractSkeleton.class, Drowned.class, Frostbite.class, Illusioner.class, Llama.class, Piglin.class,
        Pillager.class, SnowGolem.class, Witch.class})
abstract class CrowdRangedAttacksMixin {
    @WrapMethod(method = "performRangedAttack(Lnet/minecraft/world/entity/LivingEntity;F)V")
    private void fabrolia$fire(LivingEntity victim, float power, Operation<Void> original) {
        // Aim, ammo/equipment effects and spawn form one transaction. Projectile ticks remain owner-only.
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(() -> original.call(victim, power));
        else original.call(victim, power);
    }
}
