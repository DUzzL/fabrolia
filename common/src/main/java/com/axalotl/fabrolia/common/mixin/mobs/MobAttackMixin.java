package com.axalotl.fabrolia.common.mixin.mobs;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.goal.MeleeAttackGoal;
import net.minecraft.world.entity.monster.cubemob.AbstractCubeMob;
import net.minecraft.world.level.gamerules.GameRules;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(MeleeAttackGoal.class)
abstract class MobAttackMixin {
    @Shadow @Final protected PathfinderMob mob;

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/goal/MeleeAttackGoal;checkAndPerformAttack(Lnet/minecraft/world/entity/LivingEntity;)V"))
    private void fabrolia$attack(MeleeAttackGoal goal, LivingEntity target, Operation<Void> original) {
        if (!MobTurn.active()) original.call(goal, target);
        else MobTurn.record(() -> {
            if (mob.getTarget() != target || !mob.isAlive() || !target.isAlive()) return;
            // An earlier block change or move can invalidate sight cached in the parallel part.
            mob.getSensing().tick();
            original.call(goal, target);
        });
    }
}

@Mixin(AbstractCubeMob.class)
abstract class CubePushMixin {
    @WrapOperation(method = "push", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/monster/cubemob/AbstractCubeMob;dealDamage(Lnet/minecraft/world/entity/LivingEntity;)V"))
    private void fabrolia$contact(AbstractCubeMob cube, LivingEntity target, Operation<Void> original) {
        if (!MobTurn.active() || !MobTurn.record(() -> original.call(cube, target))) original.call(cube, target);
    }
}

@Mixin(LivingEntity.class)
abstract class MobCrammingMixin {
    @WrapOperation(method = "aiStep", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/LivingEntity;pushEntities()V"))
    private void fabrolia$livePushes(LivingEntity mob, Operation<Void> original) {
        MobTurn turn = MobTurn.enterPush();
        try {
            original.call(mob);
        } finally {
            if (turn != null) turn.leavePush();
        }
    }

    @WrapOperation(method = "pushEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/LivingEntity;hurtServer(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/damagesource/DamageSource;F)Z"))
    private boolean fabrolia$cramming(LivingEntity mob, ServerLevel level, DamageSource source,
                                      float damage, Operation<Boolean> original) {
        if (!MobTurn.active()) return original.call(mob, level, source, damage);
        // The result is discarded. Keep the original random draw, not the old count of living neighbours.
        MobTurn.record(() -> {
            int limit = level.getGameRules().get(GameRules.MAX_ENTITY_CRAMMING);
            if (!mob.isAlive() || limit == 0) return;
            for (Entity peer : level.getPushableEntities(mob, mob.getBoundingBox())) {
                if (!peer.isPassenger() && --limit == 0) {
                    original.call(mob, level, source, damage);
                    break;
                }
            }
        });
        return false;
    }
}
