package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.parallelised.utils.PathPoiOrder;
import com.axalotl.fabrolia.common.parallelised.utils.PathSearchCompatibility;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.utils.PoiChunkLoadFence;
import com.axalotl.fabrolia.common.utils.PoiSearch;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Comparator;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;

@Mixin(PoiManager.class)
abstract class PathPoiOrderMixin {
    // At traversal, not stream construction: a bed can be added between those two events.
    // Keep vanilla's lazy getInChunk for every cold, partially loaded or populated column.
    @ModifyExpressionValue(method = "getInSquare", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/ChunkPos;rangeClosed(Lnet/minecraft/world/level/ChunkPos;I)Ljava/util/stream/Stream;"),
            require = 0, allow = 1)
    private Stream<ChunkPos> fabrolia$skipAbsentColumns(Stream<ChunkPos> columns) {
        if (!PathSearchCompatibility.nativePoiColumns() || ((Object) this).getClass() != PoiManager.class) return columns;
        return columns.filter(((PoiChunkLoadFence.ColumnView) this)::fabrolia$mayHavePoiSections);
    }

    /** A terminal query, so nothing can observe that it no longer streams. */
    @WrapMethod(method = "findClosest(Ljava/util/function/Predicate;Lnet/minecraft/core/BlockPos;ILnet/minecraft/world/entity/ai/village/poi/PoiManager$Occupancy;)Ljava/util/Optional;")
    private Optional<BlockPos> fabrolia$closestByLoop(Predicate<Holder<PoiType>> type, BlockPos center, int radius,
            PoiManager.Occupancy occupancy, Operation<Optional<BlockPos>> original) {
        PoiManager self = (PoiManager) (Object) this;
        return PoiSearch.supports(self)
                ? PoiSearch.findClosest(self, type, center, radius, occupancy)
                : original.call(type, center, radius, occupancy);
    }

    @WrapOperation(method = "getInChunk", at = @At(value = "INVOKE",
            target = "Ljava/util/stream/IntStream;rangeClosed(II)Ljava/util/stream/IntStream;"),
            require = 0, allow = 1)
    private IntStream fabrolia$skipAbsentSections(int minY, int maxY, Operation<IntStream> original,
            @Local(argsOnly = true) ChunkPos pos) {
        if (PathSearchCompatibility.nativePoiColumns() && ((Object) this).getClass() == PoiManager.class) {
            var known = ((PoiChunkLoadFence.ColumnView) this).fabrolia$poiColumn(pos);
            if (known != null) return known.heights(minY, maxY);
        }
        return original.call(minY, maxY);
    }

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
