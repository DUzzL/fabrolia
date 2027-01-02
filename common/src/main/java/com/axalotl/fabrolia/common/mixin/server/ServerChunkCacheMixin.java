package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.config.OptimizationStatuses;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.util.Util;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.gamerules.GameRules;
import com.axalotl.fabrolia.api.spawn.FabroliaLocalCapView;
import com.axalotl.fabrolia.api.spawn.FabroliaSpawnStateView;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor;
import com.axalotl.fabrolia.common.parallelised.utils.MapItemUpdates;
import com.axalotl.fabrolia.common.parallelised.utils.ParallelSpawnHelper;
import com.axalotl.fabrolia.common.parallelised.utils.TickingChunksAccess;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.BlockTickPositions;
import com.axalotl.fabrolia.common.regions.C2meStrandHeal;
import com.axalotl.fabrolia.common.regions.ChunkBridgeWait;
import com.axalotl.fabrolia.common.regions.ChunkRegionKeyed;
import com.axalotl.fabrolia.common.regions.CompletedSimulationView;
import com.axalotl.fabrolia.common.regions.CrossDimArrivals;
import com.axalotl.fabrolia.common.regions.FabroliaWriteGen;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.ForeignThreadHandoff;
import com.axalotl.fabrolia.common.regions.GlobalBlockUpdateDrain;
import com.axalotl.fabrolia.common.regions.IslandBlockUpdateAccess;
import com.axalotl.fabrolia.common.regions.IslandChunkPassAccess;
import com.axalotl.fabrolia.common.regions.IslandChunks;
import com.axalotl.fabrolia.common.regions.IslandClock;
import com.axalotl.fabrolia.common.regions.IslandFunctionScope;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.MainPacketBlockCorrections;
import com.axalotl.fabrolia.common.regions.NaturalSpawnChunks;
import com.axalotl.fabrolia.common.regions.PlayerTrackerChange;
import com.axalotl.fabrolia.common.regions.RandomChunkPass;
import com.axalotl.fabrolia.common.regions.Region;
import com.axalotl.fabrolia.common.regions.RegionGrid;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionTickingAccess;
import com.axalotl.fabrolia.common.regions.RegionalHolderLookup;
import com.axalotl.fabrolia.common.regions.RegionalTickingCells;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.SpawnCapLanes;
import com.axalotl.fabrolia.common.regions.SpawnProbe;
import com.axalotl.fabrolia.common.regions.TicketLockBind;
import com.axalotl.fabrolia.common.regions.VanillaOutcome;
import com.axalotl.fabrolia.common.utils.SpawnFutureTaker;

