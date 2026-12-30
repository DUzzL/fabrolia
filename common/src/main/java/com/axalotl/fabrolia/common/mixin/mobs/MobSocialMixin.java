package com.axalotl.fabrolia.common.mixin.mobs;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.ai.goal.OfferFlowerGoal;
import net.minecraft.world.entity.monster.PatrollingMonster;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(NeutralMob.class)
interface MobSocialMixin {
    @Inject(method = "forgetCurrentTargetAndRefreshUniversalAnger", at = @At("HEAD"), cancellable = true)
    private void fabrolia$anger(CallbackInfo ci) {
        if (MobTurn.active() && !MobTurn.owns((Entity) this)
                && MobTurn.record(((NeutralMob) this)::forgetCurrentTargetAndRefreshUniversalAnger)) ci.cancel();
    }
}

@Mixin(PatrollingMonster.class)
abstract class PatrolTargetMixin {
    @Inject(method = "setPatrolTarget", at = @At("HEAD"), cancellable = true)
    private void fabrolia$patrol(BlockPos point, CallbackInfo ci) {
        PatrollingMonster mob = (PatrollingMonster) (Object) this;
        if (MobTurn.active() && !MobTurn.owns(mob)) {
            BlockPos target = point.immutable();
            MobTurn.record(() -> mob.setPatrolTarget(target));
            ci.cancel();
        }
    }
}

@Mixin(Villager.class)
abstract class MobReputationMixin {
    @Inject(method = "setLastHurtByMob", at = @At("HEAD"), cancellable = true)
    private void fabrolia$reputation(LivingEntity attacker, CallbackInfo ci) {
        Villager actor = (Villager) (Object) this;
        if (MobTurn.active() && !MobTurn.owns(actor) && MobTurn.record(() -> actor.setLastHurtByMob(attacker))) ci.cancel();
    }
}

@Mixin(OfferFlowerGoal.class)
abstract class MobGiftMixin {
    @WrapMethod(method = "stop")
    private void fabrolia$offer(Operation<Void> original) {
        if (!MobTurn.active() || !MobTurn.record(original::call)) original.call();
    }
}
