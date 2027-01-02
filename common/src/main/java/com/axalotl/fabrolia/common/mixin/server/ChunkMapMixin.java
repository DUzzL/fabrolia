package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.api.fastutil.Int2ObjectConcurrentHashMap;
import com.axalotl.fabrolia.api.utils.ConcurrentList;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.IslandChunks;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandEntityTracking;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.IslandUnitAdmission;
import com.axalotl.fabrolia.common.regions.LevelAccess;
import com.axalotl.fabrolia.common.regions.NewlyTickingChunks;
import com.axalotl.fabrolia.common.regions.OwedLight;
import com.axalotl.fabrolia.common.regions.PlayerMoveLockPolicy;
import com.axalotl.fabrolia.common.regions.PlayerMoveReadSnapshot;
import com.axalotl.fabrolia.common.regions.RegionGrid;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionTickingAccess;
import com.axalotl.fabrolia.common.regions.RegionTickingTrackerBind;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.StopAfterFailure;
import com.axalotl.fabrolia.common.regions.TrackedEntityMapAccess;
import com.axalotl.fabrolia.common.regions.VanillaOutcome;
import com.axalotl.fabrolia.common.utils.EagerSaveChunkSet;
import com.axalotl.fabrolia.common.utils.VisibleChunkReadSnapshot;
import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.datafixers.DataFixer;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.PlayerMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.SimulationChunkTracker;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.ObjLongConsumer;

