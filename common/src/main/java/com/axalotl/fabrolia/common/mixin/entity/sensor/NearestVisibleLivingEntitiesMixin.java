package com.axalotl.fabrolia.common.mixin.entity.sensor;

import com.axalotl.fabrolia.common.parallelised.utils.NearestLivingCandidates;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.NearestVisibleLivingEntities;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;

@Mixin(NearestVisibleLivingEntities.class)
abstract class NearestVisibleLivingEntitiesMixin {
    @WrapOperation(method = "findClosest", require = 0, allow = 1,
            at = @At(value = "INVOKE", target = "Ljava/util/List;iterator()Ljava/util/Iterator;"))
    private Iterator<LivingEntity> fabrolia$orderedCandidates(List<LivingEntity> nearby,
            Operation<Iterator<LivingEntity>> original, @Local(argsOnly = true) Predicate<LivingEntity> filter) {
        if (filter instanceof NearestLivingCandidates.WithoutVillagers
                && nearby instanceof NearestLivingCandidates indexed) {
            return indexed.withoutVillagers();
        }
        return original.call(nearby);
    }
}
