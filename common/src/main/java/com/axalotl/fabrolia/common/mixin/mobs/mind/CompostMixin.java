package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.WorkAtComposter;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(WorkAtComposter.class)
abstract class CompostMixin {
    @WrapMethod(method = "useWorkstation")
    private void fabrolia$compost(ServerLevel level, Villager farmer, Operation<Void> original) {
        if (!MobTurn.active()) {
            original.call(level, farmer);
            return;
        }
        var job = farmer.getBrain().getMemory(MemoryModuleType.JOB_SITE);
        MobTurn.record(() -> {
            if (farmer.isAlive() && job.isPresent() && farmer.getBrain().isMemoryValue(MemoryModuleType.JOB_SITE, job.get())) {
                original.call(level, farmer);
            }
        });
    }
}
