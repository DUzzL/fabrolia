package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(Villager.class)
abstract class CrowdVillagerEffectsMixin {
    @WrapMethod(method = "gossip")
    private void fabrolia$gossip(ServerLevel level, Villager other, long timestamp, Operation<Void> original) {
        Villager self = (Villager) (Object) this;
        if (CrowdPhase.active() && !CrowdPhase.inExclusive() && !CrowdPhase.contactIsOrdered(self, other)
                && !CrowdPhase.gossipReturnsEarly(self, other, timestamp)) {
            CrowdPhase.runOnCoordinator(() -> original.call(level, other, timestamp));
        } else {
            original.call(level, other, timestamp);
        }
    }

    @WrapMethod(method = "die")
    private void fabrolia$die(DamageSource damage, Operation<Void> original) {
        // Villager death releases POIs and publishes reputation before delegating to LivingEntity.
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(() -> original.call(damage));
        else original.call(damage);
    }
}
