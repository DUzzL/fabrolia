package com.axalotl.fabrolia.common.mixin.mobs;

import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

@Mixin(WitherBoss.class)
abstract class MobBossMixin {
    @WrapOperation(method = "customServerAiStep", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerBossEvent;setProgress(F)V"))
    private void fabrolia$progress(ServerBossEvent bar, float progress, Operation<Void> original) {
        if (!IslandMainCall.inIslandTick()) original.call(bar, progress);
        else if (bar.getProgress() != progress) {
            // Tracking owns the audience on Main, including the first and last viewer.
            Runnable send = () -> IslandMainCall.run("wither boss bar", () -> original.call(bar, progress));
            if (!MobTurn.record(send)) send.run();
        }
    }
}

@Mixin(EnderDragon.class)
abstract class DragonTurnMixin {
    @WrapMethod(method = {"knockBack", "hurt(Lnet/minecraft/server/level/ServerLevel;Ljava/util/List;)V"})
    private void fabrolia$contact(ServerLevel level, List<Entity> entities, Operation<Void> original) {
        if (!MobTurn.active()) original.call(level, entities);
        else if (!entities.isEmpty()) MobTurn.record(() -> original.call(level, entities));
    }

    @WrapOperation(method = "aiStep", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/dimension/end/EnderDragonFight;updateDragon(Lnet/minecraft/world/entity/boss/enderdragon/EnderDragon;)V"))
    private void fabrolia$update(EnderDragonFight fight, EnderDragon dragon, Operation<Void> original) {
        if (!MobTurn.active() || !MobTurn.record(() -> original.call(fight, dragon))) original.call(fight, dragon);
    }

    @Inject(method = "tickDeath", at = @At("HEAD"))
    private void fabrolia$death(CallbackInfo ci) { MobTurn.gate("dragon-death"); }

    @Inject(method = {"hurtServer", "hurt(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/boss/enderdragon/EnderDragonPart;Lnet/minecraft/world/damagesource/DamageSource;F)Z"}, at = @At("HEAD"))
    private void fabrolia$partDamage(CallbackInfoReturnable<Boolean> cir) { MobTurn.gate("dragon-hurt"); }
}
