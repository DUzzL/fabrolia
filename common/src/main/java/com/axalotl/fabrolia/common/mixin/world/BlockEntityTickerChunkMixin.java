package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.BlockEntityTickerChunk;
import com.axalotl.fabrolia.common.regions.IslandBlockEntityTicks;
import com.axalotl.fabrolia.common.regions.LithiumBlockEntityTickTime;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.world.level.chunk.LevelChunk$RebindableTickingBlockEntityWrapper")
abstract class BlockEntityTickerChunkMixin implements BlockEntityTickerChunk, LithiumBlockEntityTickTime.Ticker {
    @Unique private volatile LithiumBlockEntityTickTime.Visit fabrolia$sleepVisit;

    @Override
    public LithiumBlockEntityTickTime.Visit fabrolia$sleepVisit() {
        return fabrolia$sleepVisit;
    }

    @Override
    public void fabrolia$sleepVisit(LithiumBlockEntityTickTime.Visit visit) {
        fabrolia$sleepVisit = visit;
    }
    @Unique private volatile long fabrolia$tickerChunk;
    @Unique private Level fabrolia$tickerLevel;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$bindTickerChunk(TickingBlockEntity delegate, CallbackInfo ci) {
        fabrolia$tickerChunk = BlockEntityTickerChunk.stableChunk(delegate);
        if (fabrolia$tickerChunk != LIVE_POSITION) {
            fabrolia$tickerLevel = ((Bound) delegate).fabrolia$boundBlockEntity().getLevel();
        }
    }

    @Inject(method = "rebind", at = @At("HEAD"))
    private void fabrolia$invalidateForeignBinding(TickingBlockEntity delegate, CallbackInfo ci) {
        if (fabrolia$tickerChunk != LIVE_POSITION && !BlockEntityTickerChunk.removedDelegate(delegate)
                && BlockEntityTickerChunk.stableChunk(delegate) != fabrolia$tickerChunk) {
            IslandBlockEntityTicks.useLiveTickerPositions(fabrolia$tickerLevel);
            fabrolia$tickerChunk = LIVE_POSITION;
        }
    }

    @Inject(method = "rebind", at = @At("RETURN"))
    private void fabrolia$noteUnboundTicker(TickingBlockEntity delegate, CallbackInfo ci) {
        if (fabrolia$tickerChunk != LIVE_POSITION && BlockEntityTickerChunk.removedDelegate(delegate)) {
            IslandBlockEntityTicks.notePotentialRemoval(fabrolia$tickerLevel, fabrolia$tickerChunk);
        }
    }

    @Override
    public long fabrolia$tickerChunk() {
        return fabrolia$tickerChunk;
    }
}

@Mixin(targets = "net.minecraft.world.level.chunk.LevelChunk$BoundTickingBlockEntity")
abstract class BoundBlockEntityTickerChunkMixin implements BlockEntityTickerChunk.Bound {
    @Shadow @Final private BlockEntity blockEntity;

    @Override
    public BlockEntity fabrolia$boundBlockEntity() {
        return this.blockEntity;
    }
}

@Mixin(BlockEntity.class)
abstract class BlockEntityTickerRemovalMixin {
    @Shadow @Final protected BlockPos worldPosition;
    @Shadow protected Level level;

    @Inject(method = "setRemoved", at = @At("RETURN"))
    private void fabrolia$markTickerChunkForPruning(CallbackInfo ci) {
        IslandBlockEntityTicks.notePotentialRemoval(this.level, ChunkPos.pack(this.worldPosition));
    }
}
