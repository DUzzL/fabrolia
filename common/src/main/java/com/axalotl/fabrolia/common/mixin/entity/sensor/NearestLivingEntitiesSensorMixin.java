package com.axalotl.fabrolia.common.mixin.entity.sensor;

import com.axalotl.fabrolia.common.parallelised.utils.NearestLivingCandidates;
import com.axalotl.fabrolia.common.parallelised.utils.SensorCandidateScratch;
import com.axalotl.fabrolia.common.utils.SensorCandidateBridge;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.NearestVisibleLivingEntities;
import net.minecraft.world.entity.ai.sensing.NearestLivingEntitySensor;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.List;

@Mixin(value = NearestLivingEntitySensor.class, priority = 1500)
public class NearestLivingEntitiesSensorMixin<T extends LivingEntity> {
    @WrapMethod(method = "doTick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;)V")
    private void doTick(ServerLevel level, T body, Operation<Void> original) {
        double d0 = body.getAttributeValue(Attributes.FOLLOW_RANGE);

        // Region-batch fast path (Rustmi): candidate superset from the
        // region's snapshot, re-checked live by the provider — same set as
        // the vanilla query below, just without the section walk. Null →
        // not applicable this sense (not batched / coverage / no provider).
        List<LivingEntity> list = SensorCandidateBridge.tryNearestLiving(level, body, d0);
        boolean ownsList = list == null; // The provider does not promise ownership of its result.
        if (ownsList) {
            AABB aabb = body.getBoundingBox().inflate(d0, d0, d0);
            list = level.getEntitiesOfClass(
                    LivingEntity.class,
                    aabb,
                    e -> e != body && e.isAlive()
            );
        }

        List<LivingEntity> sorted = SensorCandidateScratch.withSortedSnapshot(
                list, ownsList, level, body, NearestLivingEntitiesSensorMixin::fabrolia$copySorted);
        Brain<?> brain = body.getBrain();
        brain.setMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES, sorted);
        brain.setMemory(MemoryModuleType.NEAREST_VISIBLE_LIVING_ENTITIES,
                new NearestVisibleLivingEntities(level, body, sorted));
    }

    @Unique
    private static List<LivingEntity> fabrolia$copySorted(
            Object[] candidates, int size, ServerLevel ignoredLevel, LivingEntity ignoredBody) {
        List<LivingEntity> sorted = new NearestLivingCandidates(size);
        for (int i = 0; i < size; i++) sorted.add((LivingEntity) candidates[i]);
        return sorted;
    }
}