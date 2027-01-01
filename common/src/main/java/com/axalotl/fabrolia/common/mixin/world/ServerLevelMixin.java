package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.api.utils.ConcurrentCollections;
import com.axalotl.fabrolia.api.utils.SnapshotList;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.server.DistanceManagerAccessor;
import com.axalotl.fabrolia.common.parallelised.utils.FabroliaNavigationBatch;
import com.axalotl.fabrolia.common.parallelised.utils.FabroliaSafeNavigation;
import com.axalotl.fabrolia.common.parallelised.utils.SpawnIndex;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.BlockEventQueueAccess;
import com.axalotl.fabrolia.common.regions.BlockTickingPassAccess;
import com.axalotl.fabrolia.common.regions.CompletedChunkLevels;
import com.axalotl.fabrolia.common.regions.CompletedSimulationView;
import com.axalotl.fabrolia.common.regions.CrossDimArrivals;
import com.axalotl.fabrolia.common.regions.DebugSynchronizersAccess;
import com.axalotl.fabrolia.common.regions.EndArrivalSavedData;
import com.axalotl.fabrolia.common.regions.FabroliaLocks;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.FlatEntityTickListAccess;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.ForeignThreadHandoff;
import com.axalotl.fabrolia.common.regions.FunctionPassMark;
import com.axalotl.fabrolia.common.regions.IslandBlockEvents;
import com.axalotl.fabrolia.common.regions.IslandClock;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandFunctionHead;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.IslandScheduledTicks;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.axalotl.fabrolia.common.regions.NavRecompute;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionTickingAccess;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.TntExplosionFootprint;
import com.axalotl.fabrolia.common.regions.VanillaOutcome;
import com.axalotl.fabrolia.common.utils.SpawnFutureTaker;
import com.axalotl.fabrolia.common.utils.TickStats;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.particles.ExplosionParticleInfo;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.util.ProgressListener;
import net.minecraft.util.debug.LevelDebugSynchronizers;
import net.minecraft.util.debug.ServerDebugSubscribers;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.entity.raid.Raids;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import net.minecraft.world.level.storage.WritableLevelData;
import net.minecraft.world.ticks.LevelTicks;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongPredicate;
import java.util.function.Predicate;

