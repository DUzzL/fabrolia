package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.ai.goal.PathfindToRaidGoal;
import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.entity.raid.Raider;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(PathfindToRaidGoal.class)
abstract class RecruitNearbyMixin {
    @Shadow @Final private Raider mob;

    // The recruitment filter reads noActionTime, which the candidate may reset during its own checkDespawn.
    @WrapMethod(method = "recruitNearby")
    private void fabrolia$scan(Raid raid, Operation<Void> original) {
        if (!MobTurn.active()) original.call(raid);
        else MobTurn.record(() -> {
            if (mob.isAlive() && mob.getCurrentRaid() == raid) original.call(raid);
        });
    }
}
