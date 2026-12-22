package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.parallelised.utils.PathPoiOrder;
import com.axalotl.fabrolia.common.parallelised.utils.PathSearchCompatibility;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Comparator;
import java.util.stream.Stream;

@Mixin(PoiManager.class)
abstract class PathPoiOrderMixin {
    @WrapOperation(method = "findAllClosestFirstWithType", at = @At(value = "INVOKE",
            target = "Ljava/util/stream/Stream;sorted(Ljava/util/Comparator;)Ljava/util/stream/Stream;"),
            require = 0, allow = 1)
    private Stream<Pair<Holder<PoiType>, BlockPos>> fabrolia$rankPathCandidates(
            Stream<Pair<Holder<PoiType>, BlockPos>> input, Comparator<Pair<Holder<PoiType>, BlockPos>> comparator,
            Operation<Stream<Pair<Holder<PoiType>, BlockPos>>> original, @Local(argsOnly = true) BlockPos center) {
        if (PathSearchCompatibility.nativePoiOrder() && !input.isParallel() && center.getClass() == BlockPos.class
                && Thread.currentThread() instanceof RegionWorkerThread worker && worker.canSharePathCalculations()) {
            return PathPoiOrder.closestFirst(input, comparator, center, worker);
        }
        return original.call(input, comparator);
    }
}