@SuppressWarnings("all")
@Mixin(value = ServerLevel.class, priority = 1500)
public abstract class ServerLevelMixin extends Level implements WorldGenLevel,
        BlockEventQueueAccess, BlockTickingPassAccess {

    @Inject(method = "isHandlingTick", at = @At("HEAD"), cancellable = true)
    private void fabrolia$contextHandlingTick(CallbackInfoReturnable<Boolean> cir) {
        Boolean ctx = IslandClock.workerHandlingTick((ServerLevel) (Object) this);
        if (ctx != null) {
            cir.setReturnValue(ctx);
        }
    }

    @Shadow @Final public EntityTickList entityTickList;
    @Shadow @Final private ServerChunkCache chunkSource;
    @Shadow @Final @Mutable Set<Mob> navigatingMobs;
    @Shadow @Mutable @Final private List<ServerPlayer> players;
    @Shadow @Mutable @Final private Int2ObjectMap<EnderDragonPart> dragonParts;

    @Shadow public abstract @NotNull ServerLevel getLevel();

    /** Captures one completed simulation-level snapshot for {@code shouldTickBlocksAt(long)}. */
    @Override
    public LongPredicate fabrolia$blockTickingPass() {
        var tracker = ((DistanceManagerAccessor) this.chunkSource.chunkMap.getDistanceManager())
                .fabrolia$simulationChunkTracker();
        CompletedChunkLevels levels = ((CompletedSimulationView) tracker).fabrolia$completedLevels();
        return chunkKey -> ChunkLevel.isBlockTicking(levels.get(chunkKey));
    }

    @Unique
    private final Object fabrolia$explosionLock = new Object();

    @Inject(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At("HEAD"))
    private void fabrolia$continueSavedEndArrivals(BooleanSupplier hasTime, CallbackInfo ci) {
        if (RegionScheduler.forLevel(this.getLevel()) == null) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> EndArrivalSavedData.tickFallback(this.getLevel()));
        }
    }

    /** Guards {@code blockEvents} so concurrent workers preserve vanilla's deduplicating ordered-set semantics. */
    @Unique
    final Object fabrolia$blockEventLock = new Object();
    /** Canonical dedup spans shared, stashed, and captured queues until individual dequeue. */
    @Unique
    final ObjectLinkedOpenHashSet<BlockEventData> fabrolia$pendingBlockEventIdentities = new ObjectLinkedOpenHashSet<>();
    @Unique
    private int fabrolia$lastBatchSize = 256;
    @Unique
    private ArrayList<Entity> fabrolia$syncBuf;
    @Unique
    private ArrayList<Entity> fabrolia$liveBuf;

    protected ServerLevelMixin(WritableLevelData levelData, ResourceKey<Level> dimension, RegistryAccess registryAccess, Holder<DimensionType> dimensionTypeRegistration, boolean isClientSide, int maxChainedNeighborUpdates) {
        super(levelData, dimension, registryAccess, dimensionTypeRegistration, isClientSide, maxChainedNeighborUpdates);
    }

    @ModifyExpressionValue(method = "<init>",
            at = @At(value = "NEW", target = "net/minecraft/world/level/entity/PersistentEntitySectionManager"),
            require = 1, allow = 1)
    private PersistentEntitySectionManager<Entity> fabrolia$bindSpawnIndex(PersistentEntitySectionManager<Entity> manager) {
        ((SpawnIndex.ManagerBinding) manager).fabrolia$bindSpawnIndex((ServerLevel) (Object) this);
        return manager;
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void init(CallbackInfo ci) {
        navigatingMobs = ConcurrentCollections.newHashSet();
        // Rare login/logout writes rebuild the snapshot; broadcasts iterate lock-free.
        players = new SnapshotList<>();
        // Keep the dragon-part id index linearizable across Main target packets and island teardown.
        fabrolia$dragonPartsBacking = dragonParts;
        dragonParts = Int2ObjectMaps.synchronize(dragonParts);
        ((com.axalotl.fabrolia.common.regions.NewlyTickingChunks.EntitySink)
                ((ServerLevelEntityManagerAccessor) this).fabrolia$entityManager())
                .fabrolia$setNewlyTickingChunks(com.axalotl.fabrolia.common.regions.NewlyTickingChunks.of(this.getLevel()));
    }

    /** A mod can close a dimension it took out of the running server without the loader's event. */
    @Inject(method = "close", at = @At("HEAD"))
    private void fabrolia$endRuntime(CallbackInfo ci) {
        if (this.getLevel().getServer().isSameThread()) RegionScheduler.onLevelUnload(this.getLevel());
    }

    /** Pin the player list once per call so concurrent cross-island departures cannot shift loop indices. */
    @ModifyExpressionValue(method = "sendParticles(Lnet/minecraft/core/particles/ParticleOptions;ZZDDDIDDDDDD"
            + "Lnet/minecraft/network/protocol/game/ClientboundLevelParticlesPacket$RandomizationType;)I",
            at = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
                    target = "Lnet/minecraft/server/level/ServerLevel;players:Ljava/util/List;"))
    private List<ServerPlayer> fabrolia$sendParticlesToOneList(List<ServerPlayer> now,
            @Share("fabrolia$players") LocalRef<List<ServerPlayer>> first) {
        if (first.get() == null) first.set(SnapshotList.pinned(now));
        return first.get();
    }

    /** Backing map of synchronized {@link #dragonParts}; read unsynchronized only for the empty fast path. */
    @Unique
    private Int2ObjectMap<?> fabrolia$dragonPartsBacking;

    /**
     * Fast-path empty check avoids contending on the {@code dragonParts} monitor during collision queries
     * when no dragon parts exist; concurrent adds still satisfy happens-before for ordered writes.
     */
    @WrapMethod(method = "dragonParts")
    private Collection<EnderDragonPart> fabrolia$snapshotDragonParts(Operation<Collection<EnderDragonPart>> original) {
        if (this.fabrolia$dragonPartsBacking.isEmpty()) return List.of();
        synchronized (dragonParts) {
            return List.copyOf(original.call());
        }
    }

    /** Routes block and fluid scheduled ticks to async island lanes when active, else runs vanilla. */
    @WrapOperation(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/ticks/LevelTicks;"
                            + "tick(JILjava/util/function/BiConsumer;)V"),
            require = 2,
            allow = 2)
    private <T> void fabrolia$islandScheduledTicks(LevelTicks<T> instance, long gameTime, int maxTicks,
                                                   BiConsumer<BlockPos, T> ticker, Operation<Void> original) {
        com.axalotl.fabrolia.common.regions.NewlyTickingChunks.atSchedSlot(this.getLevel());
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (IslandScheduledTicks.slotPartitionedAsync(instance, this.getLevel(), gameTime, maxTicks, ticker)) {
                return;
            }
            original.call(instance, gameTime, maxTicks, ticker);
        });
    }

    /**
     * A failure is not published here: vanilla's {@code guardEntityTick} around this call may still contain it
     * (NeoForge's {@code removeErroringEntities}, a mod that takes broken entities out of the world). What gets past
     * it is fatal in {@code ParallelProcessor.tickVanillaGuarded}.
     */
    @WrapMethod(method = "tickNonPassenger(Lnet/minecraft/world/entity/Entity;)V")
    private void fabrolia$guardTickNonPassenger(Entity entity, Operation<Void> original) {
        ParallelProcessor.TickGuard guard = (ParallelProcessor.TickGuard) entity;
        if (guard.fabrolia$tickLease().isArrivalPending()) return;
        if (!guard.fabrolia$tryBeginTick()) return;
        Throwable failure = null;
        try {
            MobTurn.enterBody();
            original.call(entity);
        } catch (Throwable thrown) {
            failure = thrown;
        } finally {
            try {
                guard.fabrolia$endTick();
            } catch (Throwable cleanup) {
                failure = RegionScheduler.publishFatalAndSelectWinner(
                        FailStops.mergeFailure(failure, cleanup));
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    @Unique
    private static CompletableFuture<Void> fabrolia$beginFlatFanout(
            ExecutorService executor, int batchCount,
            FabroliaFlatFailureGate gate, FabroliaFlatBatch body) {
        if (batchCount <= 0) return CompletableFuture.completedFuture(null);
        FabroliaFlatFanout fanout;
        try {
            fanout = new FabroliaFlatFanout(batchCount, gate, body);
        } catch (Throwable constructionFailure) {
            Throwable winner = gate.publish(constructionFailure);
            CompletableFuture<Void> failed = new CompletableFuture<>();
            failed.completeExceptionally(winner);
            return failed;
        }
        try {
            for (FabroliaFlatTask task : fanout.tasks) {
                gate.runNext(() -> executor.execute(task));
            }
        } catch (Throwable submissionFailure) {
            gate.publish(submissionFailure);
        } finally {
            fanout.finishSubmission();
        }
        return fanout.completion;
    }

    @Unique
    private static void fabrolia$recordFlatFailure(FabroliaFlatFailureGate failure, Throwable thrown) {
        failure.publish(thrown);
    }

    @Unique
    private static void fabrolia$recordFlatCleanupFailure(FabroliaFlatFailureGate failure, Throwable cleanup) {
        failure.recordCleanup(cleanup);
    }

    @Unique
    private void fabrolia$awaitFlatTerminal(CompletableFuture<?> future, FabroliaFlatFailureGate failure) {
        if (future == null) return;
        MinecraftServer server = this.getServer();
        if (server != null && server.isSameThread()) {
            server.blockingCount++;
            try {
                while (!future.isDone()) {
                    boolean progressed = false;
                    if (failure.failureOrNull() == null) {
                        try {
                            for (ServerLevel level : server.getAllLevels()) {
                                if (failure.failureOrNull() != null) break;
                                if (RegionScheduler.callSuccessBooleanIfHealthy(
                                        () -> level.getChunkSource().mainThreadProcessor.pollTask())) {
                                    progressed = true;
                                }
                            }
                        } catch (Throwable progressFailure) {
                            failure.publish(progressFailure);
                        }
                    }
                    if (!progressed) {
                        LockSupport.parkNanos("Fabrolia ServerLevel flat fail-stop await", 100_000L);
                    }
                }
            } finally {
                server.blockingCount--;
            }
        } else {
            while (!future.isDone()) {
                LockSupport.parkNanos("Fabrolia ServerLevel flat fail-stop await off-main", 100_000L);
            }
        }
        try {
            future.join();
        } catch (Throwable wrapped) {
            fabrolia$recordFlatFutureFailure(failure, wrapped);
        }
    }

    @Unique
    private static void fabrolia$recordFlatFutureFailure(FabroliaFlatFailureGate failure, Throwable transported) {
        try {
            RegionScheduler.throwWorkerFailureIfAny();
        } catch (Throwable globalWinner) {
            failure.publish(globalWinner);
            return;
        }
        failure.publish(fabrolia$unwrapFlatFailure(transported));
    }

    @Unique
    private static Throwable fabrolia$unwrapFlatFailure(Throwable failure) {
        Throwable exact = failure;
        while ((exact instanceof CompletionException || exact instanceof ExecutionException)
                && exact.getCause() != null) {
            exact = exact.getCause();
        }
        return exact;
    }

    @Unique
    private static void fabrolia$throwFlatFailure(FabroliaFlatFailureGate failure) {
        Throwable thrown = failure.failureOrNull();
        if (thrown != null) FailStops.<RuntimeException>rethrow(thrown);
        try {
            RegionScheduler.throwWorkerFailureIfAny();
        } catch (Throwable globalWinner) {
            FailStops.<RuntimeException>rethrow(failure.publish(globalWinner));
        }
    }


    @WrapMethod(method = "tickPassenger(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/entity/Entity;)V")
    private void fabrolia$guardTickPassenger(Entity vehicle, Entity entity, Operation<Void> original) {
        if (((ParallelProcessor.TickGuard) vehicle).fabrolia$tickLease().isArrivalPending()
                || ((ParallelProcessor.TickGuard) entity).fabrolia$tickLease().isArrivalPending()) return;
        // The source ride is retained for the between-unit transfer, not dead.
        // Vanilla's pre-body isRemoved gate would otherwise dismount a rider
        // hidden by this same source frame's temporary departure visibility.
        if (vehicle.getRemovalReason() == null && entity.getRemovalReason() == null
                && (NetherPortalTransfers.isSourceMutationBlocked(vehicle)
                || NetherPortalTransfers.isSourceMutationBlocked(entity))) return;
        if (RegionScheduler.deferUnclaimedCopperPassenger(vehicle, entity)) return;
        // Subtree carrying a player not owned by this worker ticks on Main.
        if (RegionScheduler.deferForeignPlayerPassenger(vehicle, entity)) return;
        ParallelProcessor.TickGuard guard = (ParallelProcessor.TickGuard) entity;
        if (!guard.fabrolia$tryBeginTick()) return;
        Throwable failure = null;
        try {
            original.call(vehicle, entity);
        } catch (Throwable thrown) {
            // The root's guardEntityTick decides, as in fabrolia$guardTickNonPassenger.
            failure = thrown;
        } finally {
            try {
                guard.fabrolia$endTick();
            } catch (Throwable cleanup) {
                Throwable candidate = FailStops.mergeFailure(failure, cleanup);
                failure = RegionScheduler.publishFatalAndSelectWinner(candidate);
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /**
     * tickPassenger has removal/vehicle gates before its actual body; stamp only at {@code commonTick}
     * so early returns do not suppress a later standalone consumer in the same phase.
     */
    @WrapOperation(
            method = "tickPassenger(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/entity/Entity;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;commonTick()V"),
            require = 1)
    private void fabrolia$stampPassengerBody(Entity entity, Operation<Void> original) {
        IslandFunctionHead.entityTicked((FunctionPassMark) entity);
        if (entity instanceof ServerPlayer player) {
            AsyncIslandPlayerTicks.noteMainEntityBody(player);
        }
        original.call(entity);
    }

    /** Admits each canonical EntityTickList guardEntityTick body against a peer fatal. */
    @WrapOperation(
            method = "lambda$tick$0(Lnet/minecraft/world/TickRateManager;"
                    + "Lnet/minecraft/util/profiling/ProfilerFiller;"
                    + "Lnet/minecraft/world/entity/Entity;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;guardEntityTick("
                            + "Ljava/util/function/Consumer;"
                            + "Lnet/minecraft/world/entity/Entity;)V",
                    ordinal = 0),
            require = 1,
            allow = 1)
    private void fabrolia$exactOrdinalPlayerBody(ServerLevel level, Consumer<Entity> ticker, Entity entity,
                                                 Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(level, ticker, entity));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/attribute/EnvironmentAttributeSystem;invalidateTickCache()V"),
            require = 1, allow = 1)
    private void fabrolia$admitEnvironmentTickCacheInvalidation(EnvironmentAttributeSystem instance,
                                                                Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/border/WorldBorder;tick()V"),
            require = 1, allow = 1)
    private void fabrolia$admitWorldBorderTick(WorldBorder instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;advanceWeatherCycle()V"),
            require = 1, allow = 1)
    private void fabrolia$admitWeatherTick(ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    // Sleep clock advance is admitted by the platform modules' ServerLevelSleepClockMixin (NeoForge patches it out of
    // tick).

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;wakeUpAllPlayers()V"),
            require = 1, allow = 1)
    private void fabrolia$admitWakePlayers(ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;resetWeatherCycle()V"),
            require = 1, allow = 1)
    private void fabrolia$admitWeatherReset(ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;updateSkyBrightness()V"),
            require = 1, allow = 1)
    private void fabrolia$admitSkyBrightnessUpdate(ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;tickTime()V"),
            require = 1, allow = 1)
    private void fabrolia$admitLevelTimeTick(ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/raid/Raids;tick(Lnet/minecraft/server/level/ServerLevel;)V"),
            require = 1, allow = 1)
    private void fabrolia$admitRaidCollectionTick(Raids instance, ServerLevel level, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance, level));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerChunkCache;tick(Ljava/util/function/BooleanSupplier;Z)V"),
            require = 1, allow = 1)
    private void fabrolia$admitChunkSourceTick(ServerChunkCache instance, BooleanSupplier haveTime,
                                               boolean tickChunks, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance, haveTime, tickChunks));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;resetEmptyTime()V"),
            require = 1, allow = 1)
    private void fabrolia$admitEmptyTimeReset(ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "FIELD", target = "Lnet/minecraft/server/level/ServerLevel;emptyTime:I",
                    opcode = Opcodes.PUTFIELD),
            require = 1, allow = 1)
    private void fabrolia$admitEmptyTimeIncrement(ServerLevel instance, int value, Operation<Void> original) {
        // Linearize the sole PUTFIELD against W rather than holding a permit across the later pause boundary.
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance, value));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/dimension/end/EnderDragonFight;tick()V"),
            require = 1, allow = 1)
    private void fabrolia$admitEnderDragonFightTick(EnderDragonFight instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;tickBlockEntities()V"),
            require = 1, allow = 1)
    private void fabrolia$admitBlockEntityTick(ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/entity/PersistentEntitySectionManager;tick()V"),
            require = 1, allow = 1)
    private void fabrolia$admitEntityManagerTick(PersistentEntitySectionManager<?> instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    /** Admits level-tail entity tracking sends and flushes frozen island trackers first when server is frozen. */
    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ChunkMap;sendEntityChanges()V"),
            require = 1, allow = 1)
    private void fabrolia$admitEntityTrackingSend(ChunkMap instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            RegionizedServer runtime = RegionScheduler.forLevel((ServerLevel) (Object) this);
            if (runtime != null) runtime.publishFrozenIslandTracking();
            original.call(instance);
        });
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/redstone/CollectingNeighborUpdater;"
                            + "setDebugListener(Ljava/util/function/Consumer;)V"),
            require = 2, allow = 2)
    private void fabrolia$admitNeighborDebugListener(CollectingNeighborUpdater instance, Consumer<?> listener,
                                                     Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance, listener));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/util/debug/LevelDebugSynchronizers;"
                            + "tick(Lnet/minecraft/util/debug/ServerDebugSubscribers;)V"),
            require = 1, allow = 1)
    private void fabrolia$admitLevelDebugSynchronizersTick(LevelDebugSynchronizers instance,
                                                           ServerDebugSubscribers subscribers,
                                                           Operation<Void> original) {
        if (((DebugSynchronizersAccess) instance).fabrolia$readsWorldNext(subscribers)) {
            AsyncIslandPlayerTicks.runFencedMainMutation(
                    "debug renderers", () -> original.call(instance, subscribers));
            return;
        }
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance, subscribers));
    }

    /** Whole-level W-vs-entry cut around vanilla's ServerLevel.tick. */
    @WrapMethod(method = "tick(Ljava/util/function/BooleanSupplier;)V")
    private void fabrolia$exactPlayerLevelTurn(BooleanSupplier hasTimeLeft, Operation<Void> original) {
        Throwable failure = null;
        try {
            // Check W without retaining an external permit across the body (the body awaits pool fixed points).
            RegionScheduler.commitSuccessIfHealthy(() -> {});
            original.call(hasTimeLeft);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        if (failure == null) {
            try {
                // Refuse a normal return if peer W won during the level body.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/entity/EntityTickList;forEach(Ljava/util/function/Consumer;)V",
                    ordinal = 0),
            require = 1,
            allow = 1)
    private void overwriteEntityTicking(EntityTickList entityTickList, Consumer<Entity> consumer,
                                        Operation<Void> originalEntityList) {
        ProfilerFiller profiler = Profiler.get();
        ServerLevel self = this.getLevel();
        var recording = TickStats.currentRecording();
        long batchStart = recording == null ? 0L : System.nanoTime();

        if (!FabroliaConfig.disabled && FabroliaConfig.enableRegionThreading && RegionScheduler.isActive()) {
            // Per-region FIFO preserves vanilla's spawn -> random ticks -> entities order; join global pre-entity work
            // first.
            var rsLease = RegionScheduler.forLevel(self);
            if (rsLease != null) {
                CrossDimArrivals.rearmPendingLeases(rsLease);
            }
            AtomicReference<CompletableFuture<Void>> regionAllRef = new AtomicReference<>();
            RegionScheduler.runSuccessBodyIfHealthy(() -> regionAllRef.set(
                    RegionScheduler.dispatchPreEntityWork(self)));
            CompletableFuture<Void> regionAll = Objects.requireNonNull(
                    regionAllRef.get(), "region dispatch did not publish its barrier");
            rsLease.joinGlobalPreEntityWork(regionAll);
            // Service idle islands' MAIN_SYNC work without parking behind running async units.
            RegionScheduler.drainReadyMainSyncTicks();
            rsLease.tickGlobalEntitiesInVanillaOrder(consumer);
            var rsDefer = RegionScheduler.forLevel(self);
            if (rsDefer != null) {
                // Replay global-timeline cross-region deferrals (island deferrals run inside their own units).
                RegionScheduler.runSuccessBodyIfHealthy(rsDefer::drainDeferredCrossRegion);
                // Bounded same-tick drain window for routed island commands.
                if (rsDefer.asyncActive && IslandCommands.hasRoutedPending()) {
                    RegionScheduler.runSuccessBodyIfHealthy(() -> IslandCommands.drainRoutedBatch());
                }
            }
            RegionScheduler.drainOverdueMainSyncTicks();
            RegionScheduler.drainOverdueMainTracking();
            RegionScheduler.runSuccessBodyIfHealthy(() -> ParallelProcessor.onEntityTickBatchEnd(recording, batchStart));
            return;
        }

        // Regions off: fail-stop flat fan-out over the vanilla entity list.
        FabroliaFlatFailureGate flatFailure = new FabroliaFlatFailureGate();
        CompletableFuture<Void> spawnFuture = ((Object) this.chunkSource) instanceof SpawnFutureTaker taker
                ? taker.fabrolia$takeSpawnFuture() : null;
        // Vanilla finishes the chunk phase before starting the entity list. A birth in
        // an accepted spawn callback belongs to this cut, and can itself change its venue.
        if (spawnFuture != null) {
            fabrolia$awaitFlatTerminal(spawnFuture, flatFailure);
            fabrolia$throwFlatFailure(flatFailure);
        }
        DistanceManager distanceManager = this.chunkSource.chunkMap.getDistanceManager();
        TickRateManager tickRateManager = this.tickRateManager();
        if (fabrolia$liveBuf == null) fabrolia$liveBuf = new ArrayList<>(256);
        else fabrolia$liveBuf.clear();
        ArrayList<Entity> liveList = fabrolia$liveBuf;
        Consumer<Entity> captureLive = e -> flatFailure.runNext(() -> {
            if (e != null && !e.isRemoved() && !tickRateManager.isEntityFrozen(e)) liveList.add(e);
        });
        try {
            if (FabroliaConfig.disabled) {
                flatFailure.runNext(() -> entityTickList.forEach(captureLive));
            } else if (((FlatEntityTickListAccess) entityTickList).fabrolia$visitFlatEntities(captureLive,
                    entity -> fabrolia$tickFlatSerialEntity(entity, self, tickRateManager, distanceManager,
                            profiler, flatFailure))) {
                if (fabrolia$syncBuf != null) fabrolia$syncBuf.clear();
                RegionScheduler.runSuccessBodyIfHealthy(
                        () -> ParallelProcessor.onEntityTickBatchEnd(recording, batchStart));
                return;
            }
        } catch (Throwable thrown) {
            fabrolia$recordFlatFailure(flatFailure, thrown);
        }

        int liveCount = liveList.size();
        CompletableFuture<Void> despawnWork = null;
        if (flatFailure.failureOrNull() == null && FabroliaConfig.enableFabroliaDespawn
                && !FabroliaConfig.disabled && liveCount > 0) {
            ExecutorService despawnExecutor = ParallelProcessor.executor;
            int despawnPool = Math.max(1, ParallelProcessor.getPoolSize());
            int despawnChunkSize = Math.max(16, (liveCount + despawnPool - 1) / despawnPool);
            int despawnChunks = (liveCount + despawnChunkSize - 1) / despawnChunkSize;
            despawnWork = fabrolia$beginFlatFanout(despawnExecutor, despawnChunks, flatFailure,
                    (failureGate, batchIndex) -> {
                        int from = batchIndex * despawnChunkSize;
                        int to = Math.min(from + despawnChunkSize, liveCount);
                        for (int j = from; j < to; j++) {
                            int entityIndex = j;
                            failureGate.runNext(() -> {
                                Entity ent = liveList.get(entityIndex);
                                if (!ent.isRemoved() && !fabrolia$waitsForNetherSide(ent)
                                        && !((ParallelProcessor.TickGuard) ent).fabrolia$tickLease().isArrivalPending()) {
                                    ent.checkDespawn();
                                }
                            });
                        }
                    });
            fabrolia$awaitFlatTerminal(despawnWork, flatFailure);
        } else if (flatFailure.failureOrNull() == null) {
            boolean pushed = false;
            try {
                flatFailure.runNext(() -> profiler.push("checkDespawn"));
                pushed = true;
            } catch (Throwable thrown) {
                fabrolia$recordFlatFailure(flatFailure, thrown);
            }
            if (pushed) {
                try {
                    for (int i = 0; i < liveCount; i++) {
                        int entityIndex = i;
                        try {
                            flatFailure.runNext(() -> {
                                Entity ent = liveList.get(entityIndex);
                                if (!ent.isRemoved() && !fabrolia$waitsForNetherSide(ent)
                                        && !((ParallelProcessor.TickGuard) ent).fabrolia$tickLease().isArrivalPending()) {
                                    ent.checkDespawn();
                                }
                            });
                        } catch (Throwable thrown) {
                            fabrolia$recordFlatFailure(flatFailure, thrown);
                            break;
                        }
                    }
                } finally {
                    try {
                        profiler.pop();
                    } catch (Throwable cleanup) {
                        fabrolia$recordFlatCleanupFailure(flatFailure, cleanup);
                    }
                }
            }
        }

        fabrolia$throwFlatFailure(flatFailure);

        ArrayList<Entity> pendingFabrolia = new ArrayList<>(fabrolia$lastBatchSize);
        if (fabrolia$syncBuf == null) fabrolia$syncBuf = new ArrayList<>(64);
        else fabrolia$syncBuf.clear();
        ArrayList<Entity> syncDeferred = fabrolia$syncBuf;
        for (int i = 0; i < liveCount; i++) {
            int entityIndex = i;
            try {
                flatFailure.runNext(() -> {
                    Entity entity = liveList.get(entityIndex);
                    if (entity.isRemoved() || tickRateManager.isEntityFrozen(entity)
                            || fabrolia$waitsForNetherSide(entity)) return;
                    if (!fabrolia$admitFlatRoot(entity, distanceManager)) return;
                    if (!FabroliaConfig.disabled && !ParallelProcessor.shouldTickSynchronously(entity)) {
                        pendingFabrolia.add(entity);
                    } else {
                        syncDeferred.add(entity);
                    }
                });
            } catch (Throwable thrown) {
                fabrolia$recordFlatFailure(flatFailure, thrown);
                break;
            }
        }
        fabrolia$throwFlatFailure(flatFailure);

        int pendingCount = pendingFabrolia.size();
        CompletableFuture<Void> entityWork = null;
        if (pendingCount > 0) {
            ExecutorService entityExecutor = ParallelProcessor.executor;
            int pool = Math.max(1, ParallelProcessor.getPoolSize());
            int chunkSize = Math.max(8, (pendingCount + pool - 1) / pool);
            int chunks = (pendingCount + chunkSize - 1) / chunkSize;
            ArrayList<Entity> pending = pendingFabrolia;
            entityWork = fabrolia$beginFlatFanout(entityExecutor, chunks, flatFailure,
                    (failureGate, batchIndex) -> {
                        int from = batchIndex * chunkSize;
                        int to = Math.min(from + chunkSize, pendingCount);
                        for (int j = from; j < to; j++) {
                            int entityIndex = j;
                            failureGate.runNext(
                                    () -> ParallelProcessor.tickEntity(self, pending.get(entityIndex), true));
                        }
                    });
        }

        int syncCount = syncDeferred.size();
        if (syncCount > 0) {
            boolean pushed = false;
            try {
                flatFailure.runNext(() -> profiler.push("tickSync"));
                pushed = true;
            } catch (Throwable thrown) {
                fabrolia$recordFlatFailure(flatFailure, thrown);
            }
            if (pushed) {
                try {
                    for (int i = 0; i < syncCount; i++) {
                        int entityIndex = i;
                        try {
                            flatFailure.runNext(
                                    () -> ParallelProcessor.tickEntity(self, syncDeferred.get(entityIndex), false));
                        } catch (Throwable thrown) {
                            fabrolia$recordFlatFailure(flatFailure, thrown);
                            break;
                        }
                    }
                } finally {
                    try {
                        profiler.pop();
                    } catch (Throwable cleanup) {
                        fabrolia$recordFlatCleanupFailure(flatFailure, cleanup);
                    }
                }
            }
        }

        fabrolia$awaitFlatTerminal(entityWork, flatFailure);
        fabrolia$throwFlatFailure(flatFailure);
        RegionScheduler.commitSuccessIfHealthy(() -> {
            fabrolia$lastBatchSize = Math.max(64, pendingCount + (pendingCount >> 2));
        });
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> ParallelProcessor.onEntityTickBatchEnd(recording, batchStart));
    }

    /** No despawn fanout here: an earlier tick may change whether a later mob
     * persists, is frozen, still exists, or is now riding another entity. */
    @Unique
    private static void fabrolia$tickFlatSerialEntity(Entity entity, ServerLevel level, TickRateManager tickRateManager,
                                                      DistanceManager distanceManager, ProfilerFiller profiler,
                                                      FabroliaFlatFailureGate gate) {
        gate.runNext(() -> {
            if (entity.isRemoved() || tickRateManager.isEntityFrozen(entity)
                    || ((ParallelProcessor.TickGuard) entity).fabrolia$tickLease().isArrivalPending()
                    || fabrolia$waitsForNetherSide(entity)) return;
            boolean sectionOpen = false;
            try {
                profiler.push("checkDespawn");
                sectionOpen = true;
                entity.checkDespawn();
                sectionOpen = false;  // a throwing pop must not be retried
                profiler.pop();
                // 26.3 checks range and vehicle after despawn, without repeating the removal/freeze gates.
                if (fabrolia$admitFlatRoot(entity, distanceManager)) {
                    profiler.push("tick");
                    sectionOpen = true;
                    ParallelProcessor.tickEntity(level, entity, false);
                    sectionOpen = false;
                    profiler.pop();
                }
            } catch (Throwable thrown) {
                Throwable winner = gate.publish(thrown);
                if (sectionOpen) {
                    try {
                        profiler.pop();
                    } catch (Throwable cleanup) {
                        gate.recordCleanup(cleanup);
                    }
                }
                FailStops.<RuntimeException>rethrow(winner);
            }
        });
    }

    /** It left through a portal in an earlier tick. */
    @Unique
    private static boolean fabrolia$waitsForNetherSide(Entity entity) {
        return !(entity instanceof ServerPlayer) && ((ParallelProcessor.TickGuard) entity).fabrolia$isPortalPending();
    }

    @Unique
    private static boolean fabrolia$admitFlatRoot(Entity entity, DistanceManager distanceManager) {
        if (!(entity instanceof ServerPlayer)
                && !distanceManager.inEntityTickingRange(entity.chunkPosition().pack())) return false;
        Entity vehicle = entity.getVehicle();
        if (vehicle != null) {
            if (vehicle instanceof ParallelProcessor.TickGuard vg && vg.fabrolia$isPortalPending()) return false;
            if (!vehicle.isRemoved() && vehicle.hasPassenger(entity)) return false;
            entity.stopRiding();
        }
        return true;
    }

    @Shadow @Final private ObjectLinkedOpenHashSet<BlockEventData> blockEvents;

    @Override
    public Object fabrolia$blockEventLock() {
        return fabrolia$blockEventLock;
    }

    @Override
    public ObjectLinkedOpenHashSet<BlockEventData> fabrolia$blockEvents() {
        return blockEvents;
    }

    @Override
    public ObjectLinkedOpenHashSet<BlockEventData> fabrolia$pendingBlockEventIdentities() {
        return fabrolia$pendingBlockEventIdentities;
    }

    /** With async islands live, processes only GLOBAL events here; island-owned
     * events are stashed in queue order for their island coordinator. */
    @WrapMethod(method = "runBlockEvents")
    private void fabrolia$islandBlockEvents(Operation<Void> original) {
        if (!IslandBlockEvents.runPartitioned(this.getLevel())) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> original.call());
        }
    }

    /** Quiesce this level's islands around the whole save: saveLevelData encodes
     * SavedData (Raids etc.) before chunkSource.save runs its own quiesce. */
    @WrapMethod(method = "save")
    private void fabrolia$quiesceIslandsForLevelSave(ProgressListener listener,
                                                     boolean flush, boolean skipSave,
                                                     Operation<Void> original) {
        if (IslandMainCall.onIslandThread()) {
            IslandMainCall.run("a save",
                    () -> this.fabrolia$quiesceIslandsForLevelSave(listener, flush, skipSave, original));
            return;
        }
        ServerLevel selfLevel = (ServerLevel) (Object) this;
        if (ForeignThreadHandoff.isForeign(selfLevel.getServer())) {
            ForeignThreadHandoff.runOnMain(selfLevel.getServer(),
                    "ServerLevel.save", () -> selfLevel.save(listener, flush, skipSave));
            return;
        }
        // A save listener of another mod may throw: /save-all reports that as a failed command.
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        RegionizedServer rsq = RegionScheduler.forLevel(this.getLevel());
        if (rsq == null || !rsq.asyncActive || rsq.currentThreadHoldsAllClaims()) {
            // Bypassing the quiesce must still take the W-vs-body cut for another level's generation.
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                RegionTickingAccess chunkMap = (RegionTickingAccess) (Object) this.chunkSource.chunkMap;
                chunkMap.fabrolia$flushDeferredOwnerUnloads();
                if (!skipSave) EndArrivalSavedData.beforeLevelSave(this.getLevel());
                outcome.run(() -> original.call(listener, flush, skipSave));
                chunkMap.fabrolia$flushDeferredOwnerUnloads();
            });
            outcome.get();
            return;
        }
        boolean took = rsq.quiesceAllIslands();
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                RegionTickingAccess chunkMap = (RegionTickingAccess) (Object) this.chunkSource.chunkMap;
                chunkMap.fabrolia$flushDeferredOwnerUnloads();
                if (!skipSave) EndArrivalSavedData.beforeLevelSave(this.getLevel());
                outcome.run(() -> original.call(listener, flush, skipSave));
                chunkMap.fabrolia$flushDeferredOwnerUnloads();
            });
        } catch (Throwable primary) {
            failure = RegionScheduler.publishFatalAndSelectWinner(primary);
        }
        if (took) {
            failure = rsq.releaseAllIslands(failure);
        }
        if (failure == null) {
            try {
                // Claim release is cleanup, not permission to report success.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
        }
        outcome.get();
    }

    // Native and island drains share one admitted-identity set; callbacks run outside the lock.
    @Redirect(method = "blockEvent", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ObjectLinkedOpenHashSet;add(Ljava/lang/Object;)Z", remap = false))
    private boolean overwriteQueueAdd(ObjectLinkedOpenHashSet<BlockEventData> set, Object object) {
        return IslandBlockEvents.enqueue(this.getLevel(), (BlockEventData) object);
    }

    @Redirect(method = "clearBlockEvents", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ObjectLinkedOpenHashSet;removeIf(Ljava/util/function/Predicate;)Z", remap = false))
    private boolean overwriteQueueRemoveIf(ObjectLinkedOpenHashSet<BlockEventData> set, Predicate<BlockEventData> filter) {
        return IslandBlockEvents.clearBlockEvents(this.getLevel(), filter);
    }

    @Redirect(method = "runBlockEvents", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ObjectLinkedOpenHashSet;isEmpty()Z", remap = false))
    private boolean overwriteEmptyCheck(ObjectLinkedOpenHashSet<BlockEventData> set) {
        synchronized (fabrolia$blockEventLock) {
            return set.isEmpty();
        }
    }

    @Redirect(method = "runBlockEvents", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ObjectLinkedOpenHashSet;removeFirst()Ljava/lang/Object;", remap = false))
    private Object overwriteQueueRemoveFirst(ObjectLinkedOpenHashSet<BlockEventData> set) {
        return IslandBlockEvents.pollShared(this.getLevel());
    }

    @Redirect(method = "runBlockEvents", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ObjectLinkedOpenHashSet;addAll(Ljava/util/Collection;)Z", remap = false))
    private boolean overwriteQueueAddAll(ObjectLinkedOpenHashSet<BlockEventData> set, Collection<? extends BlockEventData> c) {
        return IslandBlockEvents.requeueShared(this.getLevel(), c);
    }

    @Redirect(method = "sendBlockUpdated", at = @At(value = "FIELD", target = "Lnet/minecraft/server/level/ServerLevel;isUpdatingNavigations:Z", opcode = Opcodes.PUTFIELD))
    private void skipSendBlockUpdatedCheck(ServerLevel instance, boolean value) {
    }

    @Inject(method = "sendBlockUpdated", at = @At("HEAD"))
    private void fabrolia$petFloorMayChange(BlockPos pos, BlockState old, BlockState current, int flags, CallbackInfo ci) {
        RegionScheduler.petFloorMayChange(this.getLevel(), pos);
    }

    /** Monitor-free snapshot check avoids blocking on a nav monitor held by a worker parked on main. */
    @Redirect(method = "sendBlockUpdated", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/navigation/PathNavigation;shouldRecomputePath(Lnet/minecraft/core/BlockPos;)Z"))
    private boolean fabrolia$monitorFreeScan(PathNavigation nav, BlockPos pos) {
        if (nav instanceof FabroliaSafeNavigation safe) {
            Mob m = safe.fabrolia$navMob();
            if (m == null || m.isRemoved()) return false;
            return safe.fabrolia$shouldRecomputePathSafe(pos);
        }
        return nav.shouldRecomputePath(pos);
    }

    /** Runs recomputePath inline only in the mob's owner context, deferring otherwise to avoid deadlock. */
    @Redirect(method = "sendBlockUpdated", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/navigation/PathNavigation;recomputePath()V"))
    private void fabrolia$ownerRoutedRecompute(PathNavigation nav) {
        NavRecompute.recomputeOwnerSafe(this.getLevel(), nav);
    }

    @WrapMethod(method = "explode")
    private void createExplosion(
            @Nullable Entity source,
            @Nullable DamageSource damageSource,
            @Nullable ExplosionDamageCalculator damageCalculator,
            double x, double y, double z,
            float radius,
            boolean fire,
            Level.ExplosionInteraction explosionInteraction,
            ParticleOptions smallExplosionParticles,
            ParticleOptions largeExplosionParticles,
            WeightedList<ExplosionParticleInfo> particleInfo,
            Holder<SoundEvent> explosionSound,
            Operation<Void> original
    ) {
        if (TntExplosionFootprint.leavesRunningIsland(this.getLevel(), x, z, radius)) {
            IslandMainCall.run("an explosion", () -> this.createExplosion(source, damageSource, damageCalculator,
                    x, y, z, radius, fire, explosionInteraction, smallExplosionParticles, largeExplosionParticles,
                    particleInfo, explosionSound, original));
            return;
        }
        // The entity query reaches two radii far; see TntExplosionFootprint for the margin.
        ForeignMainWork.changesBlocksAround(this.getLevel(), x, z, radius * 2.0 + 4.0);
        synchronized (FabroliaLocks.tickLockOr(this.fabrolia$explosionLock)) {
            FabroliaNavigationBatch navigationState = (Object) this instanceof FabroliaNavigationBatch batch
                    ? batch : null;
            final boolean[] restoreRequired = {false};
            // An explosion in a packet or command: vanilla's caller outlives another mod's exception.
            VanillaOutcome<Void> outcome = new VanillaOutcome<>();
            Throwable failure = null;
            try {
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    if (navigationState != null) {
                        navigationState.fabrolia$beginNavigationBatch();
                        restoreRequired[0] = true;
                    }
                    outcome.run(() -> original.call(
                            source, damageSource, damageCalculator,
                            x, y, z, radius, fire,
                            explosionInteraction,
                            smallExplosionParticles,
                            largeExplosionParticles,
                            particleInfo,
                            explosionSound
                    ));
                });
            } catch (Throwable bodyFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(bodyFailure);
            }

            // Cleanup never dispatches navigation; nested explosions keep their own suppression.
            if (restoreRequired[0]) {
                try {
                    navigationState.fabrolia$endNavigationBatch();
                } catch (Throwable cleanupFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(
                            FailStops.mergeFailure(failure, cleanupFailure));
                }
            }

            if (failure == null && restoreRequired[0]) {
                try {
                    // Path recomputation mutates state, so give it a fresh global W cut.
                    RegionScheduler.runSuccessBodyIfHealthy(navigationState::fabrolia$drainNavigationBatch);
                } catch (Throwable tailFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(tailFailure);
                }
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }
            outcome.get();
        }
    }

    @Unique
    @FunctionalInterface
    interface FabroliaFlatBatch {
        void run(FabroliaFlatFailureGate gate, int batchIndex);
    }

    @Unique
    static final class FabroliaFlatFailureGate {
        private static final int MAX_SUPPRESSED = 8;
        private final ArrayList<FabroliaFlatTask> handles = new ArrayList<>();
        private Throwable failure;
        private int suppressedCleanup;

        void runNext(Runnable body) {
            if (body == null) throw new NullPointerException("body");
            try {
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    synchronized (this) {
                        if (failure != null) {
                            FailStops.<RuntimeException>rethrow(failure);
                        }
                    }
                    body.run();
                });
            } catch (Throwable thrown) {
                FailStops.<RuntimeException>rethrow(publish(thrown));
            }
        }

        synchronized void register(FabroliaFlatTask[] tasks) {
            for (FabroliaFlatTask task : tasks) handles.add(task);
            if (failure != null) cancelQueuedLocked();
        }

        synchronized Throwable publish(Throwable candidate) {
            return publishLocked(candidate);
        }

        private Throwable publishLocked(Throwable candidate) {
            if (candidate == null) candidate = new NullPointerException("flat entity tick failure");
            if (failure == null) {
                failure = RegionScheduler.publishFatalAndSelectWinner(candidate);
                cancelQueuedLocked();
            }
            return failure;
        }

        private void cancelQueuedLocked() {
            for (FabroliaFlatTask task : handles) {
                try {
                    task.cancelQueuedBeforeStart();
                } catch (Throwable cleanup) {
                    mergeCleanupLocked(cleanup);
                }
            }
        }

        synchronized void recordCleanup(Throwable cleanup) {
            if (failure == null) {
                publishLocked(cleanup);
            } else {
                mergeCleanupLocked(cleanup);
            }
        }

        private void mergeCleanupLocked(Throwable cleanup) {
            if (cleanup != null && cleanup != failure && suppressedCleanup < MAX_SUPPRESSED) {
                try {
                    failure.addSuppressed(cleanup);
                    suppressedCleanup++;
                } catch (Throwable ignored) {
                }
            }
        }

        synchronized Throwable failureOrNull() {
            return failure;
        }
    }

    @Unique
    static final class FabroliaFlatFanout {
        private final FabroliaFlatFailureGate gate;
        private final FabroliaFlatTask[] tasks;
        private final AtomicInteger pending;
        private final CompletableFuture<Void> completion = new CompletableFuture<>();

        private FabroliaFlatFanout(int batchCount, FabroliaFlatFailureGate gate, FabroliaFlatBatch body) {
            this.gate = gate;
            this.tasks = new FabroliaFlatTask[batchCount];
            this.pending = new AtomicInteger(batchCount + 1);
            for (int i = 0; i < batchCount; i++) {
                tasks[i] = new FabroliaFlatTask(this, gate, body, i);
            }
            gate.register(tasks);
        }

        private void finishSubmission() {
            finishObligation();
        }

        private void finishTask() {
            finishObligation();
        }

        private void finishObligation() {
            int remaining = pending.decrementAndGet();
            if (remaining < 0) {
                Throwable duplicate = gate.publish(
                        new IllegalStateException("flat entity fan-out obligation completed more than once"));
                FailStops.<RuntimeException>rethrow(duplicate);
            }
            if (remaining == 0) {
                Throwable terminalFailure = gate.failureOrNull();
                if (terminalFailure == null) {
                    try {
                        RegionScheduler.commitSuccessIfHealthy(() -> {
                            if (!completion.complete(null)) {
                                throw new IllegalStateException("flat entity fan-out completed more than once");
                            }
                        });
                        return;
                    } catch (Throwable completionFailure) {
                        terminalFailure = gate.publish(completionFailure);
                    }
                }
                completion.completeExceptionally(terminalFailure);
            }
        }
    }

    @Unique
    static final class FabroliaFlatTask implements Runnable {
        private static final int QUEUED = 0;
        private static final int RUNNING = 1;
        private static final int TERMINAL = 2;
        private static final int CANCELLED = 3;
        private final FabroliaFlatFanout owner;
        private final FabroliaFlatFailureGate gate;
        private final FabroliaFlatBatch body;
        private final int batchIndex;
        private final AtomicInteger state = new AtomicInteger(QUEUED);

        private FabroliaFlatTask(FabroliaFlatFanout owner, FabroliaFlatFailureGate gate,
                                 FabroliaFlatBatch body, int batchIndex) {
            this.owner = owner;
            this.gate = gate;
            this.body = body;
            this.batchIndex = batchIndex;
        }

        @Override
        public void run() {
            if (!state.compareAndSet(QUEUED, RUNNING)) {
                if (state.get() != CANCELLED) {
                    Throwable duplicate = gate.publish(
                            new IllegalStateException("flat entity fan-out task executed more than once"));
                    FailStops.<RuntimeException>rethrow(duplicate);
                }
                return;
            }
            Throwable failure = null;
            try {
                gate.runNext(() -> body.run(gate, batchIndex));
            } catch (Throwable thrown) {
                failure = gate.publish(thrown);
            } finally {
                state.set(TERMINAL);
                owner.finishTask();
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }
        }

        private void cancelQueuedBeforeStart() {
            if (state.compareAndSet(QUEUED, CANCELLED)) {
                owner.finishTask();
            }
        }
    }
}
