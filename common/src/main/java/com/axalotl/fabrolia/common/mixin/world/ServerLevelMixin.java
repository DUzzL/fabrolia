package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.parallelised.utils.FabroliaNavigationBatch;
import com.axalotl.fabrolia.common.parallelised.utils.SpawnIndex;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.api.utils.ConcurrentCollections;
import com.axalotl.fabrolia.api.utils.SnapshotList;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.particles.ExplosionParticleInfo;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.level.*;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.storage.WritableLevelData;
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

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.TickRateManager;
import com.axalotl.fabrolia.common.utils.SpawnFutureTaker;
import com.axalotl.fabrolia.common.regions.FabroliaLocks;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.FlatEntityTickListAccess;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.TntExplosionFootprint;

@SuppressWarnings("all")
@Mixin(value = ServerLevel.class, priority = 1500)
public abstract class ServerLevelMixin extends Level implements WorldGenLevel,
        com.axalotl.fabrolia.common.regions.BlockEventQueueAccess,
        com.axalotl.fabrolia.common.regions.BlockTickingPassAccess {

    @org.spongepowered.asm.mixin.injection.Inject(method = "isHandlingTick", at = @At("HEAD"), cancellable = true)
    private void fabrolia$contextHandlingTick(
            org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Boolean> cir) {
        Boolean ctx = com.axalotl.fabrolia.common.regions.IslandClock.workerHandlingTick(
                (net.minecraft.server.level.ServerLevel) (Object) this);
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

    /** {@code shouldTickBlocksAt(long)} = {@code inBlockTickingRange} = the completed
     *  simulation level (DistanceManagerMixin), read from one captured snapshot. */
    @Override
    public java.util.function.LongPredicate fabrolia$blockTickingPass() {
        var tracker = ((com.axalotl.fabrolia.common.mixin.server.DistanceManagerAccessor)
                this.chunkSource.chunkMap.getDistanceManager()).fabrolia$simulationChunkTracker();
        com.axalotl.fabrolia.common.regions.CompletedChunkLevels.Reader levels =
                ((com.axalotl.fabrolia.common.regions.CompletedSimulationView) tracker)
                        .fabrolia$completedLevels().reader();
        return chunkKey -> net.minecraft.server.level.ChunkLevel.isBlockTicking(levels.get(chunkKey));
    }

    @Unique
    private final Object fabrolia$explosionLock = new Object();

    @Inject(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At("HEAD"))
    private void fabrolia$continueSavedEndArrivals(java.util.function.BooleanSupplier hasTime, CallbackInfo ci) {
        if (RegionScheduler.forLevel(this.getLevel()) == null) {
            RegionScheduler.runSuccessBodyIfHealthy(() ->
                    com.axalotl.fabrolia.common.regions.EndArrivalSavedData.tickFallback(this.getLevel()));
        }
    }

    /** Guards the vanilla {@code blockEvents} ObjectLinkedOpenHashSet so region workers can queue
     *  block events concurrently with each other and the main drain. Vanilla's SET semantics
     *  (dedup — a piston re-triggered several times in a tick queues ONE event — AND insertion
     *  order) MUST be preserved: the old ConcurrentLinkedQueue replacement lost the dedup, so a
     *  duplicate block event fired the piston twice → flying machines broke on themselves. */
    @Unique
    final Object fabrolia$blockEventLock = new Object();
    /** Canonical dedup spans shared, stashed and captured queues until an
     * event is individually dequeued, as vanilla's single ordered set does. */
    @Unique
    final ObjectLinkedOpenHashSet<BlockEventData> fabrolia$pendingBlockEventIdentities =
            new ObjectLinkedOpenHashSet<>();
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
        // SnapshotList: login/logout = rare write rebuilding snapshot; broadcast =
        // very hot lock-free iteration over the volatile snapshot array.
        players = new SnapshotList<>();
        // Entity-target packets may resolve an EnderDragonPart on physical Main
        // while an owning island publishes dragon teardown. Keep the exact
        // vanilla id index linearizable; the default synchronized wrapper uses
        // itself as the mutex for get/put/remove and its collection views.
        fabrolia$dragonPartsBacking = dragonParts;
        dragonParts = Int2ObjectMaps.synchronize(dragonParts);
        // FIX11 26.4 (owner question 11): the entity manager stamps chunks whose entities become loaded.
        ((com.axalotl.fabrolia.common.regions.NewlyTickingChunks.EntitySink)
                ((com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor) this).fabrolia$entityManager())
                .fabrolia$setNewlyTickingChunks(com.axalotl.fabrolia.common.regions.NewlyTickingChunks.of(this.getLevel()));
    }

    /** A mod can close a dimension it took out of the running server without the loader's event. */
    @Inject(method = "close", at = @At("HEAD"))
    private void fabrolia$endRuntime(CallbackInfo ci) {
        if (this.getLevel().getServer().isSameThread()) RegionScheduler.onLevelUnload(this.getLevel());
    }

    /** The loop asks for the list at every step, and a player can leave the level from another island meanwhile. */
    @ModifyExpressionValue(method = "sendParticles(Lnet/minecraft/core/particles/ParticleOptions;ZZDDDIDDDDDD"
            + "Lnet/minecraft/network/protocol/game/ClientboundLevelParticlesPacket$RandomizationType;)I",
            at = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
                    target = "Lnet/minecraft/server/level/ServerLevel;players:Ljava/util/List;"))
    private List<ServerPlayer> fabrolia$sendParticlesToOneList(List<ServerPlayer> now,
            @Share("fabrolia$players") LocalRef<List<ServerPlayer>> first) {
        if (first.get() == null) first.set(SnapshotList.pinned(now));
        return first.get();
    }

    /** The map the synchronized {@link #dragonParts} wrapper guards; read without its monitor only for emptiness. */
    @Unique
    private Int2ObjectMap<?> fabrolia$dragonPartsBacking;

    /**
     * Lithium's entity collision query reads this collection for every moving entity, and a level almost never
     * holds a part. An empty backing map answers the same empty list without the monitor all workers share. The
     * size read is racy: a part added by another thread at the same instant may be missed, exactly as by a
     * snapshot taken just before that add; any add ordered before this call is seen.
     */
    @WrapMethod(method = "dragonParts")
    private Collection<EnderDragonPart> fabrolia$snapshotDragonParts(
            Operation<Collection<EnderDragonPart>> original) {
        if (this.fabrolia$dragonPartsBacking.isEmpty()) return List.of();
        synchronized (dragonParts) {
            return List.copyOf(original.call());
        }
    }

    /**
     * Autonomous islands own their scheduled lanes; Main services only the
     * residual native complement. Without async islands (regions off or
     * synchronous region threading) the original scheduler runs under global
     * authority. Both block and fluid call sites use this boundary.
     */
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/ticks/LevelTicks;"
                            + "tick(JILjava/util/function/BiConsumer;)V"),
            require = 2,
            allow = 2)
    private <T> void fabrolia$islandScheduledTicks(net.minecraft.world.ticks.LevelTicks<T> instance,
                                                long gameTime, int maxTicks,
                                                java.util.function.BiConsumer<net.minecraft.core.BlockPos, T> ticker,
                                                Operation<Void> original) {
        // FIX11 26.4 step 6: Main's scheduled-tick slot of this level starts; later input changes are visible to
        // the scheduled ticks from the next tick (NewlyTickingChunks).
        com.axalotl.fabrolia.common.regions.NewlyTickingChunks.atSchedSlot(this.getLevel());
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (com.axalotl.fabrolia.common.regions.IslandScheduledTicks
                    .slotPartitionedAsync(
                            instance, this.getLevel(), gameTime, maxTicks, ticker)) {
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
                && (com.axalotl.fabrolia.common.regions.NetherPortalTransfers.isSourceMutationBlocked(vehicle)
                || com.axalotl.fabrolia.common.regions.NetherPortalTransfers.isSourceMutationBlocked(entity))) return;
        if (RegionScheduler.deferUnclaimedCopperPassenger(vehicle, entity)) return;
        // A subtree with a player this region worker does not own (attached by the
        // vehicle's own tick after the root visit chose this lane) ticks on Main.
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
     * tickPassenger has removal/vehicle gates before its actual body. Stamp only at the
     * exact commonTick invoke (26.3's tick head: invulnerability, old pos/rot, tickCount),
     * not at wrapper HEAD, or an early return would suppress a later legitimate
     * standalone consumer in the same global phase.
     */
    @WrapOperation(
            method = "tickPassenger(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/entity/Entity;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;commonTick()V"),
            require = 1)
    private void fabrolia$stampPassengerBody(Entity entity, Operation<Void> original) {
        // The passenger's real tick: re-open its per-tick function pass here,
        // after vanilla's removed/vehicle/tick-list gates.
        com.axalotl.fabrolia.common.regions.IslandFunctionHead.entityTicked(
                (com.axalotl.fabrolia.common.regions.FunctionPassMark) entity);
        if (entity instanceof ServerPlayer player) {
            com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks.noteMainEntityBody(player);
        }
        original.call(entity);
    }

    /**
     * Exact vanilla ordinal seam of the canonical EntityTickList pass. Every lambda
     * gate, checkDespawn call, profiler section and vehicle decision has already run
     * on physical main.
     */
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
    private void fabrolia$exactOrdinalPlayerBody(
            ServerLevel level, Consumer<Entity> ticker, Entity entity,
            Operation<Void> original) {
        // A fresh body permit prevents a peer W from being followed by this
        // vanilla guard body at its canonical ordinal.
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> original.call(level, ticker, entity));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/attribute/EnvironmentAttributeSystem;"
                            + "invalidateTickCache()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitEnvironmentTickCacheInvalidation(
            net.minecraft.world.attribute.EnvironmentAttributeSystem instance,
            Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/border/WorldBorder;tick()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitWorldBorderTick(
            net.minecraft.world.level.border.WorldBorder instance,
            Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;advanceWeatherCycle()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitWeatherTick(
            ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    // The sleep clock advance (vanilla moveToTimeMarker; NeoForge's
    // ClockAdjustment.apply) is admitted by the platform modules'
    // ServerLevelSleepClockMixin: NeoForge patches that call out of tick.

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;wakeUpAllPlayers()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitWakePlayers(
            ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;resetWeatherCycle()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitWeatherReset(
            ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;updateSkyBrightness()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitSkyBrightnessUpdate(
            ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;tickTime()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitLevelTimeTick(
            ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/raid/Raids;"
                            + "tick(Lnet/minecraft/server/level/ServerLevel;)V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitRaidCollectionTick(
            net.minecraft.world.entity.raid.Raids instance, ServerLevel level,
            Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> original.call(instance, level));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerChunkCache;"
                            + "tick(Ljava/util/function/BooleanSupplier;Z)V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitChunkSourceTick(
            ServerChunkCache instance, java.util.function.BooleanSupplier haveTime,
            boolean tickChunks, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> original.call(instance, haveTime, tickChunks));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;resetEmptyTime()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitEmptyTimeReset(
            ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "FIELD",
                    target = "Lnet/minecraft/server/level/ServerLevel;emptyTime:I",
                    opcode = Opcodes.PUTFIELD),
            require = 1,
            allow = 1)
    private void fabrolia$admitEmptyTimeIncrement(
            ServerLevel instance, int value, Operation<Void> original) {
        // Vanilla has already calculated old emptyTime + 1, but no state was
        // changed yet. Linearize the sole PUTFIELD against W instead of
        // retaining a permit across the level's later exact-pause boundary.
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> original.call(instance, value));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/dimension/end/"
                            + "EnderDragonFight;tick()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitEnderDragonFightTick(
            EnderDragonFight instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;tickBlockEntities()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitBlockEntityTick(
            ServerLevel instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/entity/"
                            + "PersistentEntitySectionManager;tick()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitEntityManagerTick(
            net.minecraft.world.level.entity.PersistentEntitySectionManager<?> instance,
            Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    /**
     * 26.4 moved {@code ServerEntity.sendChanges} out of {@code ChunkMap.tick}
     * (admitted with the chunk-source tick, {@code ServerChunkCacheMixin
     * .fabrolia$trackerOnMain}) into this level-tail call after entity
     * management. Admit it like every other level stage: no Main entity
     * publication after a fatal has won. Routing per tracker is unchanged
     * ({@code ServerEntityIslandTrackingMixin}). On a frozen server Main first
     * runs the tail flush of the islands, whose units run no body.
     */
    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;sendEntityChanges()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitEntityTrackingSend(
            net.minecraft.server.level.ChunkMap instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            RegionizedServer runtime = RegionScheduler.forLevel((ServerLevel) (Object) this);
            if (runtime != null) runtime.publishFrozenIslandTracking();
            original.call(instance);
        });
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/redstone/"
                            + "CollectingNeighborUpdater;"
                            + "setDebugListener(Ljava/util/function/Consumer;)V"),
            require = 2,
            allow = 2)
    private void fabrolia$admitNeighborDebugListener(
            net.minecraft.world.level.redstone.CollectingNeighborUpdater instance,
            java.util.function.Consumer<?> listener, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> original.call(instance, listener));
    }

    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/util/debug/LevelDebugSynchronizers;"
                            + "tick(Lnet/minecraft/util/debug/ServerDebugSubscribers;)V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitLevelDebugSynchronizersTick(
            net.minecraft.util.debug.LevelDebugSynchronizers instance,
            net.minecraft.util.debug.ServerDebugSubscribers subscribers,
            Operation<Void> original) {
        if (((com.axalotl.fabrolia.common.regions.DebugSynchronizersAccess) instance)
                .fabrolia$readsWorldNext(subscribers)) {
            // An operator looks at mobs or blocks through a debug renderer: one fence per tick of this level.
            com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks.runFencedMainMutation(
                    "debug renderers", () -> original.call(instance, subscribers));
            return;
        }
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> original.call(instance, subscribers));
    }

    /** Whole-level W-vs-entry cut around vanilla's ServerLevel.tick. */
    @WrapMethod(method = "tick(Ljava/util/function/BooleanSupplier;)V")
    private void fabrolia$exactPlayerLevelTurn(java.util.function.BooleanSupplier hasTimeLeft,
                                               Operation<Void> original) {
        Throwable failure = null;
        try {
            // Logical entry is selected under the global W lock, but no external
            // permit survives this cut: the level body later requests pool fixed
            // points and must never wait on its own level body.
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
        long batchStart = System.nanoTime();


        // Join deferred global chunk work before the canonical Main entity
        // snapshot. Island coordinators perform their own queue join and
        // finite linked-list entity pass. The existing per-entity worker gates
        // and Main compatibility lane remain part of each island pass.
        if (!FabroliaConfig.disabled && FabroliaConfig.enableRegionThreading && RegionScheduler.isActive()) {
            // Entity tasks land in each region's queue AFTER its spawn and random-tick
            // tasks (chunk phase submitted them first) — per-region FIFO gives every
            // area vanilla's spawn → random ticks → entities order; this single barrier
            // covers all three phases at once.
            // Dispatch arms deferred global spawn/random work before its queue cut;
            // join the group AND those chunk receipts before the vanilla entity list.
            var rsLease = RegionScheduler.forLevel(self);
            if (rsLease != null) {
                com.axalotl.fabrolia.common.regions.CrossDimArrivals.rearmPendingLeases(rsLease);
            }
            java.util.concurrent.atomic.AtomicReference<CompletableFuture<Void>> regionAllRef =
                    new java.util.concurrent.atomic.AtomicReference<>();
            RegionScheduler.runSuccessBodyIfHealthy(() -> regionAllRef.set(
                    RegionScheduler.dispatchPreEntityWork(self)));
            CompletableFuture<Void> regionAll = java.util.Objects.requireNonNull(
                    regionAllRef.get(), "region dispatch did not publish its barrier");
            rsLease.joinGlobalPreEntityWork(regionAll);
            // Ordinary region producers are now quiescent. In async mode islands
            // chain ahead of Main and keep publishing: Main services the islands
            // that are idle now and leaves the rest queued for its next barrier
            // pump instead of parking behind a unit that ends anyway.
            RegionScheduler.drainReadyMainSyncTicks();
            // Older accepted Main bodies have settled before this finite
            // Vanilla snapshot; island coordinators consume their own cuts.
            rsLease.tickGlobalEntitiesInVanillaOrder(consumer);
            // Cross-region effects the workers deferred (writes / neighbour updates that
            // left their claimed region) — in sync mode every region is quiescent
            // here, so the replay on main completes boundary-crossing redstone within
            // this tick, single-threaded and safe (CrossRegionGuard). In async mode
            // only the global timeline's queue is drained here; island queues are
            // replayed by their unit coordinators or, at a topology rebuild, by
            // RegionizedServer#replayIslandOpsUnderQuiesce while Main holds all claims.
            var rsDefer = RegionScheduler.forLevel(self);
            if (rsDefer != null) {
                // A2 async islands: island-domain deferrals were already replayed
                // inside each unit (coordinator, post-barrier); this drains only
                // the GLOBAL timeline's queue — identical to pre-A2 in sync mode.
                RegionScheduler.runSuccessBodyIfHealthy(rsDefer::drainDeferredCrossRegion);
                // A8: same-tick completion window for routed commands — units
                // that reached their command quickly get their result THIS
                // tick (bounded fence attempt; head batch next tick is the
                // fallback), so a routed repeating block costs ~1ms of unit
                // time instead of a whole tick.
                if (rsDefer.asyncActive
                        && com.axalotl.fabrolia.common.regions.IslandCommands.hasRoutedPending()) {
                    RegionScheduler.runSuccessBodyIfHealthy(
                            () -> com.axalotl.fabrolia.common.regions.IslandCommands
                                    .drainRoutedBatch());
                }
            }
            // Tail entries queued just before the last region task completed.
            // Main holds no claim and the global lane is done. MAIN_SYNC work of
            // busy islands does not wait here: it raises a service request and is
            // served at the next safe point (post-tick boundary, level head).
            // Only overdue tracker publications may wait, bounded by the island's
            // running unit; the rest waits for the next pump.
            RegionScheduler.drainOverdueMainSyncTicks();
            RegionScheduler.drainOverdueMainTracking();
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> ParallelProcessor.onEntityTickBatchEnd(batchStart));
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
                        () -> ParallelProcessor.onEntityTickBatchEnd(batchStart));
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
                () -> ParallelProcessor.onEntityTickBatchEnd(batchStart));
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

    /**
     * A2 increment 3 — with async islands live, the block-event slot processes
     * only GLOBAL-domain events here; island-owned events are stashed (in
     * queue order, under the same lock) and executed by their island's unit
     * coordinator before its entity phase — vanilla's island-relative order.
     * Async off: vanilla body (with the lock redirects below) runs unchanged.
     */
    @WrapMethod(method = "runBlockEvents")
    private void fabrolia$islandBlockEvents(Operation<Void> original) {
        if (!com.axalotl.fabrolia.common.regions.IslandBlockEvents
                .runPartitioned(this.getLevel())) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> original.call());
        }
    }

    /**
     * SavedData encode quiesce (2026-08-13, island raid ticks): vanilla's
     * save path runs {@code saveLevelData} (SavedDataStorage encode of Raids
     * & co) BEFORE {@code chunkSource.save} — i.e. before the
     * ServerChunkCacheMixin quiesce. With island-dispatched raid ticks a
     * worker may be mutating {@code Raid} state exactly while the encode
     * reads it. Quiesce this level's islands around the WHOLE save; the
     * nested chunk-save quiesce then no-ops through mainHoldsAllClaims.
     * No-op when async is off (claims always free).
     */
    @WrapMethod(method = "save")
    private void fabrolia$quiesceIslandsForLevelSave(net.minecraft.util.ProgressListener listener,
                                                     boolean flush, boolean skipSave,
                                                     Operation<Void> original) {
        if (IslandMainCall.inIslandTick()) {
            IslandMainCall.run("a save",
                    () -> this.fabrolia$quiesceIslandsForLevelSave(listener, flush, skipSave, original));
            return;
        }
        net.minecraft.server.level.ServerLevel selfLevel = (net.minecraft.server.level.ServerLevel) (Object) this;
        if (com.axalotl.fabrolia.common.regions.ForeignThreadHandoff.isForeign(selfLevel.getServer())) {
            // A mod's own thread: the level quiesce and its routed-batch pump are the server thread's.
            com.axalotl.fabrolia.common.regions.ForeignThreadHandoff.runOnMain(selfLevel.getServer(),
                    "ServerLevel.save", () -> selfLevel.save(listener, flush, skipSave));
            return;
        }
        // A save listener of another mod may throw: /save-all reports that as a failed command.
        com.axalotl.fabrolia.common.regions.VanillaOutcome<Void> outcome =
                new com.axalotl.fabrolia.common.regions.VanillaOutcome<>();
        com.axalotl.fabrolia.common.regions.RegionizedServer rsq =
                com.axalotl.fabrolia.common.regions.RegionScheduler.forLevel(this.getLevel());
        if (rsq == null || !rsq.asyncActive
                || rsq.currentThreadHoldsAllClaims()) {
            // This is still the real vanilla save body. Another level may own
            // the live worker generation even when this level has no claims to
            // take, so bypassing the quiesce must not bypass W-vs-body entry.
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                com.axalotl.fabrolia.common.regions.RegionTickingAccess chunkMap =
                        (com.axalotl.fabrolia.common.regions.RegionTickingAccess)
                                (Object) this.chunkSource.chunkMap;
                chunkMap.fabrolia$flushDeferredOwnerUnloads();
                if (!skipSave) com.axalotl.fabrolia.common.regions.EndArrivalSavedData
                        .beforeLevelSave(this.getLevel());
                outcome.run(() -> original.call(listener, flush, skipSave));
                chunkMap.fabrolia$flushDeferredOwnerUnloads();
            });
            outcome.get();
            return;
        }
        boolean took = rsq.quiesceAllIslands();
        Throwable failure = null;
        try {
            // Claims cover both accepted unload continuations and the vanilla
            // level save. Flush before the save, then close work whose save
            // futures became ready inside the successful vanilla body.
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                com.axalotl.fabrolia.common.regions.RegionTickingAccess chunkMap =
                        (com.axalotl.fabrolia.common.regions.RegionTickingAccess)
                                (Object) this.chunkSource.chunkMap;
                chunkMap.fabrolia$flushDeferredOwnerUnloads();
                if (!skipSave) com.axalotl.fabrolia.common.regions.EndArrivalSavedData
                        .beforeLevelSave(this.getLevel());
                outcome.run(() -> original.call(listener, flush, skipSave));
                chunkMap.fabrolia$flushDeferredOwnerUnloads();
            });
        } catch (Throwable primary) {
            // Select the exact generation W before mandatory claim release.
            // Cleanup may add diagnostics, but can never replace this winner.
            failure = RegionScheduler.publishFatalAndSelectWinner(primary);
        }
        if (took) {
            failure = rsq.releaseAllIslands(failure);
        }
        if (failure == null) {
            try {
                // Claim release is cleanup, not permission to report success.
                // A peer W selected during it forbids the normal return.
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

    // Native and island drains share one admitted-identity set. A queue
    // transfer retains identity; only one-event dequeue releases it. Callback
    // bodies run outside the short queue lock, preserving vanilla recursion.
    @Redirect(method = "blockEvent", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ObjectLinkedOpenHashSet;add(Ljava/lang/Object;)Z", remap = false))
    private boolean overwriteQueueAdd(ObjectLinkedOpenHashSet<BlockEventData> set, Object object) {
        return com.axalotl.fabrolia.common.regions.IslandBlockEvents.enqueue(
                this.getLevel(), (BlockEventData) object);
    }

    @Redirect(method = "clearBlockEvents", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ObjectLinkedOpenHashSet;removeIf(Ljava/util/function/Predicate;)Z", remap = false))
    private boolean overwriteQueueRemoveIf(ObjectLinkedOpenHashSet<BlockEventData> set, Predicate<BlockEventData> filter) {
        return com.axalotl.fabrolia.common.regions.IslandBlockEvents.clearBlockEvents(
                this.getLevel(), filter);
    }

    @Redirect(method = "runBlockEvents", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ObjectLinkedOpenHashSet;isEmpty()Z", remap = false))
    private boolean overwriteEmptyCheck(ObjectLinkedOpenHashSet<BlockEventData> set) {
        synchronized (fabrolia$blockEventLock) {
            return set.isEmpty();
        }
    }

    @Redirect(method = "runBlockEvents", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ObjectLinkedOpenHashSet;removeFirst()Ljava/lang/Object;", remap = false))
    private Object overwriteQueueRemoveFirst(ObjectLinkedOpenHashSet<BlockEventData> set) {
        return com.axalotl.fabrolia.common.regions.IslandBlockEvents.pollShared(this.getLevel());
    }

    @Redirect(method = "runBlockEvents", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ObjectLinkedOpenHashSet;addAll(Ljava/util/Collection;)Z", remap = false))
    private boolean overwriteQueueAddAll(ObjectLinkedOpenHashSet<BlockEventData> set, Collection<? extends BlockEventData> c) {
        return com.axalotl.fabrolia.common.regions.IslandBlockEvents.requeueShared(
                this.getLevel(), c);
    }

    @Redirect(method = "sendBlockUpdated", at = @At(value = "FIELD", target = "Lnet/minecraft/server/level/ServerLevel;isUpdatingNavigations:Z", opcode = Opcodes.PUTFIELD))
    private void skipSendBlockUpdatedCheck(ServerLevel instance, boolean value) {
    }

    /**
     * Task #32 — the vanilla navigatingMobs scan calls the synchronized
     * {@code shouldRecomputePath}: a BLOCKING monitor entry on a nav whose
     * owner worker may be parked in the getGroundY→getChunk main bridge while
     * holding it (with Lithium this loop iterates Lithium's internal set —
     * empty under our LithiumServerLevel overrides — but without Lithium it
     * is the live scan). Route through the monitor-free snapshot check
     * instead; identical decision logic, stale-tolerant by design.
     */
    @Redirect(method = "sendBlockUpdated", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/navigation/PathNavigation;shouldRecomputePath(Lnet/minecraft/core/BlockPos;)Z"))
    private boolean fabrolia$monitorFreeScan(net.minecraft.world.entity.ai.navigation.PathNavigation nav,
                                             net.minecraft.core.BlockPos pos) {
        if (nav instanceof com.axalotl.fabrolia.common.parallelised.utils.FabroliaSafeNavigation safe) {
            Mob m = safe.fabrolia$navMob();
            if (m == null || m.isRemoved()) return false; // leaked entry (task #24)
            return safe.fabrolia$shouldRecomputePathSafe(pos);
        }
        return nav.shouldRecomputePath(pos);
    }

    /**
     * Task #32 (the 2026-07-28 production watchdog deadlock) — vanilla runs
     * {@code recomputePath()} (full pathfinding, synchronized) on whatever
     * thread changed the block. Cross-owner that was BOTH the deadlock edge
     * (main parked on a nav monitor held by a worker that was itself parked
     * on main's chunk service) and an ownership violation. NavRecompute runs
     * it inline only in the mob's own execution context and defers to the
     * owner island's lane otherwise.
     */
    @Redirect(method = "sendBlockUpdated", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/navigation/PathNavigation;recomputePath()V"))
    private void fabrolia$ownerRoutedRecompute(net.minecraft.world.entity.ai.navigation.PathNavigation nav) {
        com.axalotl.fabrolia.common.regions.NavRecompute.recomputeOwnerSafe(this.getLevel(), nav);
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
            // A mod's explosion at a linked block or player, or a very large one.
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
            com.axalotl.fabrolia.common.regions.VanillaOutcome<Void> outcome =
                    new com.axalotl.fabrolia.common.regions.VanillaOutcome<>();
            Throwable failure = null;
            try {
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    // Only an admitted, successfully entered optional batch owns cleanup.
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
                // Select the exact vanilla/Fabric W before making the suppression
                // cleanup visible. A cleanup Throwable must never replace it.
                failure = RegionScheduler.publishFatalAndSelectWinner(bodyFailure);
            }

            // Balance only this entered batch; nested/overlapping explosions
            // retain their own suppression. Cleanup never dispatches navigation.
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
                    // Recomputing paths mutates simulation state; it is a success
                    // tail, not resource cleanup. Give it a fresh global W cut.
                    RegionScheduler.runSuccessBodyIfHealthy(
                            navigationState::fabrolia$drainNavigationBatch);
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