@Mixin(value = ServerChunkCache.class, priority = 1500)
public abstract class ServerChunkCacheMixin extends ChunkSource implements SpawnFutureTaker,
        IslandBlockUpdateAccess, IslandChunkPassAccess {

    @Shadow @Final public ChunkMap chunkMap;
    @Shadow @Final private Thread mainThread;
    @Shadow @Final public ServerChunkCache.MainThreadExecutor mainThreadProcessor;
    @Shadow @Final private DistanceManager distanceManager;
    @Shadow @Final private TicketStorage ticketStorage;
    @Shadow @Final private ServerLevel level;
    @Shadow private boolean spawnEnemies;
    @Shadow @Final @Mutable private Set<ChunkHolder> chunkHoldersToBroadcast;
    @Shadow @Final private List<LevelChunk> spawningChunks;

    @Shadow public abstract @Nullable ChunkHolder getVisibleChunkIfPresent(long key);
    @Shadow protected abstract CompletableFuture<ChunkResult<ChunkAccess>> getChunkFutureMainThread(int x, int z, ChunkStatus targetStatus, boolean loadOrGenerate);
    @Shadow protected abstract void getFullChunk(long chunkKey, Consumer<LevelChunk> output);

    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$replaceWithConcurrentSet(CallbackInfo ci) {
        this.chunkHoldersToBroadcast = ConcurrentHashMap.newKeySet();
        // Ticket storage shares the ChunkMap monitor (TicketStorageSyncMixin).
        ((TicketLockBind) this.ticketStorage).fabrolia$setTicketLock(this.chunkMap);
    }

    /** Expose chunks held for pending light until unload completes (light engine treats missing chunks as bedrock). */
    @ModifyExpressionValue(method = "getChunkForLighting", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;getVisibleChunkIfPresent(J)Lnet/minecraft/server/level/ChunkHolder;"))
    private ChunkHolder fabrolia$lightUntilTheUnload(ChunkHolder visible, int x, int z) {
        return visible != null ? visible : ((RegionTickingAccess) this.chunkMap)
                .fabrolia$unloading(ChunkPos.pack(x, z));
    }

    @WrapMethod(method = "addEntity(Lnet/minecraft/world/entity/Entity;)V")
    private void fabrolia$trackPlayer(Entity entity, Operation<Void> original) {
        if (entity instanceof ServerPlayer player) {
            PlayerTrackerChange.run(player, () -> original.call(entity));
        } else {
            original.call(entity);
        }
    }

    @WrapMethod(method = "removeEntity(Lnet/minecraft/world/entity/Entity;)V")
    private void fabrolia$untrackPlayer(Entity entity, Operation<Void> original) {
        if (entity instanceof ServerPlayer player) {
            PlayerTrackerChange.run(player, () -> original.call(entity));
        } else {
            original.call(entity);
        }
    }

    /** Record predicted-block corrections (the actor needs them before its ACK) and queue the dirty holder on the
     *  owning island. The global set stays the fallback for gap chunks, handoffs and idle islands. */
    @Inject(method = "blockChanged", at = @At("TAIL"))
    private void fabrolia$queueIslandBlockUpdate(BlockPos pos, CallbackInfo ci, @Local ChunkHolder holder) {
        AsyncIslandPlayerTicks.recordPredictedBlockChange(pos);
        MainPacketBlockCorrections.record(this.level, pos);
        if (holder != null && holder.getChunkIfPresent(ChunkStatus.FULL) instanceof FabroliaWriteGen writes) {
            writes.fabrolia$announceChange();
        }

        RegionizedServer runtime = RegionScheduler.forLevel(this.level);
        if (runtime == null || !runtime.asyncActive) {
            return;
        }
        long chunkKey = ChunkPos.pack(pos);
        IslandRegistry.PIsland island = runtime.islandOwnerOfChunk(chunkKey);
        if (island == null || island.retired) {
            return;
        }
        if (holder != null) {
            // A stale entry is harmless, a missing one is not: the drain decides under the holder monitor.
            island.pendingBlockUpdates.add(holder);
        }
    }

    /**
     * Replaces vanilla's iterate-then-clear drain with bounded snapshot + remove-under-holder-lock
     * via {@link GlobalBlockUpdateDrain} so concurrent block updates cannot be lost.
     */
    @WrapMethod(method = "broadcastChangedChunks")
    private void fabrolia$losslessGlobalBlockUpdateDrain(ProfilerFiller profiler, Operation<Void> original) {
        boolean pushed = false;
        Throwable failure = null;
        try {
            profiler.push("broadcast");
            pushed = true;
            GlobalBlockUpdateDrain.drainLevel(RegionScheduler.forLevel(this.level),
                    new ArrayList<>(this.chunkHoldersToBroadcast),
                    holder -> RegionScheduler.runSuccessBodyIfHealthy(
                            () -> fabrolia$publishChangedHolder(holder)));
        } catch (Throwable primary) {
            failure = fabrolia$publishFatalAndSelectWinner(primary);
        }
        if (pushed) {
            try {
                profiler.pop();
            } catch (Throwable cleanup) {
                failure = failure == null
                        ? fabrolia$publishFatalAndSelectWinner(cleanup)
                        : FailStops.mergeFailureCapped(failure, cleanup);
            }
        }
        if (failure == null) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable terminalFailure) {
                failure = fabrolia$publishFatalAndSelectWinner(terminalFailure);
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    /** Publish pending holders owned by {@code island}: its chunk slot, or Main under its claim. */
    @Override
    public void fabrolia$flushIslandBlockUpdates(RegionizedServer runtime, IslandRegistry.PIsland island) {
        for (ChunkHolder holder : new ArrayList<>(island.pendingBlockUpdates)) {
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> fabrolia$flushOneIslandBlockUpdate(runtime, island, holder));
        }
    }

    @Unique
    private void fabrolia$flushOneIslandBlockUpdate(
            RegionizedServer runtime, IslandRegistry.PIsland island, ChunkHolder holder) {
        long chunkKey = holder.getPos().pack();
        IslandRegistry.PIsland current = runtime.islandOwnerOfChunk(chunkKey);
        if (current != island || island.retired) {
            island.pendingBlockUpdates.remove(holder);
            if (current != null && !current.retired) {
                current.pendingBlockUpdates.add(holder);
            }
            return;
        }
        // Remove first: a new blockChanged adds the hint again after its holder change is visible.
        if (island.pendingBlockUpdates.remove(holder) && !fabrolia$publishChangedHolder(holder)) {
            island.pendingBlockUpdates.add(holder);
        }
    }

    @Unique
    private boolean fabrolia$publishChangedHolder(ChunkHolder holder) {
        synchronized (holder) {
            // The monitor covers claim and send: an island that lost to Main waits, so its ACK cannot overtake it.
            boolean claimedGlobalToken = this.chunkHoldersToBroadcast.remove(holder);
            if (!holder.hasChangesToBroadcast()) {
                return true;
            }
            LevelChunk chunk = holder.getTickingChunk();
            // C2ME no-tick view distance shows full chunks via getChunkToSend even when not ticking.
            if (chunk == null) chunk = holder.getChunkToSend();
            if (chunk == null) {
                // Demoted before publication: vanilla skips it too, and a retry would never end.
                return true;
            }
            holder.broadcastChanges(chunk);
            if (!claimedGlobalToken && holder.hasChangesToBroadcast()) {
                this.chunkHoldersToBroadcast.add(holder);
                return false;
            }
            return true;
        }
    }

    /**
     * Ticket-consolidation read-side lock: serializes {@code runDistanceManagerUpdates} with
     * off-main player moves on the {@code ChunkMap} monitor (lock order: ChunkMap -> holder;
     * never invert from viewer-read paths) and refuses off-main callers while regions are active: every
     * vanilla caller accepts "no updates ran", and Main's own pumps run them within the tick.
     */
    @WrapMethod(method = "runDistanceManagerUpdates")
    private boolean fabrolia$serializeDistanceUpdatesWithPlayerMove(Operation<Boolean> original) {
        if (!FabroliaConfig.disabled && FabroliaConfig.enableRegionThreading
                && RegionScheduler.isActive()
                && Thread.currentThread() != this.mainThread) {
            if (!FABROLIA$OFF_MAIN_DISTANCE_LOGGED.getAndSet(true)) {
                LOGGER.error("[ticket-safety] runDistanceManagerUpdates attempted OFF-MAIN on {} — refused. "
                        + "This call would corrupt ticket state (or trip VMP's async guard and kick a player). "
                        + "Report this stack:", Thread.currentThread().getName(),
                        new Throwable("off-main distance-manager caller"));
            }
            return false;
        }
        if (FabroliaConfig.disabled
                || !FabroliaConfig.enableRegionThreading
                || !RegionScheduler.isActive()) {
            return original.call();
        }
        synchronized (this.chunkMap) {
            return original.call();
        }
    }

    @Unique private static final AtomicBoolean FABROLIA$OFF_MAIN_DISTANCE_LOGGED = new AtomicBoolean();
    @Unique private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-ChunkTick");

    @Unique private volatile CompletableFuture<Void> fabrolia$spawnFuture;
    @Unique private volatile CompletableFuture<Void> fabrolia$blockTicksFuture;
    @Unique private boolean fabrolia$spawnLaunchedThisTick;
    /** The level's border, resolved on Main every chunk phase for off-main gates. */
    @Unique private volatile WorldBorder fabrolia$worldBorder;
    @Unique private volatile SpawnCapLanes.PublishedState fabrolia$publishedState;

    /** Deferred region-mode arms run at entity-phase start (after Main's runBlockEvents, whose pistons write the
     *  same sections, heightmaps and block-entity maps as random ticks). */
    @Unique private Runnable fabrolia$deferredSpawnArm;
    @Unique private Runnable fabrolia$deferredBlockTicksArm;

    @Unique
    private static FabroliaFlatSubmission fabrolia$beginFlatFanout(
            ExecutorService executor, int batchCount, FabroliaFlatBatch body) {
        if (batchCount <= 0) {
            return new FabroliaFlatSubmission(CompletableFuture.completedFuture(null), null);
        }
        FabroliaFlatFailureGate gate;
        try {
            gate = new FabroliaFlatFailureGate(batchCount, body);
        } catch (Throwable constructionFailure) {
            Throwable winner = fabrolia$publishFatalAndSelectWinner(constructionFailure);
            CompletableFuture<Void> failed = new CompletableFuture<>();
            failed.completeExceptionally(winner);
            return new FabroliaFlatSubmission(failed, winner);
        }
        try {
            for (FabroliaFlatTask task : gate.tasks) {
                gate.runNext(() -> executor.execute(task));
            }
        } catch (Throwable submissionFailure) {
            gate.publishFailure(submissionFailure);
        } finally {
            gate.finishSubmission();
        }
        return new FabroliaFlatSubmission(gate.completion, gate.failureOrNull());
    }

    /** Dense live chunk work stays on its claim-holding coordinator. */
    @Unique
    private static void fabrolia$runChunksSerial(ArrayList<LevelChunk> list, Consumer<LevelChunk> rawAction) {
        for (int i = 0, n = list.size(); i < n; i++) {
            fabrolia$runChunkIfHealthy(list.get(i), rawAction);
        }
    }

    /** One chunk predicate + mutation body, atomically admitted against generation W. */
    @Unique
    private static void fabrolia$runChunkIfHealthy(LevelChunk chunk, Consumer<LevelChunk> rawAction) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (((ServerLevel) chunk.getLevel()).shouldTickBlocksAt(chunk.getPos().pack())) {
                IslandClock.runHandlingTick((ServerLevel) chunk.getLevel(), chunk, rawAction);
            }
        });
    }

    @Unique
    private CompletableFuture<Void> fabrolia$submitPerRegion(List<LevelChunk> chunks, Consumer<LevelChunk> action) {
        RegionizedServer rs = RegionScheduler.forLevel(this.level);
        if (rs == null) return null;
        return fabrolia$groupAndSubmit(rs, new ArrayList<>(chunks), action);
    }

    /**
     * Snapshots {@code canSpawnEntitiesInChunk} (ticking-chunk mirror + hoisted {@code wb}) once per pass
     * so workers never touch plain PESM maps or SavedDataStorage. Returns null when categories are empty.
     */
    @Unique
    private static LongOpenHashSet fabrolia$buildSpawnGate(
            ServerLevel lvl, WorldBorder wb, List<LevelChunk> chunks, List<MobCategory> categories) {
        if (categories.isEmpty()) {
            return null;
        }
        var em = ((ServerLevelEntityManagerAccessor) lvl).fabrolia$entityManager();
        var ticking = ((TickingChunksAccess) em).fabrolia$tickingChunks();
        // Frozen for the whole pass.
        var gate = new LongOpenHashSet(Math.max(16, chunks.size()));
        for (int i = 0, n = chunks.size(); i < n; i++) {
            ChunkPos pos = chunks.get(i).getPos();
            long packed = pos.pack();
            if (ticking.get(packed) != 0 && wb.isWithinBounds(pos)) {
                gate.add(packed);
            }
        }
        return gate;
    }

    @Unique private static volatile boolean fabrolia$servercoreLookupDone;
    @Unique private static volatile boolean fabrolia$servercoreWarned;
    @Unique private static Method fabrolia$servercoreConfigGet;
    @Unique private static Method fabrolia$servercoreFeatures;
    @Unique private static Method fabrolia$servercoreRandomTickDistance;

    @Unique
    private static boolean fabrolia$servercoreRandomTickDistanceAffectsRandomTicks() {
        if (!fabrolia$servercoreLookupDone) {
            synchronized (ServerChunkCacheMixin.class) {
                if (!fabrolia$servercoreLookupDone) {
                    try {
                        ClassLoader loader = ServerChunkCacheMixin.class.getClassLoader();
                        Class<?> configClass = Class.forName(
                                "me.wesley1808.servercore.common.config.Config", false, loader);
                        fabrolia$servercoreConfigGet = configClass.getMethod("get");
                        Class<?> mainConfigClass = Class.forName(
                                "me.wesley1808.servercore.common.config.MainConfig", false, loader);
                        fabrolia$servercoreFeatures = mainConfigClass.getMethod("features");
                        Class<?> featureConfigClass = Class.forName(
                                "me.wesley1808.servercore.common.config.data.FeatureConfig",
                                false, loader);
                        fabrolia$servercoreRandomTickDistance = featureConfigClass.getMethod("chunkTickDistanceAffectsRandomTicks");
                    } catch (ClassNotFoundException absent) {
                        // ServerCore not present.
                    } catch (NoSuchMethodException | SecurityException | LinkageError unavailable) {
                        fabrolia$servercoreWarned = true;
                        LOGGER.debug("Could not inspect ServerCore random-tick distance", unavailable);
                    } finally {
                        fabrolia$servercoreLookupDone = true;
                    }
                }
            }
        }
        if (fabrolia$servercoreConfigGet == null || fabrolia$servercoreFeatures == null || fabrolia$servercoreRandomTickDistance == null) {
            if (fabrolia$servercoreWarned) OptimizationStatuses.serverCoreRandomTickList(true, true);
            return fabrolia$servercoreWarned;
        }
        try {
            Object config = fabrolia$servercoreConfigGet.invoke(null);
            Object features = fabrolia$servercoreFeatures.invoke(config);
            boolean affectsDistance = Boolean.TRUE.equals(fabrolia$servercoreRandomTickDistance.invoke(features));
            OptimizationStatuses.serverCoreRandomTickList(affectsDistance, false);
            return affectsDistance;
        } catch (InvocationTargetException targetFailure) {
            Throwable cause = targetFailure.getCause();
            FailStops.<RuntimeException>rethrow(cause != null ? cause : targetFailure);
            return true;
        } catch (IllegalAccessException | IllegalArgumentException unavailable) {
            if (!fabrolia$servercoreWarned) {
                fabrolia$servercoreWarned = true;
                LOGGER.debug("Could not query ServerCore random-tick distance", unavailable);
            }
            OptimizationStatuses.serverCoreRandomTickList(true, true);
            return true;
        }
    }

    @Unique
    private CompletableFuture<Void> fabrolia$groupAndSubmit(RegionizedServer rs,
                                                         List<LevelChunk> chunks,
                                                         Consumer<LevelChunk> action) {
        // Group by cached grid key first (no monitor), then look up one Region per group. The lists are fresh: a
        // region task may outlive this pass.
        int shift = rs.regionizer().grid.shift;
        Long2ObjectOpenHashMap<ArrayList<LevelChunk>> byKey = new Long2ObjectOpenHashMap<>(64);
        long lastKey = Long.MIN_VALUE;
        ArrayList<LevelChunk> lastList = null;
        for (int i = 0, n = chunks.size(); i < n; i++) {
            LevelChunk c = chunks.get(i);
            long key = ((ChunkRegionKeyed) c).fabrolia$regionKey(shift);
            ArrayList<LevelChunk> list;
            if (key == lastKey) {
                list = lastList;
            } else {
                list = byKey.get(key);
                if (list == null) {
                    list = new ArrayList<>(8);
                    byKey.put(key, list);
                }
                lastKey = key;
                lastList = list;
            }
            list.add(c);
        }
        ArrayList<CompletableFuture<Void>> futures = new ArrayList<>(byKey.size());
        for (var entry : Long2ObjectMaps.fastIterable(byKey)) {
            Region r = rs.regionizer().regionForGridKey(entry.getLongKey());
            if (rs.islandOwned(r)) {
                continue;
            }
            ArrayList<LevelChunk> list = entry.getValue();
            CompletableFuture<Void> cf = new CompletableFuture<>();
            if (!RegionScheduler.enqueueRegionTask(r, () -> {
                try {
                    // Serial: random ticks of neighbouring chunks write the same section counters and heightmaps.
                    fabrolia$runChunksSerial(list, action);
                } catch (Throwable failure) {
                    Throwable winner = fabrolia$completeFutureAfterFatalPublication(cf, failure);
                    FailStops.<RuntimeException>rethrow(winner);
                }
                fabrolia$completeFutureAfterHealthyCommit(
                        cf, null, "region chunk work completed more than once");
            })) {
                throw new IllegalStateException("chunk task rejected at scheduler drain boundary");
            }
            futures.add(cf);
        }
        RegionScheduler.wakeWorkers();
        return futures.isEmpty() ? null
                : CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]));
    }

    /**
     * Dispatches global-lane block ticks from chunk positions; each worker resolves live ticking
     * chunks via {@code getVisibleChunkIfPresent + getTickingChunk} and runs them serially per region.
     */
    @Unique
    private CompletableFuture<Void> fabrolia$submitBlockTickPositions(
            RegionizedServer rs, BlockTickPositions positions, Consumer<LevelChunk> action) {
        ArrayList<CompletableFuture<Void>> futures = new ArrayList<>();
        for (var entry : positions.entries()) {
            Region r = rs.regionizer().regionForGridKey(entry.getLongKey());
            BlockTickPositions.Cell posList = entry.getValue();
            if (rs.islandOwned(r)) {
                continue;
            }
            final CompletableFuture<Void> cf = new CompletableFuture<>();
            Runnable body = () -> {
                try {
                    ArrayList<LevelChunk> list = new ArrayList<>(posList.size());
                    posList.forEach(pos -> {
                        ChunkHolder h = this.getVisibleChunkIfPresent(pos);
                        if (h != null) {
                            LevelChunk c = h.getTickingChunk();
                            if (c != null) list.add(c);
                        }
                    });
                    fabrolia$runChunksSerial(list, action);
                } catch (Throwable failure) {
                    Throwable winner = fabrolia$completeFutureAfterFatalPublication(cf, failure);
                    FailStops.<RuntimeException>rethrow(winner);
                }
                fabrolia$completeFutureAfterHealthyCommit(
                        cf, null, "region random-tick work completed more than once");
            };
            if (!RegionScheduler.enqueueRegionTask(r, body)) {
                throw new IllegalStateException("random-tick task rejected at scheduler drain boundary");
            }
            futures.add(cf);
        }
        RegionScheduler.wakeWorkers();
        return futures.isEmpty() ? null
                : CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]));
    }


    /**
     * Off-main {@code getChunk} fast path: (1) cached ticking/ready chunk, (2) completed-future
     * probe without parking (completion may need Main), (3) main-thread {@code getChunkFutureMainThread} request via
     * {@code mainThreadProcessor}, preserving vanilla's {@code load=true} non-null contract.
     */
    @Inject(
            method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void fabrolia$getChunk(int x, int z, ChunkStatus targetStatus, boolean loadOrGenerate, CallbackInfoReturnable<ChunkAccess> cir) {
        IslandFunctionScope.checkChunk(this.level, x, z, targetStatus);
        if (Thread.currentThread() == this.mainThread) return;

        int request = IslandChunks.request(targetStatus);
        IslandChunks.Column column = request == 0 ? null : IslandChunks.at(this, x, z);
        LevelChunk hit = column == null ? null : column.chunk(request);
        if (hit != null) {
            cir.setReturnValue(hit);
            return;
        }
        long pos = ChunkPos.pack(x, z);
        ChunkHolder holder = this.getVisibleChunkIfPresent(pos);

        if (holder != null) {
            ChunkAccess ready = fabrolia$extractReady(holder, targetStatus);
            if (ready != null) {
                // A replacement holder's shortcut must execute its own deferred-load logic first.
                if (column != null && holder.getClass() == ChunkHolder.class && ready instanceof LevelChunk full) {
                    column.recordRequest((ServerChunkCache) (Object) this, pos, request, full);
                }
                cir.setReturnValue(ready);
                return;
            }
            ChunkAccess completed = fabrolia$extractCompleted(holder, targetStatus);
            if (completed != null) {
                cir.setReturnValue(completed);
                return;
            }
        }

        // Held-map pixel pass holds the map monitor (also taken by Main); avoid waiting on Main.
        if (targetStatus == ChunkStatus.FULL) {
            LevelChunk owned = MapItemUpdates.ownedPassChunk(this.level, x, z);
            if (owned != null) {
                cir.setReturnValue(owned);
                return;
            }
        }

        // Negative cache for load=false strands, checked after ready probes so loaded chunks aren't masked.
        if (!loadOrGenerate) {
            Long until = fabrolia$softNullUntil.get(pos);
            if (until != null) {
                if (System.nanoTime() - until < 0L) {
                    cir.setReturnValue(null);
                    return;
                }
                fabrolia$softNullUntil.remove(pos, until);
            }
        }

        cir.setReturnValue(fabrolia$awaitMainThreadResult(
                fabrolia$submitMainThreadRequest(x, z, targetStatus, loadOrGenerate),
                pos, targetStatus, loadOrGenerate));
    }

    /** load=false soft-null memo (pos -> nanotime deadline) written on bridge budget expiry. */
    @Unique
    private final ConcurrentHashMap<Long, Long> fabrolia$softNullUntil = new ConcurrentHashMap<>();

    @Unique
    private static final long SOFT_NULL_TTL_NS = 2_000_000_000L;

    /**
     * Non-expiring load ticket pinning an off-Main {@code load=true} request until resolution,
     * since an island caller does not park Main and vanilla's 1-tick UNKNOWN ticket would be purged.
     * Uses one unregistered non-persistent TicketType per request so TicketStorage never merges pins.
     */
    @Unique
    private Ticket fabrolia$pinBridgeLoad(ChunkPos pos, int ticketLevel) {
        Ticket pin = new Ticket(new TicketType(0L, TicketType.FLAG_LOADING), ticketLevel);
        this.ticketStorage.addTicket(pin, pos);
        return pin;
    }

    /** Main only. Re-arms vanilla's UNKNOWN ticket if pin is still live (shutdown may have moved it out) and removes
     *  pin, in one step under the ChunkMap monitor: island player moves edit the same ticket list. */
    @Unique
    private void fabrolia$releaseBridgePin(ChunkPos pos, Ticket pin, boolean rearm) {
        synchronized (this.chunkMap) {
            boolean live = false;
            for (Ticket ticket : this.ticketStorage.getTickets(pos.pack())) {
                if (ticket == pin) {
                    live = true;
                    break;
                }
            }
            if (!live) return;
            if (rearm) {
                this.ticketStorage.addTicket(new Ticket(TicketType.UNKNOWN, pin.getTicketLevel()), pos);
            }
            this.ticketStorage.removeTicket(pin, pos);
        }
    }

    /** One main-thread request submission. No path may create a successor for the same obligation. */
    @Unique
    private CompletableFuture<ChunkResult<ChunkAccess>> fabrolia$submitMainThreadRequest(
            int x, int z, ChunkStatus targetStatus, boolean loadOrGenerate) {
        CompletableFuture<ChunkResult<ChunkAccess>> chunkFuture = new CompletableFuture<>();
        FabroliaChunkMainPublication publication = new FabroliaChunkMainPublication();
        try {
            this.mainThreadProcessor.execute(() -> fabrolia$runPublishedChunkMainRequest(
                    publication, chunkFuture, () -> {
                CompletableFuture<ChunkResult<ChunkAccess>> vanilla;
                if (loadOrGenerate) {
                    ChunkPos pinned = new ChunkPos(x, z);
                    Ticket pin = fabrolia$pinBridgeLoad(pinned, ChunkLevel.byStatus(targetStatus));
                    try {
                        vanilla = this.getChunkFutureMainThread(x, z, targetStatus, true);
                    } catch (Throwable requestFailure) {
                        fabrolia$releaseBridgePin(pinned, pin, false);
                        throw requestFailure;
                    }
                    // Completion may run on a generation thread; tickets are Main's.
                    vanilla.whenComplete((result, ex) -> this.mainThreadProcessor.execute(
                            () -> RegionScheduler.runSuccessBodyIfHealthy(
                                    () -> fabrolia$releaseBridgePin(pinned, pin, true))));
                } else {
                    vanilla = this.getChunkFutureMainThread(x, z, targetStatus, false);
                }
                vanilla.whenComplete((result, ex) -> {
                    try {
                        if (ex != null) {
                            fabrolia$completeChunkRequestFailure(chunkFuture, ex);
                        } else {
                            fabrolia$completeFutureAfterHealthyCommit(
                                    chunkFuture, result,
                                    "chunk bridge request completed more than once");
                        }
                    } catch (Throwable callbackFailure) {
                        fabrolia$completeChunkRequestFailure(chunkFuture, callbackFailure);
                    }
                });
            }));
            if (!publication.accept()) {
                throw new IllegalStateException(
                        "chunk-Main request publication lost its offering receipt");
            }
        } catch (Throwable publicationFailure) {
            Throwable failure;
            try {
                failure = fabrolia$completeChunkRequestFailure(chunkFuture, publicationFailure);
            } finally {
                publication.cancel();
            }
            FailStops.<RuntimeException>rethrow(failure);
        }
        return chunkFuture;
    }

    /** Two-phase queue-publication receipt: Main waits for ACCEPTED or CANCELLED before entering the body. */
    @Unique
    static final class FabroliaChunkMainPublication {
        private static final int OFFERING = 0;
        private static final int ACCEPTED = 1;
        private static final int CANCELLED = 2;

        private final AtomicInteger state = new AtomicInteger(OFFERING);

        boolean accept() {
            return state.compareAndSet(OFFERING, ACCEPTED);
        }

        void cancel() {
            state.compareAndSet(OFFERING, CANCELLED);
        }

        boolean awaitAccepted() {
            int spins = 64;
            for (;;) {
                int observed = state.get();
                if (observed == ACCEPTED) return true;
                if (observed == CANCELLED) return false;
                if (spins-- > 0) {
                    Thread.onSpinWait();
                } else {
                    LockSupport.parkNanos(this, 10_000L);
                }
            }
        }
    }

    /** Detached queue entry: publication must commit before body admission. */
    @Unique
    private static void fabrolia$runPublishedChunkMainRequest(
            FabroliaChunkMainPublication publication,
            CompletableFuture<ChunkResult<ChunkAccess>> chunkFuture,
            Runnable requestBody) {
        if (!publication.awaitAccepted()) {
            try {
                chunkFuture.join();
            } catch (Throwable transported) {
                FailStops.<RuntimeException>rethrow(fabrolia$unwrapCompletion(transported));
            }
            throw new IllegalStateException(
                    "cancelled chunk-Main publication completed normally");
        }
        fabrolia$runChunkMainRequest(chunkFuture, requestBody);
    }

    /** Execution-time admission for a queued chunk-Main request; terminalizes receipt before rethrowing. */
    @Unique
    private static void fabrolia$runChunkMainRequest(
            CompletableFuture<ChunkResult<ChunkAccess>> chunkFuture,
            Runnable requestBody) {
        try {
            RegionScheduler.runSuccessBodyIfHealthy(requestBody);
        } catch (Throwable requestFailure) {
            Throwable failure = fabrolia$completeChunkRequestFailure(chunkFuture, requestFailure);
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    @Unique
    private static Throwable fabrolia$completeChunkRequestFailure(
            CompletableFuture<ChunkResult<ChunkAccess>> target, Throwable thrown) {
        Throwable failure = fabrolia$unwrapCompletion(thrown);
        // Select the winner before waking a waiter; a load=false caller may already have gone on with null.
        failure = fabrolia$publishFatalAndSelectWinner(failure);
        try {
            if (!target.completeExceptionally(failure)) {
                failure = FailStops.mergeFailureCapped(failure, new IllegalStateException(
                        "chunk bridge failure completed an already-terminal request"));
            }
        } catch (Throwable completionFailure) {
            failure = FailStops.mergeFailureCapped(failure, completionFailure);
        }
        return failure;
    }

    @WrapMethod(method = "hasChunk")
    private boolean fabrolia$hasChunk(int x, int z, Operation<Boolean> original) {
        IslandChunks.Column column = IslandChunks.at(this, x, z);
        if (column == null) return original.call(x, z);
        if (column.has(IslandChunks.PRESENT)) return true;
        boolean present = original.call(x, z);
        if (present) column.confirm(IslandChunks.PRESENT);
        return present;
    }

    // After the live distance check. A further activation veto here disables the table (IslandChunkHooks).
    @Inject(method = "isPositionTicking", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;getVisibleChunkIfPresent(J)Lnet/minecraft/server/level/ChunkHolder;"),
            cancellable = true)
    private void fabrolia$beforeTickingFuture(long key, CallbackInfoReturnable<Boolean> cir,
                                             @Share("ticking") LocalRef<IslandChunks.Column> observed) {
        var table = IslandChunks.current(this);
        if (table == null) return;
        var column = table.column(key);
        if (column != null && column.has(IslandChunks.TICKING_FUTURE)) cir.setReturnValue(true);
        else observed.set(column);
    }

    @Inject(method = "isPositionTicking", at = @At("RETURN"))
    private void fabrolia$afterTickingFuture(long key, CallbackInfoReturnable<Boolean> cir,
                                            @Share("ticking") LocalRef<IslandChunks.Column> observed) {
        if (cir.getReturnValueZ() && observed.get() != null) observed.get().confirm(IslandChunks.TICKING_FUTURE);
    }

    @Inject(method = "getChunkNow", at = @At("HEAD"), cancellable = true)
    private void fabrolia$getChunkNow(int x, int z, CallbackInfoReturnable<LevelChunk> cir) {
        if (Thread.currentThread() == this.mainThread) return;

        var column = IslandChunks.at(this, x, z);
        LevelChunk hit = column == null ? null : column.chunk(IslandChunks.NOW);
        if (hit != null) {
            cir.setReturnValue(hit);
            return;
        }
        ChunkHolder holder = this.getVisibleChunkIfPresent(ChunkPos.pack(x, z));
        if (holder == null) {
            cir.setReturnValue(null);
            return;
        }

        LevelChunk ticking = holder.getTickingChunk();
        if (ticking != null) {
            if (column != null) column.record(IslandChunks.NOW | IslandChunks.TICKING, ticking);
            cir.setReturnValue(ticking);
            return;
        }

        ChunkAccess chunk = holder.getChunkIfPresent(ChunkStatus.FULL);
        if (chunk instanceof LevelChunk lc) {
            if (column != null && IslandChunks.pinned((ServerChunkCache) (Object) this, holder, ChunkPos.pack(x, z))) {
                column.record(IslandChunks.NOW | IslandChunks.CHECKED, lc);
            }
            cir.setReturnValue(lc);
            return;
        }

        cir.setReturnValue(null);
    }

    @Unique
    private static @Nullable ChunkAccess fabrolia$extractReady(ChunkHolder holder, ChunkStatus status) {
        if (status == ChunkStatus.FULL) {
            LevelChunk ticking = holder.getTickingChunk();
            if (ticking != null) return ticking;
        }

        ChunkAccess chunk = holder.getChunkIfPresent(status);
        if (chunk != null) return fabrolia$unwrap(chunk);

        chunk = holder.getChunkIfPresentUnchecked(status);
        if (chunk != null) return fabrolia$unwrap(chunk);

        return null;
    }

    /** Awaits {@link ChunkBridgeWait} and enforces vanilla's load=true non-null / load=false soft-null contract. */
    @Unique
    private @Nullable ChunkAccess fabrolia$awaitMainThreadResult(
            CompletableFuture<ChunkResult<ChunkAccess>> chunkFuture,
            long pos, ChunkStatus status, boolean loadOrGenerate) {
        var outcome = ChunkBridgeWait.await(
                chunkFuture,
                () -> {
                    ChunkHolder h = this.getVisibleChunkIfPresent(pos);
                    return h == null ? null : fabrolia$extractReady(h, status);
                },
                loadOrGenerate,
                () -> "[" + ChunkPos.getX(pos) + ", " + ChunkPos.getZ(pos) + "] status=" + status
                        + " thread=" + Thread.currentThread().getName(),
                () -> C2meStrandHeal.inspectAndMaybeHeal(
                        this.getVisibleChunkIfPresent(pos), this.chunkMap, pos));
        if (outcome instanceof ChunkBridgeWait.Result.Ready<ChunkResult<ChunkAccess>, ChunkAccess> ready) {
            return ready.chunk();
        }
        if (outcome instanceof ChunkBridgeWait.Result.GiveUpNull<ChunkResult<ChunkAccess>, ChunkAccess>) {
            long now = System.nanoTime();
            if (fabrolia$softNullUntil.size() >= 64) {
                fabrolia$softNullUntil.values().removeIf(until -> now - until >= 0L);
            }
            fabrolia$softNullUntil.put(pos, now + SOFT_NULL_TTL_NS);
            C2meStrandHeal.inspectAndMaybeHeal(
                    this.getVisibleChunkIfPresent(pos), this.chunkMap, pos);
            return null;
        }
        var done = (ChunkBridgeWait.Result.Done<ChunkResult<ChunkAccess>, ChunkAccess>) outcome;
        ChunkResult<ChunkAccess> result;
        try {
            result = done.future().join();
        } catch (CompletionException wrapped) {
            FailStops.<RuntimeException>rethrow(fabrolia$unwrapCompletion(wrapped));
            return null;
        }
        ChunkAccess chunk = fabrolia$extractFromResult(result);
        if (chunk != null) return chunk;

        ChunkHolder holder = this.getVisibleChunkIfPresent(pos);
        if (holder != null) {
            ChunkAccess ready = fabrolia$extractReady(holder, status);
            if (ready != null) return ready;
        }
        if (!loadOrGenerate) return null;
        throw fabrolia$missingChunk(result, this.level, pos, status);
    }

    @Unique
    private static @Nullable ChunkAccess fabrolia$extractCompleted(ChunkHolder holder, ChunkStatus status) {
        AtomicReferenceArray<?> futures = holder.futures;
        CompletableFuture<?> future = (CompletableFuture<?>) futures.get(status.getIndex());
        if (future != null && future.isDone()) {
            return fabrolia$extractFromFuture(future);
        }
        if (status == ChunkStatus.FULL) {
            CompletableFuture<?> fullFuture = holder.getFullChunkFuture();
            if (fullFuture.isDone()) {
                return fabrolia$extractFromFuture(fullFuture);
            }
        }
        return null;
    }

    @Unique
    private static @Nullable ChunkAccess fabrolia$extractFromFuture(CompletableFuture<?> future) {
        Object raw = future.join();
        if (raw instanceof ChunkResult<?> result) {
            return fabrolia$extractFromResult(result);
        }
        return null;
    }

    @Unique
    private static @Nullable ChunkAccess fabrolia$extractFromResult(@Nullable ChunkResult<?> result) {
        Object chunk = result == null ? null : result.orElse(null);
        return chunk instanceof ChunkAccess ca ? fabrolia$unwrap(ca) : null;
    }

    @Unique
    private static IllegalStateException fabrolia$missingChunk(@Nullable ChunkResult<?> result,
                                                               ServerLevel level, long pos,
                                                               ChunkStatus status) {
        String error = result == null ? "unknown fabrolia chunk result" : result.getError();
        return new IllegalStateException("Chunk not there when requested: " + error
                + " (" + level.dimension().identifier() + " [" + ChunkPos.getX(pos)
                + ", " + ChunkPos.getZ(pos) + "] " + status + ", off-Main bridge, thread "
                + Thread.currentThread().getName() + ")");
    }

    @Unique
    private static ChunkAccess fabrolia$unwrap(ChunkAccess chunk) {
        if (chunk instanceof ImposterProtoChunk imposter) {
            return imposter.getWrapped();
        }
        return chunk;
    }

    @WrapOperation(
            method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/NaturalSpawner;createState(ILnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/NaturalSpawner$ChunkGetter;Lnet/minecraft/world/level/LocalMobCapCalculator;)Lnet/minecraft/world/level/NaturalSpawner$SpawnState;")
    )
    private NaturalSpawner.SpawnState fabrolia$laneCensusPassthrough(
            int spawnableChunkCount, ServerLevel censusLevel, NaturalSpawner.ChunkGetter chunkGetter,
            LocalMobCapCalculator localMobCapCalculator, Operation<NaturalSpawner.SpawnState> original,
            ProfilerFiller profiler) {
        fabrolia$spawnLaunchedThisTick = false;
        fabrolia$publishWorldBorder();
        CompletableFuture<Void> stale = fabrolia$spawnFuture;
        if (stale != null && !stale.isDone()) {
            fabrolia$pumpUntilDone(stale);
        }
        fabrolia$spawnFuture = null;
        CompletableFuture<Void> staleBlocks = fabrolia$blockTicksFuture;
        if (staleBlocks != null && !staleBlocks.isDone()) {
            fabrolia$pumpUntilDone(staleBlocks);
        }
        fabrolia$blockTicksFuture = null;
        // Arms left over from a tick without entity phase (freeze) must not fire into this one.
        fabrolia$deferredSpawnArm = null;
        fabrolia$deferredBlockTicksArm = null;

        // Under async islands, Main censuses only the global lane and sums SpawnCapLanes with islands.
        RegionizedServer rs = RegionScheduler.forLevel(this.level);
        boolean lanes = rs != null && rs.asyncActive;
        NaturalSpawner.ChunkGetter getter = chunkGetter;
        int stateChunkCount = spawnableChunkCount;
        int laneChunkCount = spawnableChunkCount;
        List<IslandRegistry.PIsland> islands = null;
        int[] islandSlots = null;
        if (lanes) {
            if (!ParallelSpawnHelper.incrementalCensusActive()
                    && (this.level.getGameTime() & 255) == 0) {
                ParallelSpawnHelper.auditLedgerForIslandLanes(this.level);
            }
            getter = (key, output) -> {
                if (rs.islandOwnerOfChunk(key) == null) chunkGetter.query(key, output);
            };
            LongArrayList lanePlayerChunks = new LongArrayList();
            ((RegionTickingAccess) this.chunkMap).fabrolia$forEachSpawnCountedPlayer((player, chunkKey) -> {
                if (rs.islandOwnerOfChunk(chunkKey) == null) lanePlayerChunks.add(chunkKey);
            });
            laneChunkCount = NaturalSpawnChunks.count(lanePlayerChunks);
            islands = rs.islandRegistry().identitySnapshot();
            islandSlots = rs.spawnCapLanes.sum(islands, null, false);
            stateChunkCount = laneChunkCount + islandSlots[SpawnCapLanes.CHUNKS];
        }
        NaturalSpawner.SpawnState state =
                original.call(stateChunkCount, censusLevel, getter, localMobCapCalculator);
        if (lanes) {
            AtomicIntegerArray counts = ((FabroliaSpawnStateView) state).fabrolia$countsBacking();
            rs.spawnCapLanes.publishGlobalLane(SpawnCapLanes.slot(counts, laneChunkCount));
            for (int i = 0; i < SpawnCapLanes.CATEGORIES; i++) {
                if (islandSlots[i] != 0) counts.addAndGet(i, islandSlots[i]);
            }
            rs.spawnCapLanes.publishGlobalCharges(List.copyOf(state.spawnPotential.charges));
            rs.spawnCapLanes.addCharges(state.spawnPotential, islands, null, false);
        }
        return state;
    }

    @Inject(method = "getLastSpawnState", at = @At("RETURN"), cancellable = true)
    private void fabrolia$publishedSpawnState(CallbackInfoReturnable<NaturalSpawner.SpawnState> cir) {
        NaturalSpawner.SpawnState raw = cir.getReturnValue();
        if (raw == null) return;
        RegionizedServer rs = RegionScheduler.forLevel(this.level);
        if (rs == null || !rs.asyncActive) return;
        SpawnCapLanes.PublishedState cached = this.fabrolia$publishedState;
        if (cached != null && cached.source() == raw) {
            cir.setReturnValue(cached.view());
            return;
        }
        LocalMobCapCalculator calculator = new LocalMobCapCalculator(this.chunkMap);
        calculator.playerMobCounts = SpawnCapLanes.sumLocalCounts(
                raw.localMobCapCalculator.playerMobCounts, rs.islandRegistry().identitySnapshot());
        NaturalSpawner.SpawnState view = new NaturalSpawner.SpawnState(
                raw.getSpawnableChunkCount(), raw.mobCategoryCounts, raw.spawnPotential, calculator);
        // Publish only the finished view: workers and Main call getLastSpawnState concurrently.
        this.fabrolia$publishedState = new SpawnCapLanes.PublishedState(raw, view);
        cir.setReturnValue(view);
    }

    @WrapOperation(
            method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerChunkCache;tickSpawningChunk(Lnet/minecraft/world/level/chunk/LevelChunk;Ljava/util/List;Lnet/minecraft/world/level/NaturalSpawner$SpawnState;)V")
    )
    private void fabrolia$interceptTickSpawning(ServerChunkCache instance, LevelChunk chunk,
                                             List<MobCategory> spawningCategories,
                                             NaturalSpawner.SpawnState spawnCookie,
                                             Operation<Void> original) {
        if (FabroliaConfig.disabled || !FabroliaConfig.enableFabroliaSpawn) {
            original.call(instance, chunk, spawningCategories, spawnCookie);
            return;
        }

        if (fabrolia$spawnLaunchedThisTick) return;
        fabrolia$spawnLaunchedThisTick = true;

        List<LevelChunk> live = this.spawningChunks;
        if (live == null || live.isEmpty()) return;
        // Copy before vanilla clears this.spawningChunks at the end of tickChunks.
        List<LevelChunk> list = new ArrayList<>(live);

        if (FabroliaConfig.enableRegionThreading && RegionScheduler.isActive()) {
            ServerLevel lvl0 = this.level;
            DistanceManager dm0 = this.distanceManager;
            LongOpenHashSet gate0 = fabrolia$buildSpawnGate(lvl0, fabrolia$worldBorder, list, spawningCategories);
            fabrolia$deferredSpawnArm = () -> {
                fabrolia$spawnFuture = fabrolia$submitPerRegion(list, c -> {
                    long packed = c.getPos().pack();
                    c.incrementInhabitedTime();
                    if (dm0.inEntityTickingRange(packed)) {
                        lvl0.tickThunder(c);
                    }
                    if (gate0 != null && gate0.contains(packed)) {
                        NaturalSpawner.spawnForChunk(lvl0, c, spawnCookie, spawningCategories);
                    }
                });
            };
            return;
        }

        ServerLevel lvl = this.level;
        DistanceManager dmF = this.distanceManager;
        List<LevelChunk> chunks = list;
        int n = chunks.size();
        LongOpenHashSet gateF = fabrolia$buildSpawnGate(lvl, fabrolia$worldBorder, chunks, spawningCategories);
        FabroliaFlatSubmission spawnSubmission = fabrolia$beginFlatFanout(
                ParallelProcessor.executor, 1, (failureGate, ignoredBatch) -> {
                    for (int i = 0; i < n; i++) {
                        int chunkIndex = i;
                        failureGate.runNext(() -> {
                            LevelChunk c = chunks.get(chunkIndex);
                            long packed = c.getPos().pack();
                            c.incrementInhabitedTime();
                            if (dmF.inEntityTickingRange(packed)) {
                                lvl.tickThunder(c);
                            }
                            if (gateF != null && gateF.contains(packed)) {
                                NaturalSpawner.spawnForChunk(lvl, c, spawnCookie, spawningCategories);
                            }
                        });
                    }
                });
        fabrolia$spawnFuture = spawnSubmission.completion();
        if (spawnSubmission.failureAtReturn() != null) {
            fabrolia$awaitAcceptedFlatWork(spawnSubmission.completion());
        }
    }

    @WrapOperation(
            method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;forEachBlockTickingChunk(Ljava/util/function/Consumer;)V")
    )
    private void fabrolia$waitSpawnThenBlockTick(ChunkMap instance, Consumer<LevelChunk> tickingChunkConsumer,
                                              Operation<Void> original) {
        CompletableFuture<Void> spawnFut = fabrolia$spawnFuture;
        if (!FabroliaConfig.disabled && FabroliaConfig.enableFabroliaRandomTicks
                && FabroliaConfig.enableRegionThreading
                && RegionScheduler.isActive()) {
            if (!fabrolia$servercoreRandomTickDistanceAffectsRandomTicks()) {
                RegionizedServer rs = RegionScheduler.forLevel(this.level);
                if (rs != null) {
                    // ServerCore's mode is read live: once off, clear the snapshots, or islands keep ticking them.
                    fabrolia$publishIslandRandomTickSnapshots(List.of());
                    var positions = new BlockTickPositions(rs.regionizer().grid);
                    this.chunkMap.getDistanceManager().forEachEntityTickingChunk(positions);
                    if (positions.size() != 0) {
                        fabrolia$deferredBlockTicksArm = () -> {
                            fabrolia$blockTicksFuture = fabrolia$submitBlockTickPositions(rs, positions, tickingChunkConsumer);
                        };
                    }
                    return;
                }
            }
            List<LevelChunk> tickChunks = new ArrayList<>();
            original.call(instance, (Consumer<LevelChunk>) tickChunks::add);
            fabrolia$publishIslandRandomTickSnapshots(tickChunks);
            if (!tickChunks.isEmpty()) {
                fabrolia$deferredBlockTicksArm = () -> {
                    fabrolia$blockTicksFuture = fabrolia$submitPerRegion(tickChunks, tickingChunkConsumer);
                };
            }
            return;
        }

        // Random ticks of the flat (region threading off) path run serially on Main: neighbouring chunks share
        // unguarded section counters and heightmaps.
        List<LevelChunk> collected = new ArrayList<>();
        original.call(instance, (Consumer<LevelChunk>) collected::add);
        fabrolia$publishIslandRandomTickSnapshots(collected);
        for (LevelChunk c : fabrolia$mainOwnedOnly(collected)) {
            tickingChunkConsumer.accept(c);
        }

        boolean rideAlong = !FabroliaConfig.disabled;
        if (!rideAlong && spawnFut != null) {
            fabrolia$pumpUntilDone(spawnFut);
        }
        if (!rideAlong) {
            if (spawnFut != null && spawnFut.isCompletedExceptionally()) {
                spawnFut.join();
            }
            fabrolia$spawnFuture = null;
        }
    }

    @WrapOperation(
            method = "tick(Ljava/util/function/BooleanSupplier;Z)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;tick()V"))
    private void fabrolia$trackerOnMain(ChunkMap instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    /** Quiesce all islands on this level around save so serialization cannot tear NBT. */
    @WrapMethod(method = "save")
    private void fabrolia$quiesceIslandsForSave(boolean flush, Operation<Void> original) {
        if (IslandMainCall.onIslandThread()) {
            IslandMainCall.run("a save", () -> this.fabrolia$quiesceIslandsForSave(flush, original));
            return;
        }
        if (ForeignThreadHandoff.isForeign(this.level.getServer())) {
            ServerChunkCache self = (ServerChunkCache) (Object) this;
            ForeignThreadHandoff.runOnMain(this.level.getServer(),
                    "ServerChunkCache.save", () -> self.save(flush));
            return;
        }
        var outcome = new VanillaOutcome<Void>();
        RegionizedServer rsq = RegionScheduler.forLevel(this.level);
        if (rsq == null || !rsq.asyncActive) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(() -> original.call(flush)));
            outcome.get();
            return;
        }
        boolean took = rsq.quiesceAllIslands();
        Throwable failure = null;
        try {
            // Only flush THIS level's cross-dim arrivals while only THIS level's claims are held: an entity added to
            // another level would race its islands. Each level flushes in its own save.
            RegionScheduler.runSuccessBodyIfHealthy(() -> CrossDimArrivals.flushLevel(rsq));
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(() -> original.call(flush)));
        } catch (Throwable primary) {
            failure = RegionScheduler.publishFatalAndSelectWinner(primary);
        }
        if (took) {
            failure = rsq.releaseAllIslands(failure);
        }
        if (failure == null) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(
                    RegionScheduler.publishFatalAndSelectWinner(failure));
        }
        outcome.get();
    }

    public CompletableFuture<Void> fabrolia$takeSpawnFuture() {
        CompletableFuture<Void> f = fabrolia$spawnFuture;
        fabrolia$spawnFuture = null;
        return f;
    }

    @Override
    public CompletableFuture<Void> fabrolia$takeBlockTicksFuture() {
        CompletableFuture<Void> f = fabrolia$blockTicksFuture;
        fabrolia$blockTicksFuture = null;
        return f;
    }

    @Override
    public void fabrolia$armDeferredChunkWork() {
        // Run at entity-phase start after runBlockEvents so spawn -> random ticks -> entities stay FIFO
        // per region, and before entity dispatch (ColorGate).
        // Rebuild dirty islands before lane selection so adopted regions aren't ticked twice.
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            RegionizedServer rs = RegionScheduler.forLevel(this.level);
            if (rs != null && rs.asyncActive) rs.rebuildIslandsIfDirty();
            Runnable spawnArm = fabrolia$deferredSpawnArm;
            fabrolia$deferredSpawnArm = null;
            if (spawnArm != null) spawnArm.run();
        });
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            Runnable blockTicksArm = fabrolia$deferredBlockTicksArm;
            fabrolia$deferredBlockTicksArm = null;
            if (blockTicksArm != null) blockTicksArm.run();
        });
    }

    @Unique
    private void fabrolia$pumpUntilDone(CompletableFuture<?> future) {
        fabrolia$awaitAcceptedFlatWork(future);
    }

    @Unique
    private void fabrolia$awaitAcceptedFlatWork(CompletableFuture<?> first) {
        Throwable failure = null;
        failure = fabrolia$awaitFlatFutureTerminal(first, failure);
        try {
            RegionScheduler.throwWorkerFailureIfAny();
        } catch (Throwable globalWinner) {
            if (failure == null) {
                failure = globalWinner;
            } else if (failure != globalWinner) {
                failure = FailStops.mergeFailureCapped(globalWinner, failure);
            }
        }
        failure = fabrolia$observeFlatFutureFailure(first, failure);
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    @Unique
    private Throwable fabrolia$awaitFlatFutureTerminal(CompletableFuture<?> future, Throwable failure) {
        MinecraftServer s = this.level.getServer();
        if (s != null && s.isSameThread()) {
            s.blockingCount++;
            try {
                while (!future.isDone()) {
                    boolean drained = false;
                    if (failure == null) {
                        try {
                            for (ServerLevel lvl : s.getAllLevels()) {
                                if (RegionScheduler.callSuccessBooleanIfHealthy(
                                        () -> lvl.getChunkSource().mainThreadProcessor.pollTask())) {
                                    drained = true;
                                }
                            }
                        } catch (Throwable progressFailure) {
                            failure = fabrolia$recordFlatAwaitFailure(failure, progressFailure);
                        }
                    }
                    if (!drained) {
                        LockSupport.parkNanos("Fabrolia ServerChunkCacheMixin pumpUntilDone", 100_000L);
                    }
                }
            } finally {
                s.blockingCount--;
            }
        } else {
            while (!future.isDone()) {
                LockSupport.parkNanos("Fabrolia ServerChunkCacheMixin pumpUntilDone off-main", 100_000L);
            }
        }
        return failure;
    }

    @Unique
    private static Throwable fabrolia$observeFlatFutureFailure(CompletableFuture<?> future, Throwable failure) {
        try {
            future.join();
            return failure;
        } catch (Throwable wrapped) {
            return failure != null ? failure
                    : fabrolia$publishFatalAndSelectWinner(fabrolia$unwrapCompletion(wrapped));
        }
    }

    @Unique
    private static Throwable fabrolia$recordFlatAwaitFailure(Throwable failure, Throwable progressFailure) {
        return failure == null
                ? fabrolia$publishFatalAndSelectWinner(progressFailure)
                : FailStops.mergeFailureCapped(failure, progressFailure);
    }

    /** Global publication linearizes before any local future wakes its waiter. */
    @Unique
    private static <T> void fabrolia$completeFutureAfterHealthyCommit(
            CompletableFuture<T> target, T result, String duplicateMessage) {
        try {
            RegionScheduler.commitSuccessIfHealthy(() -> {
                if (!target.complete(result)) {
                    throw new IllegalStateException(duplicateMessage);
                }
            });
        } catch (Throwable completionFailure) {
            Throwable winner = fabrolia$completeFutureAfterFatalPublication(target, completionFailure);
            FailStops.<RuntimeException>rethrow(winner);
        }
    }

    /** Global publication linearizes before any local future wakes its waiter. */
    @Unique
    private static Throwable fabrolia$completeFutureAfterFatalPublication(
            CompletableFuture<?> target, Throwable candidate) {
        Throwable winner = fabrolia$publishFatalAndSelectWinner(candidate);
        try {
            if (!target.completeExceptionally(winner)) {
                winner = FailStops.mergeFailureCapped(winner, new IllegalStateException(
                        "chunk work failure reached an already-terminal future"));
            }
        } catch (Throwable terminalFailure) {
            winner = FailStops.mergeFailureCapped(winner, terminalFailure);
        }
        return winner;
    }

    /** Select the shared generation winner before publishing a local terminal. */
    @Unique
    private static Throwable fabrolia$publishFatalAndSelectWinner(Throwable candidate) {
        if (candidate == null) {
            candidate = new NullPointerException("flat chunk fan-out failure");
        }
        return RegionScheduler.publishFatalAndSelectWinner(candidate);
    }

    @Unique
    private static Throwable fabrolia$unwrapCompletion(Throwable failure) {
        if (failure instanceof CompletionException wrapped && wrapped.getCause() != null) {
            return wrapped.getCause();
        }
        return failure;
    }

    @Unique
    @FunctionalInterface
    interface FabroliaFlatBatch {
        void run(FabroliaFlatFailureGate failureGate, int batchIndex);
    }

    @Unique
    static final class FabroliaFlatFailureGate {
        private static final int MAX_SUPPRESSED = 8;

        private final FabroliaFlatTask[] tasks;
        private final AtomicInteger pending;
        private final CompletableFuture<Void> completion = new CompletableFuture<>();
        private Throwable failure;
        private int suppressedCleanup;

        private FabroliaFlatFailureGate(int batchCount, FabroliaFlatBatch body) {
            this.tasks = new FabroliaFlatTask[batchCount];
            this.pending = new AtomicInteger(batchCount + 1);
            for (int i = 0; i < batchCount; i++) {
                this.tasks[i] = new FabroliaFlatTask(this, body, i);
            }
        }

        void runNext(Runnable body) {
            if (body == null) throw new NullPointerException("body");
            try {
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    synchronized (this) {
                        if (this.failure != null) {
                            FailStops.<RuntimeException>rethrow(this.failure);
                        }
                    }
                    body.run();
                });
            } catch (Throwable thrown) {
                FailStops.<RuntimeException>rethrow(publishFailure(thrown));
            }
        }

        Throwable publishFailure(Throwable candidate) {
            synchronized (this) {
                return publishFailureLocked(candidate);
            }
        }

        private Throwable publishFailureLocked(Throwable candidate) {
            if (candidate == null) {
                candidate = new NullPointerException("flat chunk fan-out failure");
            }
            if (this.failure == null) {
                this.failure = fabrolia$publishFatalAndSelectWinner(candidate);
                for (FabroliaFlatTask task : this.tasks) {
                    try {
                        task.cancelQueuedBeforeStart();
                    } catch (Throwable cancellationFailure) {
                        if (cancellationFailure != this.failure && this.suppressedCleanup < MAX_SUPPRESSED) {
                            FailStops.mergeFailureCapped(this.failure, cancellationFailure);
                            this.suppressedCleanup++;
                        }
                    }
                }
            }
            return this.failure;
        }

        synchronized Throwable failureOrNull() {
            return this.failure;
        }

        private void finishSubmission() {
            finishObligation();
        }

        private void finishTask() {
            finishObligation();
        }

        private void finishObligation() {
            int remaining = this.pending.decrementAndGet();
            if (remaining < 0) {
                Throwable duplicate = publishFailure(new IllegalStateException(
                        "flat chunk fan-out obligation completed more than once"));
                FailStops.<RuntimeException>rethrow(duplicate);
            }
            if (remaining == 0) {
                Throwable terminalFailure = failureOrNull();
                if (terminalFailure == null) {
                    fabrolia$completeFutureAfterHealthyCommit(
                            this.completion, null, "flat chunk fan-out completed more than once");
                } else {
                    this.completion.completeExceptionally(terminalFailure);
                }
            }
        }
    }

    @Unique
    static final class FabroliaFlatSubmission {
        private final CompletableFuture<Void> completion;
        private final Throwable failureAtReturn;

        private FabroliaFlatSubmission(CompletableFuture<Void> completion, Throwable failureAtReturn) {
            this.completion = completion;
            this.failureAtReturn = failureAtReturn;
        }

        CompletableFuture<Void> completion() {
            return this.completion;
        }

        Throwable failureAtReturn() {
            return this.failureAtReturn;
        }
    }

    @Unique
    static final class FabroliaFlatTask implements Runnable {
        private static final int QUEUED = 0;
        private static final int RUNNING = 1;
        private static final int TERMINAL = 2;
        private static final int CANCELLED = 3;

        private final FabroliaFlatFailureGate gate;
        private final FabroliaFlatBatch body;
        private final int batchIndex;
        private final AtomicInteger state = new AtomicInteger(QUEUED);

        private FabroliaFlatTask(FabroliaFlatFailureGate gate, FabroliaFlatBatch body, int batchIndex) {
            this.gate = gate;
            this.body = body;
            this.batchIndex = batchIndex;
        }

        @Override
        public void run() {
            if (!this.state.compareAndSet(QUEUED, RUNNING)) {
                if (this.state.get() != CANCELLED) {
                    Throwable duplicate = this.gate.publishFailure(new IllegalStateException(
                            "flat chunk fan-out task executed more than once"));
                    FailStops.<RuntimeException>rethrow(duplicate);
                }
                return;
            }
            Throwable failure = null;
            try {
                this.gate.runNext(() -> this.body.run(this.gate, this.batchIndex));
            } catch (Throwable thrown) {
                failure = this.gate.publishFailure(thrown);
            } finally {
                this.state.set(TERMINAL);
                this.gate.finishTask();
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }
        }

        private void cancelQueuedBeforeStart() {
            if (this.state.compareAndSet(QUEUED, CANCELLED)) {
                this.gate.finishTask();
            }
        }
    }

    /**
     * When ServerCore's {@code chunkTickDistanceAffectsRandomTicks} is active, Main partitions its
     * {@code forEachBlockTickingChunk} result per island so islands never walk ServerCore's
     * Main-mutated ChunkTickManager. When off, clears the field so islands walk the completed view.
     */
    @Unique
    private void fabrolia$publishIslandRandomTickSnapshots(List<LevelChunk> chunks) {
        RegionizedServer rs = RegionScheduler.forLevel(this.level);
        if (rs == null || !rs.asyncActive) return;
        boolean servercore = fabrolia$servercoreRandomTickDistanceAffectsRandomTicks();
        HashMap<IslandRegistry.PIsland, LongArrayList> byIsland = servercore ? new HashMap<>() : null;
        if (servercore) {
            for (int i = 0, n = chunks.size(); i < n; i++) {
                long key = chunks.get(i).getPos().pack();
                IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(key);
                if (owner == null) continue;
                byIsland.computeIfAbsent(owner, k -> new LongArrayList(64)).add(key);
            }
        }
        for (IslandRegistry.PIsland island : rs.islandRegistry().identitySnapshot()) {
            island.servercoreRandomTickChunks = byIsland == null ? null
                    : byIsland.getOrDefault(island, IslandRegistry.NO_CHUNKS);
        }
    }

    /** {@code chunks} minus island-owned ones; the same list when no lane applies. */
    @Unique
    private List<LevelChunk> fabrolia$mainOwnedOnly(List<LevelChunk> chunks) {
        RegionizedServer rs = RegionScheduler.forLevel(this.level);
        if (rs == null || !rs.asyncActive) return chunks;
        ArrayList<LevelChunk> owned = new ArrayList<>(chunks.size());
        for (int i = 0, n = chunks.size(); i < n; i++) {
            LevelChunk c = chunks.get(i);
            if (rs.islandOwnerOfChunk(c.getPos().pack()) == null) owned.add(c);
        }
        return owned;
    }

    @Override
    public void fabrolia$publishWorldBorder() {
        fabrolia$worldBorder = this.level.getWorldBorder();
    }

    /**
     * Vanilla {@code ServerChunkCache.tickChunks} scoped to one island, committed in order by the
     * island coordinator (inhabited time, lane census + summed {@link SpawnCapLanes} global cap,
     * shuffled spawning/thunder chunks, and random/fluid ticks). {@code customSpawners} stay
     * level-wide on Main. The local cap is exact, and spawn charges are combined across all lanes.
     */
    @Override
    public void fabrolia$tickIslandChunks(RegionizedServer rs, IslandRegistry.PIsland island,
                                          long islandTime) {
        ServerLevel lvl = this.level;
        if (FabroliaConfig.disabled || !lvl.tickRateManager().runsNormally()) return;
        long time = islandTime;

        // Resolve owned cells once and freeze them for this pass, callbacks included (ownership ⊆ cells ∪ halo).
        RegionGrid grid = rs.regionizer().grid;
        var ownCells = island.naturalSpawnChunks.resolveCells(
                new IslandRegistry.DualLongIterator(island.cells.iterator(), island.haloCells.iterator()),
                island.cells.size() + island.haloCells.size(),
                cell -> rs.islandOwnerOfCell(cell) == island);
        var ownCellList = ownCells.ordered();
        LongPredicate laneKeys = key -> ownCells.contains(grid.keyFor(key));

        ServerChunkCache source = (ServerChunkCache) (Object) this;
        IslandChunks table = IslandChunks.current(source);
        NaturalSpawner.ChunkGetter laneGetter = (key, output) -> {
            if (!laneKeys.test(key)) return;
            var column = table == null ? null : table.column(key);
            if (column == null) {
                this.getFullChunk(key, output);
                return;
            }
            LevelChunk chunk = column.chunk(IslandChunks.ACCESSIBLE);
            if (chunk != null) output.accept(chunk);
            else this.getFullChunk(key, loaded -> {
                column.record(IslandChunks.ACCESSIBLE, loaded);
                output.accept(loaded);
            });
        };
        LocalMobCapCalculator localMobCap = new LocalMobCapCalculator(this.chunkMap);
        ((FabroliaLocalCapView) localMobCap).fabrolia$useSerialLane();
        ParallelSpawnHelper.LaneCensus census = ParallelSpawnHelper.censusIslandLane(
                lvl, laneGetter, laneKeys, ownCellList, grid.shift, localMobCap);

        var chunkMapAccess = (RegionTickingAccess) this.chunkMap;
        ArrayList<ServerPlayer> islandPlayers = new ArrayList<>(4);
        LongArrayList playerChunks = new LongArrayList(4);
        chunkMapAccess.fabrolia$forEachSpawnCountedPlayer((player, chunkKey) -> {
            if (laneKeys.test(chunkKey)) {
                islandPlayers.add(player);
                playerChunks.add(chunkKey);
            }
        });
        var candidates = island.naturalSpawnChunks.expand(playerChunks);

        int[] own = SpawnCapLanes.slot(census.counts(), candidates.size());
        island.spawnCapSlot = own;
        island.spawnCharges = List.copyOf(census.potential().charges);
        List<IslandRegistry.PIsland> islands = rs.islandRegistry().identitySnapshot();
        int[] total = rs.spawnCapLanes.sum(islands, island, true);
        SpawnCapLanes.add(total, own);
        rs.spawnCapLanes.addCharges(census.potential(), islands, island, true);
        NaturalSpawner.SpawnState state = new NaturalSpawner.SpawnState(
                total[SpawnCapLanes.CHUNKS], SpawnCapLanes.counts(total),
                census.potential(), localMobCap);

        boolean doMobSpawning = lvl.getGameRules().get(GameRules.SPAWN_MOBS);
        int tickSpeed = lvl.getGameRules().get(GameRules.RANDOM_TICK_SPEED);
        List<MobCategory> spawningCategories = doMobSpawning
                ? NaturalSpawner.getFilteredSpawningCategories(state, this.spawnEnemies, time % 400L == 0L)
                : List.of();

        ArrayList<LevelChunk> spawningChunks = new ArrayList<>(candidates.size());
        LongFunction<ChunkHolder> visible = table == null ? this::getVisibleChunkIfPresent : null;
        try (var holders = table == null ? RegionalHolderLookup.forSpawn(this.chunkMap, candidates, grid, ownCells) : null) {
            var candidateIt = holders == null ? candidates.iterator() : null;
            for (int i = 0, n = candidates.size(); i < n; i++) {
                long key = holders == null ? candidateIt.nextLong() : holders.originalKey(i);
                if (holders == null ? !laneKeys.test(key) : !holders.owned(i)) continue;
                ChunkPos pos = ChunkPos.unpack(key);
                boolean close = false;
                for (int p = 0, players = islandPlayers.size(); p < players && !close; p++) {
                    close = chunkMapAccess.fabrolia$playerCloseEnoughForSpawning(islandPlayers.get(p), pos);
                }
                if (!close) continue;
                LevelChunk chunk = IslandChunks.ticking(source, key, holders, i, visible);
                if (chunk != null) spawningChunks.add(chunk);
            }
        }
        SpawnProbe.shuffle(lvl, spawningChunks);

        LongOpenHashSet gate = fabrolia$buildSpawnGate(lvl, fabrolia$worldBorder, spawningChunks, spawningCategories);
        SpawnProbe probe = SpawnProbe.run(lvl, spawningChunks, gate, state, spawningCategories);
        var randomTicks = new RandomChunkPass(lvl, tickSpeed);
        DistanceManager dm = this.distanceManager;
        for (int i = 0, n = spawningChunks.size(); i < n; i++) {
            int index = i;
            LevelChunk chunk = spawningChunks.get(i);
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                long packed = chunk.getPos().pack();
                chunk.incrementInhabitedTime();
                if (dm.inEntityTickingRange(packed)) {
                    randomTicks.thunder(chunk);
                }
                if (probe != null) {
                    probe.spawn(index);
                } else if (gate != null && gate.contains(packed)) {
                    NaturalSpawner.spawnForChunk(lvl, chunk, state, spawningCategories);
                }
            });
        }
        // Published only after the spawn loop so readers see an immutable map.
        island.spawnLocalMobCounts = localMobCap.playerMobCounts;

        LongArrayList servercoreChunks = island.servercoreRandomTickChunks;
        if (servercoreChunks != null) {
            try (var holders = table == null ? RegionalHolderLookup.forChunks(this.chunkMap, servercoreChunks, grid, ownCells) : null) {
                for (int i = 0, n = servercoreChunks.size(); i < n; i++) {
                    long key = servercoreChunks.getLong(i);
                    if (holders == null ? !laneKeys.test(key) : !holders.owned(i)) continue;
                    LevelChunk chunk = IslandChunks.ticking(source, key, holders, i, visible);
                    if (chunk == null) continue;
                    randomTicks.accept(chunk);
                }
            }
            randomTicks.finish();
            return;
        }
        var completedLevels = ((CompletedSimulationView) ((DistanceManagerAccessor) dm).fabrolia$simulationChunkTracker())
                .fabrolia$completedLevels();
        int shift = grid.shift;
        if (RegionalTickingCells.tryForEach(
                completedLevels, ownCells, shift, key -> fabrolia$selectRandomChunk(randomTicks, key))) {
            randomTicks.finish();
            return;
        }
        var entityTicking = completedLevels.reader();
        int side = 1 << shift;
        for (int c = 0, cellCount = ownCellList.size(); c < cellCount; c++) {
            long cell = ownCellList.getLong(c);
            int baseX = grid.regionX(cell) << shift;
            int baseZ = grid.regionZ(cell) << shift;
            for (int dz = 0; dz < side; dz++) {
                for (int dx = 0; dx < side; dx++) {
                    long key = ChunkPos.pack(baseX + dx, baseZ + dz);
                    if (!ChunkLevel.isEntityTicking(entityTicking.get(key))) continue;
                    fabrolia$selectRandomChunk(randomTicks, key);
                }
            }
        }
        randomTicks.finish();
    }

    @Unique
    private void fabrolia$selectRandomChunk(RandomChunkPass pass, long key) {
        LevelChunk chunk = IslandChunks.ticking((ServerChunkCache) (Object) this, key, null, 0, null);
        if (chunk != null) pass.accept(chunk);
    }
}