@Mixin(value = ChunkMap.class, priority = 1500)
public abstract class ChunkMapMixin extends SimpleRegionStorage implements ChunkHolder.PlayerProvider,
        RegionTickingAccess, LevelAccess, TrackedEntityMapAccess, NewlyTickingChunks.Access, IslandChunks.Visibility {

    @Unique private volatile long fabrolia$visibleRevision;

    @Override
    public long fabrolia$visibleRevision() {
        return this.fabrolia$visibleRevision;
    }

    @Unique
    private NewlyTickingChunks fabrolia$newlyTicking;

    @Override
    public NewlyTickingChunks fabrolia$newlyTickingChunks() {
        return this.fabrolia$newlyTicking;
    }

    @Override
    public ServerLevel fabrolia$level() {
        return this.level;
    }

    /** Authoritative full-status seam on Main for every promote and demote (including ticket-only unloads). */
    @Inject(method = "onFullChunkStatusChange", at = @At("HEAD"))
    private void fabrolia$fullStatusSeam(ChunkPos pos, FullChunkStatus status, CallbackInfo ci) {
        RegionScheduler.onChunkFullChange(this.level, pos.pack(), status.isOrAfter(FullChunkStatus.FULL), null);
    }

    /**
     * Owner-safe opportunistic incremental chunk save. Yields whenever the owning island is
     * busy or has a queued unit (checked on both sides of the claim CAS so idle saves cannot
     * starve units). Under an all-claims quiesce window Main already owns every island.
     */
    @WrapMethod(method = "saveChunkIfNeeded")
    private boolean fabrolia$ownerSafeIncrementalSave(ChunkHolder holder, long now, Operation<Boolean> original) {
        if (!fabrolia$saveMayBeDue(holder, now)) {
            return false;
        }
        RegionizedServer rs = RegionScheduler.forLevel(this.level);
        if (rs == null || !rs.asyncActive || rs.currentThreadHoldsAllClaims()) {
            return fabrolia$runIncrementalSaveBody(holder, now, original);
        }
        IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(holder.getPos().pack());
        if (owner == null) {
            return fabrolia$runIncrementalSaveBody(holder, now, original);
        }
        if (!IslandUnitAdmission.opportunisticSaveMayClaim(owner.submitQueued.get())) {
            return false;
        }
        if (!owner.tryClaimToSave()) {
            return false;
        }
        // Submission may publish between the pre-check and CAS; back out before noteClaim.
        if (!IslandUnitAdmission.opportunisticSaveMayClaim(owner.submitQueued.get())) {
            owner.releaseClaim();
            return false;
        }
        boolean saved = false;
        Throwable failure = null;
        try {
            owner.noteClaim("incrSave");
            IslandCommands.noteMainHeld(owner, true);
            saved = fabrolia$runIncrementalSaveBody(holder, now, original);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        IslandCommands.noteMainHeld(owner, false);
        try {
            owner.clearClaim();
        } catch (Throwable cleanup) {
            failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup));
        }
        try {
            owner.releaseClaim();
        } catch (Throwable cleanup) {
            failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup));
        }
        if (failure == null) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) {
            IslandCommands.publishAndPropagate(failure);
        }
        return saved;
    }

    /**
     * Vanilla's side-effect-free refusals before claiming an island, avoiding claim churn for
     * chunks still in the 10 s save cooldown (e.g. during C2ME's idle autosave scan).
     */
    @Unique
    private boolean fabrolia$saveMayBeDue(ChunkHolder holder, long now) {
        if (!holder.wasAccessibleSinceLastSave() || !holder.isReadyForSaving()) return false;
        ChunkAccess chunk = holder.getLatestChunk();
        if (!(chunk instanceof ImposterProtoChunk) && !(chunk instanceof LevelChunk)) {
            return false;
        }
        return chunk.isUnsaved() && now >= this.nextChunkSaveTime.getOrDefault(chunk.getPos().pack(), -1L);
    }

    @Unique
    private static boolean fabrolia$runIncrementalSaveBody(
            ChunkHolder holder, long now, Operation<Boolean> original) {
        try {
            return RegionScheduler.callSuccessBooleanIfHealthy(() -> original.call(holder, now));
        } catch (Throwable failure) {
            IslandCommands.publishAndPropagate(failure);
            return false;
        }
    }

    /**
     * Fences chunk unload continuations under the execution-time owner claim so an island tick
     * cannot overlap saving sections/block-entities and detaching the chunk. First arrival inside
     * {@code processUnloads} defers once (a claim spin there could mutate the iterated queue);
     * the next {@code processUnloads} HEAD runs it before creating any iterator.
     */
    @WrapOperation(
            method = "scheduleUnload",
            at = @At(value = "INVOKE",
                    target = "Ljava/util/concurrent/CompletableFuture;"
                            + "thenRunAsync(Ljava/lang/Runnable;"
                            + "Ljava/util/concurrent/Executor;)"
                            + "Ljava/util/concurrent/CompletableFuture;"),
            require = 1,
            allow = 1)
    private CompletableFuture<Void> fabrolia$fenceChunkUnloadContinuation(
            CompletableFuture<?> saveSyncFuture, Runnable body, Executor executor,
            Operation<CompletableFuture<Void>> original,
            long chunkPos, ChunkHolder holder) {
        FabroliaOwnerSafeUnloadTask task = new FabroliaOwnerSafeUnloadTask(
                this.level, chunkPos, holder, this.pendingUnloads,
                this.fabrolia$deferredOwnerUnloads, this.fabrolia$unloading, body);
        try {
            CompletableFuture<Void> dispatched = original.call(saveSyncFuture, task, executor);
            return dispatched.thenCompose(ignored -> task.completion());
        } catch (Throwable thrown) {
            Throwable winner = RegionScheduler.publishFatalAndSelectWinner(thrown);
            task.failBeforeDispatch(winner);
            FailStops.<RuntimeException>rethrow(winner);
            return CompletableFuture.failedFuture(winner);
        }
    }

    /** Runs deferred unloads before {@code processUnloads} creates any queue iterator; outranks {@code haveTime},
     *  since a postponed one could strand a vanilla future or the shutdown save. */
    @Inject(method = "processUnloads", at = @At("HEAD"), require = 1)
    private void fabrolia$drainOwnerSafeUnloadsAtProcessHead(BooleanSupplier haveTime, CallbackInfo ci) {
        fabrolia$drainDeferredOwnerUnloads(false);
    }

    /** Deliver owed island light updates before waiting for light ahead of sending chunks to players. */
    @Inject(method = "waitForLightBeforeSending", at = @At("HEAD"))
    private void fabrolia$tellOfTheLightFirst(ChunkPos center, int chunkRadius, CallbackInfo ci) {
        ChunkPos.rangeClosed(center, chunkRadius + 1).forEach(pos ->
                OwedLight.tellOfChunk(this.level, pos.pack()));
    }

    /** Keep shutdown/idle drains alive until every accepted unload body ran. */
    @Inject(method = "hasWork", at = @At("RETURN"), cancellable = true, require = 1)
    private void fabrolia$includeDeferredOwnerUnloads(CallbackInfoReturnable<Boolean> cir) {
        ConcurrentLinkedQueue<FabroliaOwnerSafeUnloadTask> deferred = this.fabrolia$deferredOwnerUnloads;
        if (!cir.getReturnValue() && deferred != null && !deferred.isEmpty()) {
            cir.setReturnValue(true);
        }
        if (cir.getReturnValue() && StopAfterFailure.active() && !StopAfterFailure.stillUnloads(
                this, this.visibleChunkMap.size() + this.pendingUnloads.size(), System.nanoTime())) {
            cir.setReturnValue(false);
        }
    }

    @Override
    public void fabrolia$flushDeferredOwnerUnloads() {
        fabrolia$drainDeferredOwnerUnloads(true);
    }

    /** @param levelSave holds all claims and drains even if re-entered mid-claim-wait */
    @Unique
    private void fabrolia$drainDeferredOwnerUnloads(boolean levelSave) {
        ConcurrentLinkedQueue<FabroliaOwnerSafeUnloadTask> deferred = this.fabrolia$deferredOwnerUnloads;
        boolean draining = fabrolia$drainingOwnerUnloads;
        if (deferred == null || draining && !levelSave) return;
        fabrolia$drainingOwnerUnloads = true;
        try {
            FabroliaOwnerSafeUnloadTask.runDue(deferred);
        } finally {
            fabrolia$drainingOwnerUnloads = draining;
        }
        if (levelSave && !deferred.isEmpty()) {
            throw new IllegalStateException("level save retained accepted deferred chunk-unload work");
        }
    }

    @Unique
    static final class FabroliaOwnerSafeUnloadTask implements Runnable {
        private final ServerLevel level;
        private final long chunkPos;
        private final ChunkHolder holder;
        private final Long2ObjectLinkedOpenHashMap<ChunkHolder> pendingUnloads;
        private final ConcurrentLinkedQueue<FabroliaOwnerSafeUnloadTask> deferred;
        private final ConcurrentHashMap<Long, FabroliaOwnerSafeUnloadTask> unloading;
        private final Runnable body;
        private final CompletableFuture<Void> completion = new CompletableFuture<>();
        private CompletableFuture<?> light;
        private boolean bodyBegan;

        FabroliaOwnerSafeUnloadTask(
                ServerLevel level,
                long chunkPos,
                ChunkHolder holder,
                Long2ObjectLinkedOpenHashMap<ChunkHolder> pendingUnloads,
                ConcurrentLinkedQueue<FabroliaOwnerSafeUnloadTask> deferred,
                ConcurrentHashMap<Long, FabroliaOwnerSafeUnloadTask> unloading,
                Runnable body) {
            this.level = Objects.requireNonNull(level, "level");
            this.chunkPos = chunkPos;
            this.holder = Objects.requireNonNull(holder, "holder");
            this.pendingUnloads = Objects.requireNonNull(pendingUnloads, "pendingUnloads");
            this.deferred = Objects.requireNonNull(deferred, "deferred");
            this.unloading = Objects.requireNonNull(unloading, "unloading");
            this.body = Objects.requireNonNull(body, "body");
            // A holder can return and leave again after its first unload consumed the light notice.
            var previous = unloading.put(chunkPos, this);
            if (previous != null && previous.holder == holder) light = previous.light;
            completion.whenComplete((over, failure) -> {
                if (!bodyBegan && light != null && !light.isDone() && unloading.get(chunkPos) == this) {
                    light.whenComplete((lit, error) -> unloading.remove(chunkPos, this));
                } else {
                    unloading.remove(chunkPos, this);
                }
            });
        }

        /** Keeps each task in the queue until finished so a nested level save or post-failure save finds it. */
        static void runDue(ConcurrentLinkedQueue<FabroliaOwnerSafeUnloadTask> deferred) {
            // Counted at entry: a claim wait may append work, which runs in the next pass.
            for (int due = deferred.size(); due > 0; due--) {
                FabroliaOwnerSafeUnloadTask task = deferred.peek();
                if (task == null) return;
                task.execute(true);
                deferred.remove(task);
            }
        }

        CompletableFuture<Void> completion() {
            return completion;
        }

        void failBeforeDispatch(Throwable failure) {
            completion.completeExceptionally(Objects.requireNonNull(failure, "failure"));
        }

        @Override
        public void run() {
            execute(false);
        }

        private void execute(boolean topLevel) {
            // Already run by a level save, or re-entered while a mod's unload listener saves the level.
            if (completion.isDone() || bodyBegan) return;
            VanillaOutcome<Void> outcome = new VanillaOutcome<>();
            try {
                MinecraftServer server = level.getServer();
                if (server == null || !server.isSameThread()) {
                    throw new IllegalStateException("chunk unload continuation entered off physical Main");
                }
                // Recheck before claiming so a stale task cannot fence or consume a replacement holder. A chunk that
                // came back and left again has a newer task for the same holder.
                if (pendingUnloads.get(chunkPos) != holder || unloading.get(chunkPos) != this) {
                    complete(outcome);
                    return;
                }

                RegionizedServer runtime = RegionScheduler.forLevel(level);
                if (runtime == null || !runtime.asyncActive || runtime.currentThreadHoldsAllClaims()) {
                    runBody(outcome);
                    complete(outcome);
                    return;
                }
                if (light != null && !light.isDone()) {
                    comeAgain();
                    return;
                }
                IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(chunkPos);
                if (owner == null || owner.retired || IslandCommands.mainHolds(owner)) {
                    // Null owner is only published from Main's all-claims rebuild window.
                    if (waitsForItsLight()) return;
                    runBody(outcome);
                    complete(outcome);
                    return;
                }
                if (!topLevel) {
                    comeAgain();
                    return;
                }
                if (runWithOwnerClaim(owner, outcome)) complete(outcome);
            } catch (Throwable thrown) {
                Throwable winner = RegionScheduler.publishFatalAndSelectWinner(thrown);
                // Keep unstarted task queued so post-failure save still finds it.
                if (bodyBegan) completion.completeExceptionally(winner);
                else if (!deferred.contains(this)) deferred.add(this);
                FailStops.<RuntimeException>rethrow(winner);
            }
        }

        private void runBody(VanillaOutcome<Void> outcome) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                bodyBegan = true;
                outcome.run(body);
            });
        }

        private void comeAgain() {
            RegionScheduler.commitSuccessIfHealthy(() -> deferred.add(this));
        }

        /** Flush owed light and wait for the light engine before unloading, or the chunk is saved with its old light;
         *  skipped under all-claims level saves, as in vanilla. */
        private boolean waitsForItsLight() {
            if (!OwedLight.tellOfUnloading(level, chunkPos)) return false;
            light = level.getChunkSource().getLightEngine()
                    .waitForPendingTasks(ChunkPos.getX(chunkPos), ChunkPos.getZ(chunkPos));
            comeAgain();
            return true;
        }

        private boolean runWithOwnerClaim(IslandRegistry.PIsland owner, VanillaOutcome<Void> outcome) {
            boolean release = false;
            boolean ran = false;
            Throwable failure = null;
            try {
                release = IslandCommands.mainClaimScoped(owner);
                if (!completion.isDone() && !waitsForItsLight()) {
                    runBody(outcome);
                    ran = true;
                }
            } catch (Throwable bodyFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(bodyFailure);
            } finally {
                if (release) {
                    try {
                        IslandCommands.mainRelease(owner);
                    } catch (Throwable cleanupFailure) {
                        failure = RegionScheduler.publishFatalAndSelectWinner(
                                FailStops.mergeFailure(failure, cleanupFailure));
                    }
                }
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }
            return ran;
        }

        /** Ends vanilla's continuation; an exception in the unload body fails the future; vanilla logs and goes on. */
        private void complete(VanillaOutcome<Void> outcome) {
            RegionScheduler.commitSuccessIfHealthy(() -> {
                Exception failure = outcome.failure();
                if (!(failure == null ? completion.complete(null) : completion.completeExceptionally(failure))) {
                    throw new IllegalStateException("chunk unload continuation completed more than once");
                }
            });
        }
    }

    @Unique
    private ConcurrentLinkedQueue<FabroliaOwnerSafeUnloadTask> fabrolia$deferredOwnerUnloads;
    @Unique
    private boolean fabrolia$drainingOwnerUnloads;
    @Unique
    private ConcurrentHashMap<Long, FabroliaOwnerSafeUnloadTask> fabrolia$unloading;

    @Override
    public ChunkHolder fabrolia$unloading(long chunkKey) {
        FabroliaOwnerSafeUnloadTask task = this.fabrolia$unloading.get(chunkKey);
        return task == null ? null : task.holder;
    }

    @Override
    public Iterable<ChunkHolder> fabrolia$visibleHolders() {
        return this.visibleChunkMap.values();
    }

    /** Visits non-ignored PlayerMap members with their last section's chunk key; uses only PlayerMap's snapshot (safe
     *  off-Main). */
    @Override
    public void fabrolia$forEachSpawnCountedPlayer(ObjLongConsumer<ServerPlayer> action) {
        for (ServerPlayer player : this.playerMap.getAllPlayers()) {
            if (this.playerMap.ignored(player)) continue;
            SectionPos section = player.getLastSectionPos();
            action.accept(player, ChunkPos.pack(section.x(), section.z()));
        }
    }

    @Shadow
    protected abstract boolean playerIsCloseEnoughForSpawning(ServerPlayer player, ChunkPos pos);

    @Override
    public boolean fabrolia$playerCloseEnoughForSpawning(ServerPlayer player, ChunkPos pos) {
        return this.playerIsCloseEnoughForSpawning(player, pos);
    }

    @Shadow @Final ServerLevel level;

    @Shadow @Final @Mutable private Int2ObjectMap<ChunkMap.TrackedEntity> entityMap;

    @Shadow @Final private PlayerMap playerMap;

    @Override
    public Collection<ChunkMap.TrackedEntity> fabrolia$trackedEntities() {
        return this.entityMap.values();
    }

    @Override
    public ChunkMap.TrackedEntity fabrolia$trackerOf(Entity entity) {
        return this.entityMap.get(entity.getId());
    }

    @Shadow
    protected abstract boolean skipPlayer(ServerPlayer player);

    @Shadow
    protected abstract int getPlayerViewDistance(ServerPlayer player);

    @Shadow
    protected abstract void updateChunkTracking(ServerPlayer player);

    @Shadow @Final @Mutable private List<ChunkGenerationTask> pendingGenerationTasks;

    @Shadow
    private volatile Long2ObjectLinkedOpenHashMap<ChunkHolder> visibleChunkMap;

    /** Monitor-free read copy of {@code visibleChunkMap}, published after {@code <init>} and promoteChunkMap(). */
    @Unique
    private volatile VisibleChunkReadSnapshot<ChunkHolder> fabrolia$visibleRead;

    /** True when another mod (e.g. C2ME chunk system) replaces holder lookup and leaves visibleChunkMap empty. */
    @Unique
    private boolean fabrolia$holderMapReplaced;

    /** True when VMP replaces player chunk watching and empties updateChunkTracking. */
    @Unique
    private boolean fabrolia$vmpChunkWatching;

    @Unique
    private static boolean fabrolia$implementsInterface(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Class<?> implemented : c.getInterfaces()) {
                if (name.equals(implemented.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    @Shadow @Final private Long2ObjectLinkedOpenHashMap<ChunkHolder> pendingUnloads;

    @Mutable @Shadow @Final private LongSet chunksToEagerlySave;

    @Shadow @Final private Long2LongMap nextChunkSaveTime;

    public ChunkMapMixin(RegionStorageInfo info, Path folder, DataFixer fixerUpper, boolean sync, DataFixTypes dataFixType) {
        super(info, folder, fixerUpper, sync, dataFixType);
    }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void replaceConVars(CallbackInfo ci) {
        fabrolia$newlyTicking = new com.axalotl.fabrolia.common.regions.NewlyTickingChunks(this.level);
        entityMap = Int2ObjectConcurrentHashMap.withSharedSnapshots(RegionWorkerThread::prepareTrackerPages);
        pendingGenerationTasks = new ConcurrentList<>();
        fabrolia$deferredOwnerUnloads = new ConcurrentLinkedQueue<>();
        fabrolia$unloading = new ConcurrentHashMap<>();
        fabrolia$holderMapReplaced = fabrolia$implementsInterface(((Object) this).getClass(),
                "com.ishland.c2me.rewrites.chunksystem.common.ducks.IChunkSystemAccess");
        fabrolia$vmpChunkWatching = fabrolia$implementsInterface(((Object) this).getClass(),
                "com.ishland.vmp.common.playerwatching.TACSExtension");
        fabrolia$visibleRead = fabrolia$holderMapReplaced ? null : VisibleChunkReadSnapshot.of(this.visibleChunkMap);
        // Island workers add via markUnsaved while Main iterates in saveChunksEagerly.
        chunksToEagerlySave = new EagerSaveChunkSet();
        SimulationChunkTracker tracker =
                ((DistanceManagerAccessor) ((ChunkMap) (Object) this).getDistanceManager())
                        .fabrolia$simulationChunkTracker();
        if (tracker != null) {
            ((RegionTickingTrackerBind) tracker).fabrolia$setChunkMap((ChunkMap) (Object) this);
        }
    }

    /** Copies the fresh {@code visibleChunkMap} clone before publishing it; vanilla never changes a published one. */
    @WrapOperation(
            method = "promoteChunkMap",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/server/level/ChunkMap;visibleChunkMap:Lit/unimi/dsi/fastutil/longs/Long2ObjectLinkedOpenHashMap;",
                    opcode = Opcodes.PUTFIELD
            ),
            require = 1,
            allow = 1
    )
    private void fabrolia$publishVisibleRead(
            ChunkMap instance,
            Long2ObjectLinkedOpenHashMap<ChunkHolder> nextVisible,
            Operation<Void> original) {
        VisibleChunkReadSnapshot<ChunkHolder> read =
                this.fabrolia$holderMapReplaced ? null : VisibleChunkReadSnapshot.of(nextVisible);
        if (!this.fabrolia$holderMapReplaced) this.fabrolia$visibleRevision++;
        original.call(instance, nextVisible);
        this.fabrolia$visibleRead = read;
        if (!this.fabrolia$holderMapReplaced) this.fabrolia$visibleRevision++;
    }

    /** Monitor-free holder lookup; falls back to vanilla if the snapshot lags or another mod owns the map. */
    @WrapMethod(method = "getVisibleChunkIfPresent")
    private ChunkHolder fabrolia$lockFreeVisibleChunk(long pos, Operation<ChunkHolder> original) {
        VisibleChunkReadSnapshot<ChunkHolder> read = this.fabrolia$visibleRead;
        if (read != null && read.covers(this.visibleChunkMap)) {
            return read.get(pos);
        }
        return original.call(pos);
    }

    // addEntity/removeEntity stay unlocked: entityMap and seenBy are concurrent, each TrackedEntity has its own
    // monitor, and VMP NET uses fabrolia$lock. releaseGeneration also stays unlocked to avoid a holder -> ChunkMap
    // lock edge.

    /** Vanilla has paired a new entity when {@code addEntity} returns. */
    @Inject(method = "addEntity", at = @At("TAIL"))
    private void fabrolia$pairNewEntity(Entity entity, CallbackInfo ci) {
        if (!(entity instanceof ServerPlayer)) {
            IslandEntityTracking.pairAtOnce(entity);
        }
    }

    /**
     * Takes the ChunkMap monitor only when a player crosses a section or changes ignored/skip
     * status (writing PlayerMap/tickets/VMP area membership). Unchanged movement heartbeats
     * run monitor-free with a pinned snapshot of those four reads to prevent TOCTOU escalation.
     */
    @WrapMethod(method = "move")
    private void fabrolia$syncPlayerMove(ServerPlayer player, Operation<Void> original) {
        SectionPos lastSection = player.getLastSectionPos();
        SectionPos currentSection = SectionPos.of(player);
        boolean ignored = this.playerMap.ignored(player);
        boolean skip = this.skipPlayer(player);
        boolean transition = PlayerMoveLockPolicy.requiresGlobalTransaction(
                lastSection.asLong(), currentSection.asLong(), ignored, skip);
        if (!transition) {
            // Replay the admitted tuple after vanilla's tracking prefix to avoid TOCTOU writes.
            PlayerMoveReadSnapshot.pushStable(lastSection, currentSection, ignored, skip);
            try {
                original.call(player);
            } finally {
                PlayerMoveReadSnapshot.pop();
            }
            return;
        }
        synchronized (this) {
            // Mask any outer fast-path snapshot during a re-entrant transition move.
            PlayerMoveReadSnapshot.pushLive();
            try {
                original.call(player);
            } finally {
                PlayerMoveReadSnapshot.pop();
            }
        }
    }

    /**
     * Prevents Main's periodic view reconciliation from reading mid-move player state. Tries
     * the owner before taking ChunkMap; a busy island reconciles in its own unit slot.
     * Both call sites share one wrap with require = 0 because VMP overwrites tick() without it.
     */
    @WrapOperation(
            method = {"tick()V", "setServerViewDistance"},
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;updateChunkTracking(Lnet/minecraft/server/level/ServerPlayer;)V"),
            require = 0)
    private void fabrolia$ownerSafePeriodicView(
            ChunkMap map, ServerPlayer player, Operation<Void> original) {
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(this.level.getServer())) {
            original.call(map, player);
            return;
        }
        // A chunk watch listener of another mod may throw: login and /tp outlive it in vanilla.
        var outcome = new VanillaOutcome<Void>();
        RegionScheduler.runSuccessBodyIfHealthy(() ->
                AsyncIslandPlayerTicks.tryRunMainTrackingView(
                        player, () -> outcome.run(() -> original.call(map, player))));
        outcome.get();
    }

    /** Serializes view updates with move/status transitions so Main's tick prefix cannot drop a chunk just re-added by
     *  a move. Direct callers (updatePlayerStatus, move, workers) run without re-claiming the island. */
    @WrapMethod(method = "updateChunkTracking")
    private synchronized void fabrolia$syncTrackingViewUpdate(ServerPlayer player, Operation<Void> original) {
        VanillaOutcome.runIfHealthy(() -> original.call(player));
    }

    @Override
    public void fabrolia$updateIslandChunkTracking(ServerPlayer player) {
        if (this.fabrolia$vmpChunkWatching) return;
        ChunkPos chunkPos = player.chunkPosition();
        int playerViewDistance = this.getPlayerViewDistance(player);
        if (player.getChunkTrackingView() instanceof ChunkTrackingView.Positioned view
                && view.center().equals(chunkPos)
                && view.viewDistance() == playerViewDistance) {
            return;
        }
        synchronized (this) {
            if (!this.playerMap.getAllPlayers().contains(player)) return;
            this.updateChunkTracking(player);
        }
    }

    @WrapMethod(method = "applyChunkTrackingView")
    private synchronized void fabrolia$syncTrackingViewApply(
            ServerPlayer player, ChunkTrackingView view, Operation<Void> original) {
        VanillaOutcome.runIfHealthy(() -> original.call(player, view));
    }

    @ModifyExpressionValue(method = "move",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerPlayer;getLastSectionPos()"
                            + "Lnet/minecraft/core/SectionPos;"),
            require = 1, allow = 1)
    private SectionPos fabrolia$stableMoveLastSection(SectionPos live) {
        return PlayerMoveReadSnapshot.lastSectionOr(live);
    }

    @ModifyExpressionValue(method = "move",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/core/SectionPos;of("
                            + "Lnet/minecraft/world/level/entity/EntityAccess;)"
                            + "Lnet/minecraft/core/SectionPos;"),
            require = 1, allow = 1)
    private SectionPos fabrolia$stableMoveCurrentSection(SectionPos live) {
        return PlayerMoveReadSnapshot.currentSectionOr(live);
    }

    @ModifyExpressionValue(method = "move",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/PlayerMap;ignored("
                            + "Lnet/minecraft/server/level/ServerPlayer;)Z"),
            require = 1, allow = 1)
    private boolean fabrolia$stableMoveIgnored(boolean live) {
        return PlayerMoveReadSnapshot.ignoredOr(live);
    }

    @ModifyExpressionValue(method = "move",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;skipPlayer("
                            + "Lnet/minecraft/server/level/ServerPlayer;)Z"),
            require = 1, allow = 1)
    private boolean fabrolia$stableMoveSkip(boolean live) {
        return PlayerMoveReadSnapshot.skipOr(live);
    }

    /** Serializes multi-structure PlayerMap/VMP membership writes under ChunkMap's monitor. */
    @WrapMethod(method = "updatePlayerStatus")
    private synchronized void fabrolia$syncPlayerMapMembership(
            ServerPlayer player, boolean track, Operation<Void> original) {
        original.call(player, track);
    }

    @WrapMethod(method = "getPlayers")
    private List<ServerPlayer> fabrolia$snapshotBroadcastPlayers(
            ChunkPos pos, boolean boundaryOnly, Operation<List<ServerPlayer>> original) {
        // Never take ChunkMap here: ChunkHolder.broadcastChanges calls this under the holder monitor,
        // while Main's C2ME distance update locks ChunkMap -> holder. Copy so no live view leaks.
        return List.copyOf(original.call(pos, boundaryOnly));
    }

    @WrapMethod(method = "getPlayersCloseForSpawning")
    private List<ServerPlayer> fabrolia$snapshotPlayersCloseForSpawning(
            ChunkPos pos, Operation<List<ServerPlayer>> original) {
        // Same lock-order rule as getPlayers (never lock ChunkMap); skip re-copying Guava ImmutableList.
        List<ServerPlayer> players = original.call(pos);
        return players instanceof ImmutableList<?> ? players : List.copyOf(players);
    }

    /** Drops island-owned spawn candidates from Main's global-lane pass (memoised per grid cell). */
    @WrapOperation(method = "collectSpawningChunks",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap$DistanceManager;getSpawnCandidateChunks()Lit/unimi/dsi/fastutil/longs/LongIterator;"))
    private LongIterator fabrolia$globalLaneSpawnCandidates(
            ChunkMap.DistanceManager instance, Operation<LongIterator> original) {
        LongIterator all = original.call(instance);
        RegionizedServer rs = RegionScheduler.forLevel(this.level);
        if (rs == null || !rs.asyncActive) return all;
        RegionGrid grid = rs.regionizer().grid;
        return new LongIterator() {
            private long memoCell = Long.MIN_VALUE;
            private boolean memoGlobal;
            private boolean ready;
            private long next;

            private boolean advance() {
                while (!ready && all.hasNext()) {
                    long key = all.nextLong();
                    long cell = grid.keyFor(key);
                    if (cell != memoCell) {
                        memoCell = cell;
                        memoGlobal = rs.islandOwnerOfCell(cell) == null;
                    }
                    if (memoGlobal) {
                        next = key;
                        ready = true;
                    }
                }
                return ready;
            }

            @Override
            public boolean hasNext() {
                return advance();
            }

            @Override
            public long nextLong() {
                if (!advance()) throw new NoSuchElementException();
                ready = false;
                return next;
            }
        };
    }
}
