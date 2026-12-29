package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.SleepInBed;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SleepInBed.class)
abstract class EnterBedMixin {
    @Shadow protected abstract boolean checkExtraStartConditions(ServerLevel level, LivingEntity body);

    // startSleeping's result controls LAST_SLEPT and the remainder of the turn needs the new body position.
    @Inject(method = "start", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lnet/minecraft/world/entity/LivingEntity;getBrain()Lnet/minecraft/world/entity/ai/Brain;"), cancellable = true)
    private void fabrolia$enterBed(ServerLevel level, LivingEntity body, long time, CallbackInfo ci) {
        if (MobTurn.gate("enter bed") && (!body.isAlive() || !body.getBrain().hasMemoryValue(MemoryModuleType.HOME)
                || !checkExtraStartConditions(level, body))) ci.cancel();
    }
}
