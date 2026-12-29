package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.warden.SonicBoom;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.monster.warden.Warden;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(SonicBoom.class)
abstract class SonicBoomMixin {
    @WrapMethod(method = "lambda$tick$2")
    private static void fabrolia$boom(Warden warden, ServerLevel level, LivingEntity target, Operation<Void> original) {
        if (!MobTurn.active()) {
            original.call(warden, level, target);
            return;
        }
        MobTurn.record(() -> {
            if (warden.isAlive() && warden.getBrain().isMemoryValue(MemoryModuleType.ATTACK_TARGET, target)
                    && warden.canTargetEntity(target) && warden.closerThan(target, 15.0, 20.0)) {
                original.call(warden, level, target);
            }
        });
    }
}
