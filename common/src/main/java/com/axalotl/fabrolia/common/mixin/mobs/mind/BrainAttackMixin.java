package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.behavior.MeleeAttack;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.NearestVisibleLivingEntities;
import net.minecraft.world.entity.ai.sensing.Sensor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Predicate;

@Mixin(MeleeAttack.class)
abstract class BrainAttackMixin {
    @Shadow private static boolean isHoldingUsableNonMeleeWeapon(Mob actor) { throw new AssertionError(); }

    // Returning false leaves the swing and cooldown untouched. The cached LOS belongs to the earlier scan.
    @WrapOperation(method = "lambda$create$3", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/memory/NearestVisibleLivingEntities;contains(Lnet/minecraft/world/entity/LivingEntity;)Z"))
    private static boolean fabrolia$liveHit(NearestVisibleLivingEntities visible, LivingEntity target,
            Operation<Boolean> original, @Local(argsOnly = true) ServerLevel level, @Local(argsOnly = true) Mob actor,
            @Local(argsOnly = true) Predicate<Mob> eligible) {
        if (!original.call(visible, target)) return false;
        if (!MobTurn.gate("brain attack")) return true;
        if (!actor.isAlive() || !target.isAlive() || !actor.getBrain().isMemoryValue(MemoryModuleType.ATTACK_TARGET, target)
                || actor.getBrain().hasMemoryValue(MemoryModuleType.ATTACK_COOLING_DOWN)
                || !eligible.test(actor) || isHoldingUsableNonMeleeWeapon(actor)
                || !actor.isWithinMeleeAttackRange(target)) return false;
        actor.getSensing().tick();
        return Sensor.isEntityTargetable(level, actor, target);
    }
}
