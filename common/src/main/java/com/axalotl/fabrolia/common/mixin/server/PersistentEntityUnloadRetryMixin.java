package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.parallelised.utils.TickingChunksAccess;
import com.axalotl.fabrolia.common.regions.DiskSectionAttachments;
import com.axalotl.fabrolia.common.regions.EntityVisibilityTransitions;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.IslandUnitAdmission;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.entity.Visibility;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongFunction;

/**
 * Restores vanilla's unload-retry contract after C2ME's {@code @Overwrite} drops false
 * {@code processChunkUnload} results (re-adding inline would spin; re-add after the loop).
 * Priority 900 wraps C2ME's default-priority rewrite and is idempotent without C2ME.
 */
@Mixin(value = PersistentEntitySectionManager.class, priority = 900)
public abstract class PersistentEntityUnloadRetryMixin implements TickingChunksAccess, EntityVisibilityTransitions {

    @Shadow @Final @Mutable private LongSet chunksToUnload;
    @Shadow @Final private Long2ObjectMap<Visibility> chunkVisibility;

    @Unique private ThreadLocal<Boolean> fabrolia$insideProcessUnloads;
    @Unique private ThreadLocal<LinkedHashSet<Long>> fabrolia$unloadRetries;
    @Unique private IslandUnitAdmission.EntityUnloadRetryFairness fabrolia$unloadFairness;
    @Unique private FabroliaStatusTransitions fabrolia$statusTransitions;
    @Unique private ThreadLocal<DiskSectionAttachments.Pin> fabrolia$diskPin;

    @Unique private static final LongAdder fabrolia$unloadRetryTotal = new LongAdder();
    @Unique private static final AtomicLong fabrolia$unloadRetryLogNanos = new AtomicLong();
    @Unique private static final long FABROLIA$UNLOAD_STUCK_NANOS = 60_000_000_000L;

    /** First failed attempt per pending retry chunk (guarded by {@code chunksToUnload} monitor). */
    @Unique private IslandUnitAdmission.EntityUnloadRetryAges fabrolia$unloadRetryAges;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$initializeUnloadRetryState(CallbackInfo ci) {
        // Explicit ctor init avoids Mixin dropping invokedynamic ThreadLocal initializers.
        this.fabrolia$insideProcessUnloads = new ThreadLocal<>();
        this.fabrolia$unloadRetries = new ThreadLocal<>();
        this.fabrolia$unloadFairness = new IslandUnitAdmission.EntityUnloadRetryFairness();
        this.fabrolia$statusTransitions = new FabroliaStatusTransitions();
        this.fabrolia$diskPin = new ThreadLocal<>();
        this.fabrolia$unloadRetryAges = new IslandUnitAdmission.EntityUnloadRetryAges();
    }

    @Unique
    private LinkedHashSet<Long> fabrolia$retrySet() {
        LinkedHashSet<Long> retries = fabrolia$unloadRetries.get();
        if (retries == null) {
            retries = new LinkedHashSet<>();
            fabrolia$unloadRetries.set(retries);
        }
        return retries;
    }

    @WrapMethod(method = "processChunkUnload")
    private boolean fabrolia$captureFailedUnload(long chunkPos, Operation<Boolean> original) {
        boolean insidePass = Boolean.TRUE.equals(fabrolia$insideProcessUnloads.get());
        boolean forceQueuedClaim = insidePass
                && fabrolia$unloadFairness.tryGrant(chunkPos, System.nanoTime());
        IslandUnitAdmission.EntityUnloadAttempt attempt =
                IslandUnitAdmission.beginEntityUnloadAttempt(this, chunkPos, forceQueuedClaim);
        try {
            boolean stored;
            try {
                // processUnloads already holds the pass permit; standalone callers open their own.
                // A pending status change for this chunk defers unload so C2ME does not see stale HIDDEN.
                if (insidePass) {
                    stored = !fabrolia$statusTransitions.hasPending(chunkPos) && original.call(chunkPos);
                } else {
                    stored = RegionScheduler.callSuccessBooleanIfHealthy(
                            () -> !fabrolia$statusTransitions.hasPending(chunkPos) && original.call(chunkPos));
                }
            } catch (Throwable bodyFailure) {
                Throwable winner = RegionScheduler.publishFatalAndSelectWinner(bodyFailure);
                FailStops.<RuntimeException>rethrow(winner);
                return false;
            }
            if (insidePass) {
                boolean ownershipYielded = IslandUnitAdmission.entityUnloadOwnershipYielded(attempt);
                fabrolia$unloadFairness.recordResult(chunkPos, ownershipYielded, System.nanoTime());
                if (!stored) fabrolia$retrySet().add(chunkPos);
            }
            return stored;
        } finally {
            IslandUnitAdmission.endEntityUnloadAttempt(attempt);
        }
    }

