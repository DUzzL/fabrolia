package com.axalotl.fabrolia.common.mixin.entity.sensor;

import com.axalotl.fabrolia.common.parallelised.utils.SensorCandidateScratch;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.sensing.NearestItemSensor;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.List;
import java.util.Optional;

@Mixin(value = NearestItemSensor.class, priority = 1500)
public class NearestItemSensorMixin {
    @WrapMethod(method = "doTick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Mob;)V")
    private void doTick(ServerLevel level, Mob body, Operation<Void> original) {
        Brain<?> brain = body.getBrain();
        List<ItemEntity> list = level.getEntitiesOfClass(
                ItemEntity.class,
                body.getBoundingBox().inflate(32.0F, 16.0F, 32.0F),
                (_) -> true
        );

        Optional<ItemEntity> optional = SensorCandidateScratch.withSortedSnapshot(
                list, true, level, body, NearestItemSensorMixin::fabrolia$firstWanted);
        brain.setMemory(MemoryModuleType.NEAREST_VISIBLE_WANTED_ITEM, optional);
    }

    @Unique
    private static Optional<ItemEntity> fabrolia$firstWanted(Object[] candidates, int size, ServerLevel level, Mob body) {
        for (int i = 0; i < size; i++) {
            ItemEntity item = (ItemEntity) candidates[i];
            if (body.wantsToPickUp(level, item.getItem()) && item.closerThan(body, 32.0F) && body.hasLineOfSight(item)) {
                return Optional.of(item);
            }
        }
        return Optional.empty();
    }
}