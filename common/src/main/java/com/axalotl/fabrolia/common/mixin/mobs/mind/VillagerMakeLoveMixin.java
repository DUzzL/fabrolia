package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.VillagerMakeLove;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VillagerMakeLove.class)
abstract class VillagerMakeLoveMixin {
    @Shadow private long birthTimestamp;
    @Shadow protected abstract boolean canStillUse(ServerLevel level, Villager body, long time);

    // Recheck the actual pair before the first bite. AgeableMob still has to tick the new cooldown.
    @Inject(method = "tick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/npc/villager/Villager;J)V",
            at = @At("HEAD"), cancellable = true)
    private void fabrolia$birth(ServerLevel level, Villager body, long time, CallbackInfo ci) {
        if (time < birthTimestamp || !MobTurn.active()) return;
        var partner = body.getBrain().getMemory(MemoryModuleType.BREED_TARGET).orElse(null);
        MobTurn.gate("villager birth");
        if (!body.isAlive() || partner == null || !partner.isAlive()
                || !body.getBrain().isMemoryValue(MemoryModuleType.BREED_TARGET, partner)
                || !canStillUse(level, body, time)) ci.cancel();
    }
}
