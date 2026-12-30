package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.VillagerPanicTrigger;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(VillagerPanicTrigger.class)
abstract class PanicGolemMixin {
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/npc/villager/Villager;spawnGolemIfNeeded(Lnet/minecraft/server/level/ServerLevel;JI)V"))
    private void fabrolia$askGroup(Villager body, ServerLevel level, long time, int quorum, Operation<Void> original) {
        if (MobTurn.active()) {
            MobTurn.record(() -> {
                if (body.isAlive()) original.call(body, level, time, quorum);
            });
        } else original.call(body, level, time, quorum);
    }
}
