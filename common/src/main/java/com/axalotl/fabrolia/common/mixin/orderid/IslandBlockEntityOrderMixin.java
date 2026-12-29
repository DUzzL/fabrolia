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
    private static final String TICK_ONE = "Lcom/axalotl/fabrolia/common/regions/IslandBlockEntityTicks;tickOne("
            + "Lnet/minecraft/world/level/block/entity/TickingBlockEntity;Ljava/util/Queue;"
            + "Lcom/axalotl/fabrolia/common/regions/IslandBlockEntityTicks$ChunkTickGate;Ljava/util/Set;)V";

    @WrapOperation(method = "tickMerged", at = @At(value = "INVOKE", target = TICK_ONE), require = 1, allow = 1)
    private static void fabrolia$mergedSource(TickingBlockEntity ticker, Queue<TickingBlockEntity> removed,
            ChunkTickGate gate, Set<TickingBlockEntity> unindexed, Operation<Void> original,
            @Local BlockEntityTickerList.Merge merge) {
        fabrolia$tickWithSource(merge.sequence(), ticker, removed, gate, unindexed, original);
    }

    @WrapOperation(method = "tickSlice(Ljava/util/List;Ljava/util/Queue;Lcom/axalotl/fabrolia/common/regions/IslandBlockEntityTicks$ChunkTickGate;Ljava/util/Set;)V",
            at = @At(value = "INVOKE", target = TICK_ONE), require = 1, allow = 1)
    private static void fabrolia$sliceSource(TickingBlockEntity ticker, Queue<TickingBlockEntity> removed,
            ChunkTickGate gate, Set<TickingBlockEntity> unindexed, Operation<Void> original,
            @Local(argsOnly = true) List<TickingBlockEntity> slice, @Local(name = "i") int index) {
        long sequence = slice instanceof BlockEntityTickerList indexed ? indexed.sequenceAt(index) : Long.MIN_VALUE;
        fabrolia$tickWithSource(sequence, ticker, removed, gate, unindexed, original);
    }

    @WrapOperation(method = "tickIslandCells", at = @At(value = "INVOKE", target = TICK_ONE), require = 1, allow = 1)
    private static void fabrolia$freshSource(TickingBlockEntity ticker, Queue<TickingBlockEntity> removed,
            ChunkTickGate gate, Set<TickingBlockEntity> unindexed, Operation<Void> original) {
        fabrolia$tickWithSource(Long.MAX_VALUE, ticker, removed, gate, unindexed, original);
    }

    private static void fabrolia$tickWithSource(long sequence, TickingBlockEntity ticker,
            Queue<TickingBlockEntity> removed, ChunkTickGate gate, Set<TickingBlockEntity> unindexed,
            Operation<Void> original) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) {
            original.call(ticker, removed, gate, unindexed);
            return;
        }
        long previous = OrderIds.enterSource(sequence == Long.MIN_VALUE ? Long.MAX_VALUE : sequence);
        try {
            original.call(ticker, removed, gate, unindexed);
        } finally {
            OrderIds.leaveSource(previous);
        }
    }
}
