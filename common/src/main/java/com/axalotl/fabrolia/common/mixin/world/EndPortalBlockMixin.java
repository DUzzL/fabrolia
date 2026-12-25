package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.parallelised.utils.PlayerDimensionTransition;
import com.axalotl.fabrolia.common.regions.CrossDimArrivals;
import com.axalotl.fabrolia.common.regions.EndArrivalSavedData;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.block.EndPortalBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Stages {@code createEndPlatform} into the destination arrival cohort so platform clearing runs
 * sequentially on the destination owner before subsequent entities in the same burst scan it,
 * avoiding duplicate item drops and off-owner block writes.
 */
@Mixin(EndPortalBlock.class)
public abstract class EndPortalBlockMixin {

    @WrapOperation(method = "entityInside",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerPlayer;showEndCredits()V"))
    private void fabrolia$deferEndCredits(ServerPlayer player, Operation<Void> original) {
        if (!PlayerDimensionTransition.deferEndCredits(player, () -> original.call(player))) {
            original.call(player);
        }
    }

    @Unique
    private static boolean fabrolia$shouldStageRegen(ServerLevel dest, BlockPos pos) {
        if (Thread.currentThread() instanceof RegionWorkerThread) {
            return true;
        }
        RegionizedServer destRs = RegionScheduler.forLevel(dest);
        if (destRs == null) {
            return false;
        }
        long chunkKey = ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4);
        return CrossDimArrivals.islandOwnedDestination(destRs, chunkKey);
    }

    @WrapOperation(method = "getPortalDestination",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/feature/EndPlatformFeature;createEndPlatform(Lnet/minecraft/world/level/ServerLevelAccessor;Lnet/minecraft/core/BlockPos;Z)V"))
    private void fabrolia$stageRegen(ServerLevelAccessor level, BlockPos pos, boolean dropResources,
                                     Operation<Void> original) {
        if (!CrossDimArrivals.PUBLISHING.get()
                && level instanceof ServerLevel sl
                && ((RegionScheduler.isActive() && fabrolia$shouldStageRegen(sl, pos))
                    || EndArrivalSavedData.hasFallback(sl))) {
            CrossDimArrivals.stagePlatform(sl, pos, dropResources);
            return;
        }
        original.call(level, pos, dropResources);
    }
}
