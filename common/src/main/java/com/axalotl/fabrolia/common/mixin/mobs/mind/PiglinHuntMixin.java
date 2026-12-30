package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.piglin.StartHuntingHoglin;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(StartHuntingHoglin.class)
abstract class PiglinHuntMixin {
    @Inject(method = "lambda$create$2", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/monster/piglin/PiglinAi;setAngerTarget(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/monster/piglin/AbstractPiglin;Lnet/minecraft/world/entity/LivingEntity;)V"),
            cancellable = true)
    private static void fabrolia$beginHunt(CallbackInfoReturnable<Boolean> cir, @Local(argsOnly = true) Piglin hunter) {
        if (!MobTurn.gate("hunt")) return;
        var brain = hunter.getBrain();
        if (!hunter.isAlive() || hunter.isBaby() || brain.hasMemoryValue(MemoryModuleType.HUNTED_RECENTLY)
                || brain.hasMemoryValue(MemoryModuleType.ANGRY_AT)
                || brain.getMemory(MemoryModuleType.NEAREST_VISIBLE_ADULT_PIGLINS)
                        .filter(group -> group.stream().anyMatch(p -> p.getBrain().hasMemoryValue(MemoryModuleType.HUNTED_RECENTLY)))
                        .isPresent()) cir.setReturnValue(false);
    }
}
