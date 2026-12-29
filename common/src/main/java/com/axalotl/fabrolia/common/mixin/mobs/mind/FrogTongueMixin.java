package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.frog.ShootTongue;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ShootTongue.class)
abstract class FrogTongueMixin {
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/LivingEntity;setDeltaMovement(Lnet/minecraft/world/phys/Vec3;)V"))
    private void fabrolia$pull(LivingEntity target, Vec3 velocity, Operation<Void> original) {
        if (MobTurn.active()) {
            MobTurn.record(() -> {
                if (target.isAlive()) original.call(target, velocity);
            });
        } else original.call(target, velocity);
    }

    @Inject(method = "eatEntity", at = @At("HEAD"))
    private void fabrolia$eat(CallbackInfo ci) {
        MobTurn.gate("eat prey");
    }
}
