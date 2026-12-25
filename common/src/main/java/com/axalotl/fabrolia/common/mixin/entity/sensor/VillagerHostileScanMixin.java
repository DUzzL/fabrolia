package com.axalotl.fabrolia.common.mixin.entity.sensor;

import com.axalotl.fabrolia.common.parallelised.utils.NearestLivingCandidates;
import com.axalotl.fabrolia.common.utils.BrainCompatibility;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.NearestVisibleLivingEntities;
import net.minecraft.world.entity.ai.sensing.NearestVisibleLivingEntitySensor;
import net.minecraft.world.entity.ai.sensing.VillagerHostilesSensor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;
import java.util.function.Predicate;

/**
 * A villager is not in vanilla's immutable hostile table, and finding that out has no effect, so
 * the hostile scan can pass over every villager of a crowd through the candidates' index.
 */
@Mixin(NearestVisibleLivingEntitySensor.class)
public class VillagerHostileScanMixin {
    @WrapOperation(method = "lambda$getNearestEntity$0", require = 0, allow = 1,
            at = @At(value = "INVOKE", target =
                    "Lnet/minecraft/world/entity/ai/memory/NearestVisibleLivingEntities;findClosest(Ljava/util/function/Predicate;)Ljava/util/Optional;"))
    private Optional<LivingEntity> fabrolia$passVillagers(NearestVisibleLivingEntities visible,
            Predicate<LivingEntity> filter, Operation<Optional<LivingEntity>> original) {
        if (((Object) this).getClass() == VillagerHostilesSensor.class && BrainCompatibility.vanillaHostileScan()) {
            return original.call(visible, new NearestLivingCandidates.WithoutVillagers(filter));
        }
        return original.call(visible, filter);
    }
}