    /**
     * Visibility and tracking callbacks form one owner transaction: a section must not turn HIDDEN while a
     * mover can still cross into another section of the chunk. Defer when the chunk owner is
     * busy so notifications arriving under ChunkMap's monitor never wait on a worker claim.
     */
    @WrapMethod(method = "updateChunkStatus(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/entity/Visibility;)V")
    private void fabrolia$serializeUnloadStatusMutation(ChunkPos pos, Visibility visibility, Operation<Void> original) {
        var runtime = RegionScheduler.forEntityManager(this);
        RegionScheduler.runSuccessBodyIfHealthy(() ->
                fabrolia$statusTransitions.offer(runtime, pos.pack(), () -> {
                    synchronized (this.chunksToUnload) {
                        original.call(pos, visibility);
                        if (visibility != Visibility.HIDDEN) fabrolia$unloadFairness.forget(pos.pack());
                    }
                }));
        fabrolia$drainStatusTransitions(runtime, false);
    }

    @Inject(method = "tick", at = @At("HEAD"), require = 1)
    private void fabrolia$applyPendingStatusTransitions(CallbackInfo ci) {
        fabrolia$drainStatusTransitionsAtTickHead();
    }

    /** Login waits poll processPendingLoads with world ticks suspended; drain deferred promotions here too. */
    @Inject(method = "processPendingLoads", at = @At("HEAD"), require = 1)
    private void fabrolia$applyStatusesBeforePendingLoads(CallbackInfo ci) {
        fabrolia$drainStatusTransitionsAtTickHead();
    }

    /** Pin disk-batch entity adds across section lookup and add; reentrant calls nest cleanly. */
    @WrapMethod(method = "lambda$processPendingLoads$0", require = 1)
    private void fabrolia$diskConsumer(EntityAccess entity, Operation<Void> original) {
        var outer = fabrolia$diskPin.get();
        var pin = new DiskSectionAttachments.Pin(entity);
        fabrolia$diskPin.set(pin);
        Throwable failure = null;
        try {
            original.call(entity);
        } catch (Throwable thrown) {
            failure = thrown;
            throw thrown;
        } finally {
            try {
                pin.close(failure);
            } finally {
                if (outer == null) fabrolia$diskPin.remove();
                else fabrolia$diskPin.set(outer);
            }
        }
    }

    // NeoForge splits the structural body into addEntityWithoutEvent behind EntityJoinLevelEvent.
    @WrapOperation(method = {"addEntity(Lnet/minecraft/world/level/entity/EntityAccess;Z)Z",
            "addEntityWithoutEvent(Lnet/minecraft/world/level/entity/EntityAccess;Z)Z"},
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/entity/EntitySectionStorage;getOrCreateSection(J)Lnet/minecraft/world/level/entity/EntitySection;"),
            require = 1, allow = 1)
    private EntitySection<?> fabrolia$reserveDiskSection(EntitySectionStorage<?> storage, long key,
            Operation<EntitySection<?>> lookup, EntityAccess entity, boolean loaded) {
        var pin = loaded ? fabrolia$diskPin.get() : null;
        if (pin == null || pin.entity != entity) return lookup.call(storage, key);
        ((DiskSectionAttachments.Access) storage).fabrolia$diskSectionAttachments().reserve(pin, key);
        var returned = lookup.call(storage, key);
        pin.bind(returned);
        return returned;
    }

