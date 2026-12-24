package com.axalotl.fabrolia.common.mixin.crowd.passive;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.axolotl.Axolotl;
import net.minecraft.world.entity.animal.happyghast.HappyGhast;
import net.minecraft.world.entity.animal.nautilus.AbstractNautilus;
import net.minecraft.world.entity.animal.parrot.ShoulderRidingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(TamableAnimal.class)
abstract class CrowdPetTeleportMixin {
    @WrapMethod(method = "tryToTeleportToOwner")
    private void fabrolia$teleportToOwner(Operation<Void> original) {
        // Position search, teleport and navigation reset form one transaction.
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(ShoulderRidingEntity.class)
abstract class CrowdShoulderTransportMixin {
    @WrapMethod(method = "setEntityOnShoulder")
    private boolean fabrolia$boardShoulder(ServerPlayer player, Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(player)) : original.call(player);
    }
}

@Mixin(HappyGhast.class)
abstract class CrowdGhastRiderScanMixin {
    // Only the unlocked tick caller. canAddPassenger also calls this method under the
    // generic riding transaction, which has already selected its owner before locking.
    @WrapOperation(method = "tick", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/entity/animal/happyghast/HappyGhast;scanPlayerAboveGhast()Z"))
    private boolean fabrolia$scanRiders(HappyGhast ghast, Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(ghast)) : original.call(ghast);
    }
}

@Mixin(targets = "net.minecraft.world.entity.animal.dolphin.Dolphin$DolphinSwimWithPlayerGoal")
abstract class CrowdDolphinGraceMixin {
    @WrapOperation(method = {"start", "tick"}, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/entity/player/Player;addEffect(Lnet/minecraft/world/effect/MobEffectInstance;Lnet/minecraft/world/entity/Entity;)Z"))
    private boolean fabrolia$grantGrace(Player player, MobEffectInstance effect, Entity source, Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(player, effect, source))
                : original.call(player, effect, source);
    }
}

@Mixin(Axolotl.class)
abstract class CrowdAxolotlSupportMixin {
    @WrapMethod(method = "applySupportingEffects")
    private void fabrolia$supportPlayer(Player player, Operation<Void> original) {
        // Reading regeneration duration, extending it and removing fatigue belong together.
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(() -> original.call(player));
        else original.call(player);
    }
}

@Mixin(AbstractNautilus.class)
abstract class CrowdNautilusRiderMixin {
    @WrapMethod(method = "applyEffects")
    private void fabrolia$riderBreathing(Level level, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()
                && ((AbstractNautilus) (Object) this).getFirstPassenger() instanceof Player) {
            CrowdPhase.runOnCoordinator(() -> original.call(level));
        } else {
            original.call(level);
        }
    }
}
