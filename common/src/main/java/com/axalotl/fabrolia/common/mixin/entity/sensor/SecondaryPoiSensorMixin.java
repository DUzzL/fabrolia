package com.axalotl.fabrolia.common.mixin.entity.sensor;

import com.axalotl.fabrolia.common.utils.BrainCompatibility;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.sensing.SecondaryPoiSensor;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Only the farmer has secondary POI blocks. For every other profession vanilla reads 405 block
 * states that cannot match and then erases the memory.
 */
@Mixin(SecondaryPoiSensor.class)
public class SecondaryPoiSensorMixin {
    @WrapMethod(method = "doTick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/npc/villager/Villager;)V")
    private void fabrolia$skipWithoutSecondaryPoi(ServerLevel level, Villager body, Operation<Void> original) {
        if (BrainCompatibility.nativeSecondaryPoi()
                && body.getVillagerData().profession().value().secondaryPoi().isEmpty()) {
            BlockPos center = body.blockPosition();
            // A block read of an unloaded chunk would load it: keep that for vanilla's loop.
            if (level.hasChunksAt(center.getX() - 4, center.getZ() - 4, center.getX() + 4, center.getZ() + 4)) {
                body.getBrain().eraseMemory(MemoryModuleType.SECONDARY_JOB_SITE);
                return;
            }
        }
        original.call(level, body);
    }
}