    @WrapOperation(method = {"addEntity(Lnet/minecraft/world/level/entity/EntityAccess;Z)Z",
            "addEntityWithoutEvent(Lnet/minecraft/world/level/entity/EntityAccess;Z)Z"},
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/entity/EntitySection;add(Lnet/minecraft/world/level/entity/EntityAccess;)V"),
            require = 1, allow = 1)
    private void fabrolia$finishDiskSectionAdd(EntitySection<?> section, EntityAccess member,
            Operation<Void> add, EntityAccess entity, boolean loaded) {
        var pin = loaded ? fabrolia$diskPin.get() : null;
        if (pin == null || pin.entity != entity) {
            add.call(section, member);
            return;
        }
        Throwable failure = null;
        try {
            add.call(section, member);
        } catch (Throwable thrown) {
            failure = thrown;
            throw thrown;
        } finally {
            pin.close(failure);
        }
    }

    @WrapOperation(method = "removeSectionIfEmpty", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/EntitySectionStorage;remove(J)V"), require = 1)
    private void fabrolia$removeSameEmptySection(EntitySectionStorage<?> storage, long key,
            Operation<Void> remove, long sectionKey, EntitySection<?> expected) {
        ((DiskSectionAttachments.Access) storage).fabrolia$diskSectionAttachments()
                .requestRemoval(key, expected, () -> remove.call(storage, key));
    }

    /** Accepted status changes precede the final entity snapshot; close() delegates to saveAll. */
    @Inject(method = "saveAll", at = @At("HEAD"), require = 1)
    private void fabrolia$flushPendingStatusTransitions(CallbackInfo ci) {
        fabrolia$drainStatusTransitions(true);
    }

    @Override
    public void fabrolia$publishPendingVisibility(RegionizedServer runtime) {
        if (fabrolia$statusTransitions.isEmpty()) return;
        fabrolia$statusTransitions.drain(fabrolia$statusRunner(runtime, false),
                FabroliaStatusTransitions.Pass.CALLBACK);
    }

    @Override
    public void fabrolia$finishStatusTransitions(boolean healthy) {
        if (healthy) fabrolia$drainStatusTransitions(true);
        else fabrolia$statusTransitions.cancel();
    }

    @Unique
    private static boolean fabrolia$onPhysicalMain(RegionizedServer runtime, boolean flush) {
        if (runtime == null || RegionalPlayerEntityTicksV2.isPhysicalServerThread(runtime.level.getServer())) {
            return true;
        }
        if (flush) throw new IllegalStateException("entity status flush entered off physical Main");
        return false;
    }

    @Unique
    private void fabrolia$drainStatusTransitions(boolean flush) {
        if (fabrolia$statusTransitions.isEmpty()) return;
        fabrolia$drainStatusTransitions(RegionScheduler.forEntityManager(this), flush);
    }

    @Unique
    private void fabrolia$drainStatusTransitions(RegionizedServer runtime, boolean flush) {
        if (!fabrolia$onPhysicalMain(runtime, flush)) return;
        fabrolia$statusTransitions.drain(fabrolia$statusRunner(runtime, flush),
                flush ? FabroliaStatusTransitions.Pass.FLUSH : FabroliaStatusTransitions.Pass.CALLBACK);
    }

    @Unique
    private void fabrolia$drainStatusTransitionsAtTickHead() {
        if (fabrolia$statusTransitions.idle()) return;
        var runtime = RegionScheduler.forEntityManager(this);
        if (!fabrolia$onPhysicalMain(runtime, false)) return;
        fabrolia$statusTransitions.drainAtTickHead(fabrolia$statusRunner(runtime, false),
                runtime == null ? chunkPos -> null : runtime::islandOwnerOfChunk);
    }

    @Unique
    private FabroliaStatusTransitions.Runner fabrolia$statusRunner(RegionizedServer runtime, boolean flush) {
        return (chunkPos, body) -> {
            if (runtime == null || runtime.currentThreadHoldsAllClaims()) {
                RegionScheduler.runSuccessBodyIfHealthy(body);
                return true;
            }
            var owner = runtime.islandOwnerOfChunk(chunkPos);
            boolean[] entered = {false};
            boolean claimed = FabroliaStatusTransitions.runWithOwner(owner, flush, () -> {
                // A blocking flush claim can pump topology publication; reject retired predecessors.
                if (owner != null && (owner.retired || runtime.islandOwnerOfChunk(chunkPos) != owner)) return;
                entered[0] = true;
                body.run();
            });
            return claimed && entered[0];
        };
    }

    /**
     * Per-chunk ordered status-transition queue. Monitor covers admission only, never callbacks or
     * claim waits. {@link Pass#CALLBACK} stops at the first deferred entry to stay O(applied);
     * {@link Pass#TICK_HEAD} skips deferred chunks across islands and raises
     * {@code PIsland.statusClaimWanted} after {@link #ESCALATE_AFTER_PASSES} deferrals so a busy
     * island yields to Main. Only this queue writes {@code statusClaimWanted}.
     */
    @Unique
    static final class FabroliaStatusTransitions {
        private record Entry(long chunkPos, Runnable body) {}
        @FunctionalInterface
        interface Runner {
            boolean run(long chunkPos, Runnable body);
        }

        static final int ESCALATE_AFTER_PASSES = 3;
        private static final long ESCALATION_LOG_INTERVAL_NANOS = 10_000_000_000L;
        private static final AtomicLong ESCALATION_LOG_NANOS = new AtomicLong();
        private static final AtomicLong ESCALATIONS_TOTAL = new AtomicLong();
        private static final AtomicLong ESCALATIONS_REPORTED = new AtomicLong();
        private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-EntityStatus");

        synchronized void cancel() {
            if (draining) throw new IllegalStateException("status cancellation preceded owner quiescence");
            pending.clear();
            pendingByChunk.clear();
            clearPendingRuntime();
            releaseAllEscalations();
        }
        private final ArrayDeque<Entry> pending = new ArrayDeque<>();
        private final ArrayList<Entry> retained = new ArrayList<>();
        private final Long2IntOpenHashMap pendingByChunk = new Long2IntOpenHashMap();
        private final Long2IntOpenHashMap deferredPasses = new Long2IntOpenHashMap();
        /** Owner of the last counted deferral; a new owner restarts the chunk's streak. */
        private final Long2ObjectOpenHashMap<IslandRegistry.PIsland> deferredOwner = new Long2ObjectOpenHashMap<>();
        private final Long2ObjectOpenHashMap<IslandRegistry.PIsland> escalated = new Long2ObjectOpenHashMap<>();
        private boolean draining;
        private RegionizedServer pendingRuntime;

        void offer(long chunkPos, Runnable body) {
            offer(null, chunkPos, body);
        }

        synchronized void offer(RegionizedServer runtime, long chunkPos, Runnable body) {
            pending.addLast(new Entry(chunkPos, body));
            pendingByChunk.addTo(chunkPos, 1);
            if (runtime != null && pendingRuntime != runtime) {
                clearPendingRuntime();
                pendingRuntime = runtime;
                RegionScheduler.notePendingEntityVisibility(runtime);
            }
        }

        private void clearPendingRuntime() {
            if (pendingRuntime == null) return;
            RegionScheduler.clearPendingEntityVisibility(pendingRuntime);
            pendingRuntime = null;
        }

        synchronized boolean isEmpty() {
            return pendingByChunk.isEmpty();
        }

        synchronized boolean idle() {
            return pendingByChunk.isEmpty() && escalated.isEmpty();
        }

        synchronized boolean hasPending(long chunkPos) {
            return pendingByChunk.containsKey(chunkPos);
        }

        private synchronized void applied(Entry entry) {
            if (pendingByChunk.addTo(entry.chunkPos(), -1) == 1) {
                pendingByChunk.remove(entry.chunkPos());
                if (pendingByChunk.isEmpty()) clearPendingRuntime();
            }
            deferredPasses.remove(entry.chunkPos());
            deferredOwner.remove(entry.chunkPos());
        }

        void drainAtTickHead(Runner runner, LongFunction<IslandRegistry.PIsland> ownerOf) {
            drain((chunkPos, body) -> {
                if (runner.run(chunkPos, body)) return true;
                noteDeferredPass(chunkPos, ownerOf.apply(chunkPos));
                return false;
            }, Pass.TICK_HEAD);
            releaseSettledEscalations();
        }

        private synchronized void noteDeferredPass(long chunkPos, IslandRegistry.PIsland owner) {
            int passes;
            if (deferredOwner.put(chunkPos, owner) != owner) {
                deferredPasses.put(chunkPos, 1);
                passes = 1;
                var prior = escalated.remove(chunkPos);
                if (prior != null) releaseIfUnreferenced(prior);
            } else {
                passes = deferredPasses.addTo(chunkPos, 1) + 1;
            }
            if (owner == null || passes < ESCALATE_AFTER_PASSES) return;
            if (escalated.put(chunkPos, owner) == owner) return;
            owner.statusClaimWanted = true;
            logEscalation(owner, chunkPos, passes);
        }

        private static void logEscalation(IslandRegistry.PIsland owner, long chunkPos, int passes) {
            long total = ESCALATIONS_TOTAL.incrementAndGet();
            long now = System.nanoTime();
            long last = ESCALATION_LOG_NANOS.get();
            if (last != 0L && now - last <= ESCALATION_LOG_INTERVAL_NANOS) return;
            if (!ESCALATION_LOG_NANOS.compareAndSet(last, now)) return;
            long reported = ESCALATIONS_REPORTED.getAndSet(total);
            LOGGER.info("[entity-status] escalated claim interest for {} chunk(s) since last report "
                            + "(total={}); latest island#{}/gen{} chunk [{},{}] after {} passes",
                    total - reported, total, owner.id, owner.gen,
                    ChunkPos.getX(chunkPos), ChunkPos.getZ(chunkPos), passes);
        }

        private synchronized void releaseSettledEscalations() {
            if (escalated.isEmpty()) return;
            var entries = escalated.long2ObjectEntrySet().fastIterator();
            while (entries.hasNext()) {
                var entry = entries.next();
                if (pendingByChunk.containsKey(entry.getLongKey())) continue;
                var owner = entry.getValue();
                entries.remove();
                releaseIfUnreferenced(owner);
            }
        }

        private void releaseIfUnreferenced(IslandRegistry.PIsland owner) {
            if (!escalated.containsValue(owner)) owner.statusClaimWanted = false;
        }

        private void releaseAllEscalations() {
            for (var owner : escalated.values()) owner.statusClaimWanted = false;
            escalated.clear();
            deferredPasses.clear();
            deferredOwner.clear();
        }

        enum Pass {
            /** Stop at the first deferred entry to keep per-callback drain O(applied). */
            CALLBACK,
            /** Skip deferred chunks so one busy island does not block other islands. */
            TICK_HEAD,
            /** Blocking claim per entry; retry unentered topology changes at the head. */
            FLUSH
        }

        void drain(Runner runner, Pass pass) {
            boolean flush = pass == Pass.FLUSH;
            synchronized (this) {
                if (draining) {
                    if (flush && !pendingByChunk.isEmpty()) {
                        throw new IllegalStateException("entity save reentered an active status transition");
                    }
                    return;
                }
                draining = true;
            }
            LongOpenHashSet deferredChunks = null;
            try {
                while (true) {
                    Entry next;
                    synchronized (this) {
                        next = pending.pollFirst();
                    }
                    if (next == null) return;
                    if (deferredChunks != null && deferredChunks.contains(next.chunkPos())) {
                        synchronized (this) {
                            // Same chunk: stays behind its deferred predecessor.
                            retained.add(next);
                        }
                        continue;
                    }
                    if (runner.run(next.chunkPos(), next.body())) {
                        applied(next);
                        continue;
                    }
                    if (pass != Pass.TICK_HEAD) {
                        synchronized (this) {
                            pending.addFirst(next);
                        }
                        if (!flush) return;
                        continue;
                    }
                    synchronized (this) {
                        retained.add(next);
                    }
                    if (deferredChunks == null) deferredChunks = new LongOpenHashSet();
                    deferredChunks.add(next.chunkPos());
                }
            } catch (Throwable failure) {
                Throwable winner = RegionScheduler.publishFatalAndSelectWinner(failure);
                synchronized (this) {
                    // Never replay a partially entered body after a fatal winner.
                    pending.clear();
                    retained.clear();
                    pendingByChunk.clear();
                    clearPendingRuntime();
                    releaseAllEscalations();
                }
                IslandCommands.publishAndPropagate(winner);
            } finally {
                synchronized (this) {
                    // Deferred entries stay ahead of anything offered during this pass.
                    for (int i = retained.size() - 1; i >= 0; i--) {
                        pending.addFirst(retained.get(i));
                    }
                    retained.clear();
                    draining = false;
                }
            }
        }

        static boolean runWithOwner(IslandRegistry.PIsland owner, boolean flush, Runnable body) {
            if (owner == null || IslandCommands.mainHolds(owner)) {
                RegionScheduler.runSuccessBodyIfHealthy(body);
                return true;
            }
            boolean scoped = flush ? IslandCommands.mainClaimScoped(owner) : IslandCommands.tryMainClaim(owner);
            if (!flush && !scoped) return false;
            Throwable failure = null;
            try {
                RegionScheduler.runSuccessBodyIfHealthy(body);
            } catch (Throwable thrown) {
                failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            } finally {
                try {
                    if (scoped) IslandCommands.mainRelease(owner);
                } catch (Throwable cleanup) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup));
                }
            }
            if (failure != null) IslandCommands.publishAndPropagate(failure);
            RegionScheduler.commitSuccessIfHealthy(() -> {});
            return true;
        }
    }

    @WrapMethod(method = "processUnloads")
    private void fabrolia$restoreFailedUnloadRequests(Operation<Void> original) {
        if (Boolean.TRUE.equals(fabrolia$insideProcessUnloads.get())) {
            original.call();
            return;
        }
        synchronized (this.chunksToUnload) {
            fabrolia$unloadFairness.beginPass();
            LinkedHashSet<Long> retries = fabrolia$retrySet();
            retries.clear();
            fabrolia$insideProcessUnloads.set(true);
            Throwable failure = null;
            int[] restored = {0};
            try {
                RegionScheduler.runSuccessBodyIfHealthy(original::call);
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    long now = System.nanoTime();
                    var ages = this.fabrolia$unloadRetryAges;
                    ages.beginPass();
                    for (long chunkPos : retries) {
                        // Recheck HIDDEN so a racing promotion is not undone by a stale re-add.
                        if (this.chunkVisibility.get(chunkPos) != Visibility.HIDDEN) continue;
                        this.chunksToUnload.add(chunkPos);
                        restored[0]++;
                        ages.retried(chunkPos, now);
                    }
                    ages.endPass(this.chunksToUnload::contains);
                });
            } catch (Throwable bodyFailure) {
                // PESM/C2ME state may be half changed: publish no retries from this attempt.
                failure = RegionScheduler.publishFatalAndSelectWinner(bodyFailure);
            }
            try {
                fabrolia$insideProcessUnloads.remove();
            } catch (Throwable cleanupFailure) {
                failure = FailStops.publishMergedFailure(failure, cleanupFailure);
            }
            try {
                retries.clear();
            } catch (Throwable cleanupFailure) {
                failure = FailStops.publishMergedFailure(failure, cleanupFailure);
            }
            try {
                fabrolia$unloadRetries.remove();
            } catch (Throwable cleanupFailure) {
                failure = FailStops.publishMergedFailure(failure, cleanupFailure);
            }
            if (failure == null) {
                try {
                    RegionScheduler.commitSuccessIfHealthy(() -> {});
                } catch (Throwable peerFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
                }
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
            if (restored[0] > 0) {
                int restoredCount = restored[0];
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    fabrolia$unloadRetryTotal.add(restoredCount);
                    long now = System.nanoTime();
                    long last = fabrolia$unloadRetryLogNanos.get();
                    var ages = this.fabrolia$unloadRetryAges;
                    long stuckFor = ages.oldestAgeNanos(now);
                    boolean stuck = stuckFor >= FABROLIA$UNLOAD_STUCK_NANOS;
                    long interval = stuck ? FABROLIA$UNLOAD_STUCK_NANOS : 10_000_000_000L;
                    if (now - last > interval && fabrolia$unloadRetryLogNanos.compareAndSet(last, now)) {
                        var log = LoggerFactory.getLogger("Fabrolia-PearlLoad");
                        long oldest = ages.oldestChunk();
                        if (stuck) {
                            log.warn("[entity-unload] chunk [{}, {}] has failed to unload for {} s "
                                            + "({} chunk(s) pending retry; total retries={}) "
                                            + "- stranded entity section (C2ME retry repair)",
                                    ChunkPos.getX(oldest), ChunkPos.getZ(oldest),
                                    stuckFor / 1_000_000_000L, ages.pending(),
                                    fabrolia$unloadRetryTotal.sum());
                        } else if (log.isDebugEnabled()) {
                            log.debug("[entity-unload] restored {} deferred chunk unload request(s) "
                                            + "whose store returned false; total={} (C2ME retry repair)",
                                    restoredCount, fabrolia$unloadRetryTotal.sum());
                        }
                    }
                });
            }
        }
    }
}
