package com.axalotl.fabrolia.common.mixin.entity.spawn;

import com.axalotl.fabrolia.api.spawn.FabroliaSpawnStateView;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.parallelised.utils.LocalCapPackReservation;
import com.axalotl.fabrolia.common.parallelised.utils.ParallelSpawnHelper;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalIntRef;
import net.minecraft.SharedConstants;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = NaturalSpawner.class, priority = 1100)
public abstract class NaturalSpawnerMixin {

    @Inject(method = "createState", at = @At("HEAD"), cancellable = true)
    private static void fabrolia$parallelCreateState(int spawnableChunkCount, ServerLevel level, NaturalSpawner.ChunkGetter chunkGetter, LocalMobCapCalculator localMobCapCalculator, CallbackInfoReturnable<NaturalSpawner.SpawnState> cir) {
        if (FabroliaConfig.disabled || !FabroliaConfig.enableFabroliaSpawn) return;
        if (ParallelProcessor.executor == null) return;
        cir.setReturnValue(ParallelSpawnHelper.buildState(spawnableChunkCount, level, chunkGetter, localMobCapCalculator));
    }

    /**
     * Fuses parallel chunk-pass local-cap approval with an atomic pack reservation
     * ({@link LocalCapPackReservation}) so concurrent passes see in-flight packs without
     * rejecting candidates inside an approved pack. Serial island lanes take the vanilla check.
     */
    @WrapOperation(method = "spawnForChunk",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/NaturalSpawner$SpawnState;canSpawnForCategoryLocal(Lnet/minecraft/world/entity/MobCategory;Lnet/minecraft/world/level/ChunkPos;)Z"))
    private static boolean fabrolia$approveAndReservePack(NaturalSpawner.SpawnState state,
            MobCategory category, ChunkPos pos, Operation<Boolean> original,
            @Share("fabrolia$packReservation") LocalIntRef reservation) {
        if (FabroliaConfig.disabled || !FabroliaConfig.enableFabroliaSpawn
                || !FabroliaConfig.fabroliaSpawnLocalCapReservation
                || ParallelProcessor.executor == null
                || ((FabroliaSpawnStateView) state).fabrolia$serialLocalCap()) {
            reservation.set(0);
            return original.call(state, category, pos);
        }
        int token = ((FabroliaSpawnStateView) state).fabrolia$tryReserveLocalPack(category, pos.pack());
        reservation.set(token);
        return token != 0 || SharedConstants.DEBUG_IGNORE_LOCAL_MOB_CAP;
    }

    /**
     * Returns the per-approval reservation token after the pack completes (actual spawns already incremented via {@code
     * addMob}).
     */
    @WrapOperation(method = "spawnForChunk",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/NaturalSpawner;spawnCategoryForChunk(Lnet/minecraft/world/entity/MobCategory;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/world/level/NaturalSpawner$SpawnPredicate;Lnet/minecraft/world/level/NaturalSpawner$AfterSpawnCallback;)V"))
    private static void fabrolia$releasePackAfterSpawn(MobCategory category, ServerLevel level,
            LevelChunk chunk, NaturalSpawner.SpawnPredicate extraTest,
            NaturalSpawner.AfterSpawnCallback spawnCallback, Operation<Void> original,
            @Local(argsOnly = true) NaturalSpawner.SpawnState state,
            @Share("fabrolia$packReservation") LocalIntRef reservation) {
        int token = reservation.get();
        if (token == 0) {
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> original.call(category, level, chunk, extraTest, spawnCallback));
            return;
        }
        Throwable failure = null;
        try {
            reservation.set(0);
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> original.call(category, level, chunk, extraTest, spawnCallback));
        } catch (Throwable thrown) {
            // Select W before returning the reservation so no later pack enters through the gap.
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        try {
            ((FabroliaSpawnStateView) state).fabrolia$releaseLocalPack(category, chunk.getPos().pack(), token);
        } catch (Throwable cleanup) {
            failure = RegionScheduler.publishFatalAndSelectWinner(
                    FailStops.mergeFailure(failure, cleanup));
        }
        if (failure == null) {
            try {
                // Refuse a normal return if peer W won while the reservation was released.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }
}
