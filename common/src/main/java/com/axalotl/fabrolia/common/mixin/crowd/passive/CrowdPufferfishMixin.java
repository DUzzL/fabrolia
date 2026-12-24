package com.axalotl.fabrolia.common.mixin.crowd.passive;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.fish.Pufferfish;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(Pufferfish.class)
abstract class CrowdPufferfishMixin {
    @WrapMethod(method = "touch")
    private void fabrolia$sting(ServerLevel level, Mob target, Operation<Void> original) {
        // The damage admission alone cannot protect the subsequent poison mutation.
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            CrowdPhase.runOnCoordinator(() -> {
                Pufferfish fish = (Pufferfish) (Object) this;
                if (target.isAlive() && fish.getBoundingBox().inflate(0.3).intersects(target.getBoundingBox())) {
                    original.call(level, target);
                }
            });
        } else {
            original.call(level, target);
        }
    }
}
