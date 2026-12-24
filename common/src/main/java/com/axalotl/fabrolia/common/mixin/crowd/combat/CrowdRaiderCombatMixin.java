package com.axalotl.fabrolia.common.mixin.crowd.combat;

import com.axalotl.fabrolia.common.regions.crowd.CrowdCombat;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.raid.Raider;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(Raider.class)
abstract class CrowdRaiderCombatMixin {
    @WrapMethod(method = "aiStep()V")
    private void fabrolia$raidAi(Operation<Void> original) {
        // Recheck at the real join/AI entry, before the inherited goals can start on a newly joined raider.
        if (CrowdCombat.needsStop() && CrowdCombat.requiresOwner((Raider) (Object) this)) {
            CrowdPhase.runOnCoordinator(original::call);
        } else original.call();
    }

    @WrapMethod(method = "die(Lnet/minecraft/world/damagesource/DamageSource;)V")
    private void fabrolia$raidDeath(DamageSource source, Operation<Void> original) {
        if (CrowdCombat.needsStop() && ((Raider) (Object) this).getCurrentRaid() != null) {
            CrowdPhase.runOnCoordinator(() -> original.call(source));
        } else original.call(source);
    }
}
