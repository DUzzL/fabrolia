package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.BlockEntityTickerList;
import com.axalotl.fabrolia.common.regions.IslandBlockEntityTicks;
import com.axalotl.fabrolia.common.regions.IslandBlockEntityTicks.ChunkTickGate;
import com.axalotl.fabrolia.common.regions.OrderIds;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.Queue;
import java.util.Set;

@Mixin(value = IslandBlockEntityTicks.class, remap = false)
abstract class IslandBlockEntityOrderMixin {
    @WrapOperation(method = "tickMerged", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/IslandBlockEntityTicks;tickOne(Lnet/minecraft/world/level/block/entity/TickingBlockEntity;Ljava/util/Queue;Lcom/axalotl/fabrolia/common/regions/IslandBlockEntityTicks$ChunkTickGate;Ljava/util/Set;Ljava/util/Set;)V"),
            require = 1, allow = 1)
    private static void fabrolia$mergedSource(TickingBlockEntity ticker, Queue<TickingBlockEntity> removed,
            ChunkTickGate gate, Set<TickingBlockEntity> skip, Set<TickingBlockEntity> seen, Operation<Void> original,
            @Local BlockEntityTickerList.Merge merge) {
        fabrolia$tickWithSource(merge.sequence(), ticker, removed, gate, skip, seen, original);
    }

    @WrapOperation(method = "tickSlice(Ljava/util/List;Ljava/util/Queue;Lcom/axalotl/fabrolia/common/regions/IslandBlockEntityTicks$ChunkTickGate;Ljava/util/Set;Ljava/util/Set;)V", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/IslandBlockEntityTicks;tickOne(Lnet/minecraft/world/level/block/entity/TickingBlockEntity;Ljava/util/Queue;Lcom/axalotl/fabrolia/common/regions/IslandBlockEntityTicks$ChunkTickGate;Ljava/util/Set;Ljava/util/Set;)V"),
            require = 1, allow = 1)
    private static void fabrolia$sliceSource(TickingBlockEntity ticker, Queue<TickingBlockEntity> removed,
            ChunkTickGate gate, Set<TickingBlockEntity> skip, Set<TickingBlockEntity> seen, Operation<Void> original,
            @Local(argsOnly = true) List<TickingBlockEntity> slice, @Local(name = "i") int index) {
        long sequence = slice instanceof BlockEntityTickerList indexed ? indexed.sequenceAt(index) : Long.MIN_VALUE;
        fabrolia$tickWithSource(sequence, ticker, removed, gate, skip, seen, original);
    }

    private static void fabrolia$tickWithSource(long sequence, TickingBlockEntity ticker,
            Queue<TickingBlockEntity> removed, ChunkTickGate gate, Set<TickingBlockEntity> skip,
            Set<TickingBlockEntity> seen, Operation<Void> original) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) {
            original.call(ticker, removed, gate, skip, seen);
            return;
        }
        long previous = OrderIds.enterSource(sequence == Long.MIN_VALUE ? Long.MAX_VALUE : sequence);
        try {
            original.call(ticker, removed, gate, skip, seen);
        } finally {
            OrderIds.leaveSource(previous);
        }
    }
}
