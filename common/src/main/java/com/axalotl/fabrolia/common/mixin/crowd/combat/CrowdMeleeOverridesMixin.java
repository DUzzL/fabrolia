package com.axalotl.fabrolia.common.mixin.crowd.combat;

import com.axalotl.fabrolia.common.regions.crowd.CrowdCombat;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.bee.Bee;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.animal.panda.Panda;
import net.minecraft.world.entity.monster.Zoglin;
import net.minecraft.world.entity.monster.Ravager;
import net.minecraft.world.entity.monster.creaking.Creaking;
import net.minecraft.world.entity.monster.hoglin.Hoglin;
import net.minecraft.world.entity.monster.skeleton.WitherSkeleton;
import net.minecraft.world.entity.monster.spider.CaveSpider;
import net.minecraft.world.entity.monster.zombie.Frostbite;
import net.minecraft.world.entity.monster.zombie.Husk;
import net.minecraft.world.entity.monster.zombie.Zombie;
import org.spongepowered.asm.mixin.Mixin;

// The base Mob guard does not cover pre/post-super effects, or overrides that bypass it.
@Mixin({Bee.class, IronGolem.class, Panda.class, Zoglin.class, Creaking.class, Hoglin.class,
        WitherSkeleton.class, CaveSpider.class, Frostbite.class, Husk.class, Zombie.class, Ravager.class})
abstract class CrowdMeleeOverridesMixin {
    @WrapMethod(method = "doHurtTarget(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;)Z")
    private boolean fabrolia$attack(ServerLevel level, Entity target, Operation<Boolean> original) {
        return CrowdCombat.needsStop() ? CrowdPhase.callOnCoordinator(() -> original.call(level, target))
                : original.call(level, target);
    }
}
