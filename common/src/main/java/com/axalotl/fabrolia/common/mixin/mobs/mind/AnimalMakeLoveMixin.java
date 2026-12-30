package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.AnimalMakeLove;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.animal.Animal;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

@Mixin(AnimalMakeLove.class)
abstract class AnimalMakeLoveMixin extends Behavior<Animal> {
    @Shadow private long spawnChildAtTime;

    private AnimalMakeLoveMixin() { super(Map.of()); }

    // A first successful start gives both animals a partner. Only one may start a birth timer.
    @Inject(method = "checkExtraStartConditions(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/animal/Animal;)Z",
            at = @At("RETURN"), cancellable = true)
    private void fabrolia$claimPair(ServerLevel level, Animal body, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && MobTurn.gate("pair")) {
            cir.setReturnValue(body.isAlive() && hasRequiredMemories(body) && checkExtraStartConditions(level, body));
        }
    }

    // Animal.aiStep decrements love and age after the brain. A posted birth misses both updates.
    @Inject(method = "tick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/animal/Animal;J)V",
            at = @At("HEAD"), cancellable = true)
    private void fabrolia$birth(ServerLevel level, Animal body, long time, CallbackInfo ci) {
        if (time < spawnChildAtTime || !MobTurn.active()) return;
        var partner = body.getBrain().getMemory(MemoryModuleType.BREED_TARGET).orElse(null);
        MobTurn.gate("animal birth");
        if (!body.isAlive() || partner == null || !partner.isAlive()
                || !body.getBrain().isMemoryValue(MemoryModuleType.BREED_TARGET, partner)
                || !canStillUse(level, body, time)) ci.cancel();
    }
}
