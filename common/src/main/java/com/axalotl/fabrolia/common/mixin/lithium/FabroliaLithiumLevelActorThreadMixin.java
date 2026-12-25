package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Makes Lithium's {@code lithium$getLoadedExistingBlockEntity} (which returns {@code null} off
 * {@code Level.thread}) answer during an autonomous island player turn (substituting
 * {@code this.thread}) and on region workers via a loaded-only {@code getChunkNow} lookup.
 * Priority 2000 applies after Lithium (1000); cancelled by {@code MixinCanceller} without Lithium.
 */
@Mixin(value = Level.class, priority = 2000)
public abstract class FabroliaLithiumLevelActorThreadMixin {

    @Shadow
    @Final
    private Thread thread;

    @ModifyExpressionValue(
            method = "lithium$getLoadedExistingBlockEntity(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/entity/BlockEntity;",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/lang/Thread;currentThread()Ljava/lang/Thread;",
                    ordinal = 0),
            require = 1,
            allow = 1,
            remap = false)
    private Thread fabrolia$logicalLoadedBlockEntityThread(Thread original) {
        return AsyncIslandPlayerTicks.inOwnerTurn()
                ? this.thread
                : original;
    }

    /**
     * Enables Lithium's hopper/comparator cache invalidation on region workers without parking
     * on Main: {@code getChunkNow} is loaded-only (unlike {@code getChunk(FULL, false)} on a miss).
     */
    @WrapMethod(
            method = "lithium$getLoadedExistingBlockEntity(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/entity/BlockEntity;",
            require = 1,
            allow = 1,
            remap = false)
    private BlockEntity fabrolia$loadedBlockEntityOnRegionWorker(BlockPos pos, Operation<BlockEntity> original) {
        if (Thread.currentThread() instanceof RegionWorkerThread
                && !AsyncIslandPlayerTicks.inOwnerTurn()
                && (Object) this instanceof ServerLevel level) {
            if (level.isOutsideBuildHeight(pos)) {
                return null;
            }
            LevelChunk chunk = level.getChunkSource().getChunkNow(
                    SectionPos.blockToSectionCoord(pos.getX()),
                    SectionPos.blockToSectionCoord(pos.getZ()));
            return chunk == null ? null : chunk.getBlockEntity(pos);
        }
        return original.call(pos);
    }
}
