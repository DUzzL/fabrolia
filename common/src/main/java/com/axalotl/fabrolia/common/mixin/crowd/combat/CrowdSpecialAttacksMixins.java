package com.axalotl.fabrolia.common.mixin.crowd.combat;

import com.axalotl.fabrolia.common.regions.crowd.CrowdCombat;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.ElderGuardian;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = {
        "net.minecraft.world.entity.monster.illager.Evoker$EvokerAttackSpellGoal",
        "net.minecraft.world.entity.monster.illager.Evoker$EvokerSummonSpellGoal",
        "net.minecraft.world.entity.monster.illager.Evoker$EvokerWololoSpellGoal",
        "net.minecraft.world.entity.monster.illager.Illusioner$IllusionerBlindnessSpellGoal",
        "net.minecraft.world.entity.monster.illager.Illusioner$IllusionerMirrorSpellGoal"})
abstract class CrowdIllagerSpellMixin {
    @WrapMethod(method = "performSpellCasting()V")
    private void fabrolia$cast(Operation<Void> original) {
        if (CrowdCombat.needsStop()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(targets = "net.minecraft.world.entity.monster.Guardian$GuardianAttackGoal")
abstract class CrowdGuardianBeamMixin {
    @Shadow @Final private Guardian guardian;
    @Shadow private int attackTime;

    @WrapMethod(method = "tick()V")
    private void fabrolia$finishBeam(Operation<Void> original) {
        // The beam deals magic damage and then performs a melee attack, in that order.
        if (attackTime + 1 >= guardian.getAttackDuration() && CrowdCombat.needsStop()) {
            CrowdPhase.runOnCoordinator(original::call);
        } else original.call();
    }
}

@Mixin(ElderGuardian.class)
abstract class CrowdElderGuardianPulseMixin {
    @WrapOperation(method = "customServerAiStep(Lnet/minecraft/server/level/ServerLevel;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/effect/MobEffectUtil;addEffectToPlayersAround(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/Vec3;DLnet/minecraft/world/effect/MobEffectInstance;I)Ljava/util/List;"))
    private List<ServerPlayer> fabrolia$fatiguePulse(ServerLevel level, Entity source, Vec3 pos, double range,
                                                        MobEffectInstance effect, int reapply, Operation<List<ServerPlayer>> original) {
        return CrowdCombat.needsStop()
                ? CrowdPhase.callOnCoordinator(() -> original.call(level, source, pos, range, effect, reapply))
                : original.call(level, source, pos, range, effect, reapply);
    }
}

@Mixin(Witch.class)
abstract class CrowdWitchDrinkMixin {
    @Shadow private int usingTime;
    @Shadow public abstract boolean isDrinkingPotion();

    @WrapMethod(method = "aiStep()V")
    private void fabrolia$finishDrinking(Operation<Void> original) {
        if (usingTime <= 0 && isDrinkingPotion() && CrowdCombat.needsStop()) {
            CrowdPhase.runOnCoordinator(original::call);
        } else original.call();
    }
}
