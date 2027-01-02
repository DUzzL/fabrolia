package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBuffer;
import com.axalotl.fabrolia.common.parallelised.utils.ParallelSpawnHelper;
import com.axalotl.fabrolia.common.parallelised.utils.TickingChunksAccess;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.goal.FollowOwnerGoal;
import net.minecraft.world.entity.animal.feline.Cat;
import net.minecraft.world.entity.animal.nautilus.Nautilus;
import net.minecraft.world.entity.animal.nautilus.ZombieNautilus;
import net.minecraft.world.entity.animal.parrot.Parrot;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.vehicle.minecart.Minecart;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.border.BorderStatus;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathTypeCache;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * Top-level region scheduler tied to {@link MinecraftServer} lifecycle and gated by
 * {@link FabroliaConfig#enableRegionThreading}.
 */
public final class RegionScheduler {

    /** The level Main is currently ticking (source-domain resolution for cross-dimension teleports). */
    public static volatile ServerLevel mainCurrentLevel;

    private static final Logger LOGGER = LoggerFactory.getLogger(RegionScheduler.class);

    private RegionScheduler() {}

    private static volatile MinecraftServer server;
    private static volatile RegionWorkerPool pool;
    /** Startup failure/admission authority before the runtime is scheduler-visible. */
    private static volatile RegionWorkerPool transitionPool;

    private static volatile RegionGrid grid;
    private static final Map<ServerLevel, RegionizedServer> PER_LEVEL = new ConcurrentHashMap<>();
    private static final Set<RegionizedServer> PENDING_ENTITY_VISIBILITY = ConcurrentHashMap.newKeySet();
    private static final Set<ServerLevel> DROPPED_LEVELS =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static boolean boundaryRepeat;
    /** Registration-time BE-wrapper positions so sleeping delegates (null getPos()) stay routable. */
    private static final BlockEntityTickerPositionIndex<TickingBlockEntity, BlockPos>
            BLOCK_ENTITY_TICKER_POSITIONS = new BlockEntityTickerPositionIndex<>();
    private static volatile boolean active;
    private static volatile boolean accepting;
    /** Short scheduler lifecycle lock; never held while joining a worker. */
    private static final Object LIFECYCLE_LOCK = new Object();
    private enum LifecycleState { STOPPED, STARTING, RUNNING, STOPPING, FAILED }
    private static volatile LifecycleState lifecycleState = LifecycleState.STOPPED;
    private static volatile boolean retiring;
    private static Thread lifecycleOwner;
    private static volatile long lifecycleGeneration;

    /** Failure published while no pool reference is available (startup/teardown edge). */
    private static volatile Throwable orphanFatalFailure;
    private static List<RegionizedServer> failedLevels = List.of();
    private static volatile boolean finalSave;
    /** Protects publication/inspection of deferred lifecycle commands only; never held across quiescence. */
    private static final Object DEFERRED_LIFECYCLE_LOCK = new Object();
    private static final ArrayDeque<DeferredLifecycleTransition>
            DEFERRED_LIFECYCLE_TRANSITIONS = new ArrayDeque<>();

    private static RegionWorkerPool failureGateLocked() {
        return pool != null ? pool : transitionPool;
    }

    private static final class StartDraft {
        RegionGrid grid;
        Map<ServerLevel, RegionizedServer> levels;
        int bootstrappedEntities;
    }

    /** Defer a lifecycle command entered inside a pool-owned body to the post-tickServer boundary. */
    public static boolean deferLifecycleTransitionFromCurrentBody(
            MinecraftServer mcServer, Runnable transition) {
        if (mcServer == null || transition == null) throw new NullPointerException();
        if (RegionWorkerPool.currentThreadCausalOwnerOrNull() == null) return false;
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(mcServer)
                || !RegionalPlayerEntityTicksV2
                .schedulerLifecycleTransitionAllowed(mcServer)) {
            throw new IllegalStateException(
                    "region lifecycle deferral lost its between-phase physical Main");
        }
        DeferredLifecycleTransition task =
                new DeferredLifecycleTransition(mcServer, transition);
        commitSuccessIfHealthy(() -> {
            synchronized (DEFERRED_LIFECYCLE_LOCK) {
                DEFERRED_LIFECYCLE_TRANSITIONS.addLast(task);
            }
        });
        return true;
    }

    /** Post-tickServer consumer: runs boundary services, drops removed levels, then drains deferred lifecycle FIFO. */
    public static void drainDeferredLifecycleTransitionsAtPostTickBoundary(
            MinecraftServer mcServer) {
        if (mcServer == null) throw new NullPointerException("mcServer");
        servicePostTickBoundary(mcServer);
        dropRemovedLevels(mcServer);
        drainDeferredLifecycleFifo(mcServer);
    }

    /** Repeat post-tick boundary services while Main waits between ticks (no tick elapsed). */
    static void repeatPostTickBoundary(MinecraftServer mcServer) {
        boundaryRepeat = true;
        try {
            servicePostTickBoundary(mcServer);
        } finally {
            boundaryRepeat = false;
        }
    }

    static boolean repeatingPostTickBoundary() {
        return boundaryRepeat;
    }

    static void servicePostTickBoundary(MinecraftServer mcServer) {
        requireDeferredLifecycleBoundary(mcServer);
        NetherPortalTransfers.serviceMain(mcServer);
        ReconfigurationDeparture.releaseParkedAtPostTickBoundary(mcServer);
        // Drain routed commands before and after MAIN_SYNC so neither overtakes work published before the other.
        if (IslandCommands.hasRoutedPending()) IslandCommands.drainRoutedBatch(true);
        drainMainSyncOutOfPhase();
        if (IslandCommands.hasRoutedPending()) IslandCommands.drainRoutedBatch(true);
        AsyncIslandPlayerTicks.landBeforeConnections(mcServer);
        drainReadyMainTracking();
        FlatOwnerTasks.drainSharedAtTickBoundary(mcServer);
        CrossDimArrivals.sealAtPostTickBoundary();
    }

    /** Run pending topology rebuilds while Main holds the next tick for a queued Nether cohort. */
    static void rebuildPendingTopologyWhileHeld(MinecraftServer mcServer) {
        requireDeferredLifecycleBoundary(mcServer);
        for (ServerLevel level : mcServer.getAllLevels()) {
            RegionizedServer runtime = PER_LEVEL.get(level);
            if (runtime != null && runtime.asyncActive && runtime.topologyRebuildPending()) {
                // As at the tick head: replayed work must stage into this level's lanes.
                ServerLevel previous = mainCurrentLevel;
                mainCurrentLevel = level;
                try {
                    BirthClock.betweenTicks(runtime::rebuildIslandsIfDirty);
                } finally {
                    mainCurrentLevel = previous;
                }
            }
        }
    }

    private static void drainDeferredLifecycleFifo(MinecraftServer mcServer) {
        while (true) {
            DeferredLifecycleTransition task;
            synchronized (DEFERRED_LIFECYCLE_LOCK) {
                task = DEFERRED_LIFECYCLE_TRANSITIONS.peekFirst();
            }
            if (task == null) return;
            if (task.server != mcServer) {
                throw new IllegalStateException(
                        "deferred region lifecycle FIFO crossed its server identity");
            }

            task.runAtPostTickBoundary(mcServer);

            synchronized (DEFERRED_LIFECYCLE_LOCK) {
                if (DEFERRED_LIFECYCLE_TRANSITIONS.peekFirst() != task
                        || task.state() != DeferredLifecycleTransition.COMPLETE) {
                    throw new IllegalStateException(
                            "deferred region lifecycle FIFO lost its completed head");
                }
                DEFERRED_LIFECYCLE_TRANSITIONS.removeFirst();
            }
            requireDeferredLifecycleBoundary(mcServer);
        }
    }

    private static void requireDeferredLifecycleBoundary(MinecraftServer mcServer) {
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(mcServer)
                || !RegionalPlayerEntityTicksV2
                .schedulerLifecycleTransitionAllowed(mcServer)
                || RegionWorkerPool.currentThreadCausalOwnerOrNull() != null
                || IslandCommands.fenceWindowHeld() || IslandCommands.mainHoldsAnyClaim()) {
            throw new IllegalStateException(
                    "deferred region lifecycle drain lost its post-tick physical-Main boundary");
        }
    }

    /** Exact-once body admission with no ExternalPermit for stop() to self-await. */
    static final class DeferredLifecycleTransition {
        static final int QUEUED = 0;
        static final int RUNNING = 1;
        static final int COMPLETE = 2;

        private final MinecraftServer server;
        private final Runnable transition;
        private final AtomicInteger state = new AtomicInteger(QUEUED);

        DeferredLifecycleTransition(MinecraftServer server, Runnable transition) {
            if (server == null) throw new NullPointerException("server");
            if (transition == null) throw new NullPointerException("transition");
            this.server = server;
            this.transition = transition;
        }

        void runAtPostTickBoundary(MinecraftServer boundaryServer) {
            // Use commitSuccessIfHealthy (no ExternalPermit) to avoid self-deadlock inside stop().
            commitSuccessIfHealthy(() -> {
                if (server != boundaryServer) {
                    throw new IllegalStateException(
                            "deferred region lifecycle baton changed server identity");
                }
                if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                        || !RegionalPlayerEntityTicksV2
                        .schedulerLifecycleTransitionAllowed(server)
                        || RegionWorkerPool.currentThreadCausalOwnerOrNull() != null
                        || IslandCommands.fenceWindowHeld()) {
                    throw new IllegalStateException(
                            "deferred region lifecycle baton entered outside its post-tick boundary");
                }
                if (!state.compareAndSet(QUEUED, RUNNING)) {
                    throw new IllegalStateException(
                            "deferred region lifecycle task executed more than once");
                }
            });
            transition.run();
            commitSuccessIfHealthy(() -> {
                if (!state.compareAndSet(RUNNING, COMPLETE)) {
                    throw new IllegalStateException(
                            "deferred region lifecycle task lost its running baton");
                }
            });
        }

        int state() {
            return state.get();
        }
    }

    public static boolean isActive() { return active; }

    static long activeTrackingGeneration() { return active ? lifecycleGeneration : 0L; }

    /** True once no island holds world state and Main has finished any failure write-back. */
    public static boolean isGone() {
        return !active && lifecycleState != LifecycleState.STOPPING && lifecycleState != LifecycleState.FAILED
                && !retiring;
    }

    /** True when no published pool has live workers remaining. */
    static boolean workerPoolsTerminated() {
        RegionWorkerPool current = pool;
        RegionWorkerPool transition = transitionPool;
        return (current == null || current.isTerminated())
                && (transition == null || transition.isTerminated());
    }
    static boolean acceptsSharedOwnerTasks() { return accepting; }
    public static MinecraftServer getServer() { return server; }
    public static int workerCount() {
        RegionWorkerPool current = pool;
        return current == null ? 0 : current.size();
    }
    public static String workerCores() {
        RegionWorkerPool current = pool;
        return current == null ? "off" : current.workerCores();
    }
    public static RegionGrid grid() { return grid; }

    /** Exact scheduler-generation admission predicate for an island unit. */
    static boolean acceptsUnitFor(RegionizedServer expected) {
        synchronized (LIFECYCLE_LOCK) {
            return acceptsUnitForLocked(expected);
        }
    }

    static boolean ownsRuntimeGeneration(RegionizedServer expected) {
        synchronized (LIFECYCLE_LOCK) {
            return expected != null && pool != null
                    && PER_LEVEL.get(expected.level) == expected;
        }
    }

    private static boolean acceptsUnitForLocked(RegionizedServer expected) {
        return expected != null
                && lifecycleState == LifecycleState.RUNNING
                && active && accepting && pool != null
                && expected.asyncActive
                && PER_LEVEL.get(expected.level) == expected;
    }

    /** Commit pacer bookkeeping only against {@code expected}'s generation; false if retired. */
    static boolean commitUnitSuccessIfCurrent(RegionizedServer expected,
                                              Runnable commit) {
        if (commit == null) throw new NullPointerException("commit");
        synchronized (LIFECYCLE_LOCK) {
            if (!acceptsUnitForLocked(expected)) return false;
            pool.commitSuccessIfHealthy(commit);
            return true;
        }
    }

    /** Run one autonomous-pacer stage against {@code expected}'s pool generation; false if stale. */
    static boolean runPacerBodyIfCurrent(RegionizedServer expected, Runnable body)
            throws InterruptedException {
        if (body == null) throw new NullPointerException("body");
        RegionWorkerPool expectedPool;
        synchronized (LIFECYCLE_LOCK) {
            if (!acceptsUnitForLocked(expected)) return false;
            expectedPool = pool;
        }
        return expectedPool.runPacerBodyIfHealthy(body);
    }

    public static void start(MinecraftServer mcServer) {
        if (!RegionalPlayerEntityTicksV2.schedulerLifecycleTransitionAllowed(mcServer)) {
            throw new IllegalStateException(
                    "RegionScheduler.start requires physical main between server-tick phases");
        }
        if (ParallelProcessor.serverStopping(mcServer)) {
            throw new IllegalStateException("region scheduler cannot start during server shutdown");
        }
        boolean regionThreadingEnabled = callSuccessBooleanIfHealthy(() -> {
            if (!FabroliaConfig.enableRegionThreading) {
                LOGGER.debug("RegionScheduler: enableRegionThreading=false, scheduler dormant");
                return false;
            }
            return true;
        });
        if (!regionThreadingEnabled) return;
        CarpetTpsLines.install();
        final long generation;
        synchronized (LIFECYCLE_LOCK) {
            Throwable failure = orphanFatalFailure;
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
            if (lifecycleState == LifecycleState.RUNNING) return;
            if (lifecycleState != LifecycleState.STOPPED) {
                throw new IllegalStateException(
                        "RegionScheduler cannot start from lifecycle state " + lifecycleState);
            }
            lifecycleState = LifecycleState.STARTING;
            lifecycleOwner = Thread.currentThread();
            generation = ++lifecycleGeneration;
        }
        RegionWorkerPool startedPool = null;
        StartDraft draft = null;
        Throwable failure = null;
        try {
            int n = FabroliaConfig.getRegionWorkerCount();
            StartDraft buildDraft = new StartDraft();
            draft = buildDraft;
            RegionWorkerPool transitionGate = new RegionWorkerPool(n);
            startedPool = transitionGate;
            synchronized (LIFECYCLE_LOCK) {
                Throwable failureBeforeTransition = orphanFatalFailure;
                if (failureBeforeTransition != null) {
                    FailStops.<RuntimeException>rethrow(failureBeforeTransition);
                }
                if (lifecycleState != LifecycleState.STARTING
                        || lifecycleOwner != Thread.currentThread()
                        || lifecycleGeneration != generation
                        || pool != null || transitionPool != null) {
                    throw new IllegalStateException(
                            "RegionScheduler start lost its transition-gate generation");
                }
                transitionPool = transitionGate;
                transitionGate.commitSuccessIfHealthy(transitionGate::start);
            }

            RegionWorkerPool bootstrapGate = transitionGate;
            bootstrapGate.runSuccessBodyIfHealthy(() -> {
                TickDomains.clearFinalClocks();
                RegionGrid startedGrid = new RegionGrid(RegionGrid.DEFAULT_SHIFT);
                Map<ServerLevel, RegionizedServer> startedLevels = new IdentityHashMap<>();
                buildDraft.grid = startedGrid;
                buildDraft.levels = startedLevels;
                TemporalControl.adoptServerRate(mcServer);

                // Build the entire generation off to the side before publishing active=true.
                int bootstrapped = 0;
                for (ServerLevel lvl : mcServer.getAllLevels()) {
                    RegionizedServer rs = new RegionizedServer(lvl, startedGrid);
                    EndArrivalSavedData.restoreInto(rs);
                    startedLevels.put(lvl, rs);
                    final int[] count = {0};
                    lvl.entityTickList.forEach(e -> { rs.indexAdd(e); count[0]++; });
                    rs.seedTrackedCopper();
                    bootstrapped += count[0];
                    var rta = (RegionTickingAccess) lvl.getChunkSource().chunkMap;
                    for (ChunkHolder h : rta.fabrolia$visibleHolders()) {
                        if (ChunkLevel.fullStatus(h.getTicketLevel())
                                .isOrAfter(FullChunkStatus.FULL)) {
                            rs.onChunkFullTransition(h.getPos().pack(), true, h.getTickingChunk());
                        }
                    }
                }
                buildDraft.bootstrappedEntities = bootstrapped;
            });
            if (buildDraft.bootstrappedEntities > 0) {
                runSuccessBodyIfHealthy(() -> LOGGER.info(
                        "RegionScheduler: bootstrapped {} entities into region index",
                        buildDraft.bootstrappedEntities));
            }
            RegionWorkerPool poolToPublish = transitionGate;
            synchronized (LIFECYCLE_LOCK) {
                if (transitionPool != poolToPublish) {
                    throw new IllegalStateException(
                            "RegionScheduler start commit lost its transition pool");
                }
                poolToPublish.commitSuccessIfHealthy(() -> {
                    if (lifecycleState != LifecycleState.STARTING
                            || lifecycleOwner != Thread.currentThread()
                            || lifecycleGeneration != generation
                            || pool != null || transitionPool != poolToPublish) {
                        throw new IllegalStateException(
                                "RegionScheduler start commit lost its generation");
                    }
                    PER_LEVEL.clear();
                    PER_LEVEL.putAll(buildDraft.levels);
                    server = mcServer;
                    grid = buildDraft.grid;
                    pool = poolToPublish;
                    transitionPool = null;
                    active = true;
                    accepting = true;
                    lifecycleState = LifecycleState.RUNNING;
                    lifecycleOwner = null;
                    LIFECYCLE_LOCK.notifyAll();
                });
            }
            runSuccessBodyIfHealthy(() -> LOGGER.warn(
                    "RegionScheduler: ACTIVE with {} workers, grid shift={} ({}x{} chunks/region), clock={} — "
                            + "experimental Fabrolia region threading. Report issues at "
                            + "https://github.com/DUzzL/fabrolia/issues with [region] tag",
                    n, buildDraft.grid.shift,
                    1 << buildDraft.grid.shift, 1 << buildDraft.grid.shift,
                    "independent (experimental)"));
            if (System.getProperty("fabrolia.syncMode") != null) {
                runSuccessBodyIfHealthy(() -> LOGGER.warn(
                        "Ignoring obsolete -Dfabrolia.syncMode. Islands always tick independently."));
            }
            boolean playerTickPreferenceApplied = callSuccessBooleanIfHealthy(
                    () -> RegionalPlayerEntityTicksV2.applyConfiguredPreference(mcServer));
            runSuccessBodyIfHealthy(() -> {
                if (!FabroliaConfig.enablePlayerTickActor) return;
                if (playerTickPreferenceApplied) {
                    LOGGER.info("RegionScheduler: restored saved player-tick ownership preference ON");
                    return;
                }
                LOGGER.warn("RegionScheduler: saved player-tick ownership preference is ON, "
                                + "but runtime activation was refused: {}",
                        RegionalPlayerEntityTicksV2.refusalReason(mcServer));
            });
            commitSuccessIfHealthy(() -> {});
            return;
        } catch (Throwable startFailure) {
            failure = startedPool == null
                    ? startFailure : startedPool.publishAndSelectFatal(startFailure);
            if (startedPool == null || startedPool != pool) {
                failure = publishFatalAndSelectWinner(failure);
            }
        }

        accepting = false;
        failure = FlatOwnerTasks.cancelFailedRegionCut(mcServer, failure);
        if (startedPool != null) {
            try {
                startedPool.stop();
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailureCapped(failure, cleanup);
            }
        }
        if (startedPool != null && !startedPool.isTerminated()) {
            synchronized (LIFECYCLE_LOCK) {
                lifecycleState = LifecycleState.FAILED;
                lifecycleOwner = null;
                LIFECYCLE_LOCK.notifyAll();
            }
            FailStops.<RuntimeException>rethrow(failure != null ? failure
                    : new IllegalStateException("partially-started region pool stayed live"));
        }
        active = false;
        if (draft != null && draft.levels != null) {
            for (RegionizedServer rs : draft.levels.values()) {
                try { rs.regionizer().clear(); } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailureCapped(failure, cleanup);
                }
            }
        }
        PER_LEVEL.clear();
        synchronized (LIFECYCLE_LOCK) {
            Throwable retiredWinner = startedPool == null
                    ? null : startedPool.fatalFailureOrNull();
            if (retiredWinner != null) {
                failure = FailStops.mergeFailureCapped(retiredWinner, failure);
            }
            if (failure != null) {
                Throwable orphan = orphanFatalFailure;
                if (orphan == null) {
                    orphanFatalFailure = failure;
                } else {
                    failure = FailStops.mergeFailureCapped(orphan, failure);
                }
            }
            if (pool == startedPool) pool = null;
            if (transitionPool == startedPool) transitionPool = null;
            grid = null;
            server = null;
            mainCurrentLevel = null;
            boolean stopped = startedPool == null || startedPool.isTerminated();
            lifecycleState = stopped && pool == null && transitionPool == null
                    && orphanFatalFailure == null
                    ? LifecycleState.STOPPED : LifecycleState.FAILED;
            lifecycleOwner = null;
            LIFECYCLE_LOCK.notifyAll();
        }
        FailStops.<RuntimeException>rethrow(failure);
    }

    public static void stop() {
        if (Thread.currentThread() instanceof RegionWorkerThread) {
            throw new IllegalStateException(
                    "RegionScheduler.stop cannot self-join a region worker; invoke it on main");
        }
        MinecraftServer currentServer = server;
        if (currentServer != null
                && !RegionalPlayerEntityTicksV2
                .schedulerLifecycleTransitionAllowed(currentServer)) {
            throw new IllegalStateException(
                    "RegionScheduler.stop requires physical main between server-tick phases");
        }
        boolean interrupted = false;
        synchronized (LIFECYCLE_LOCK) {
            while (lifecycleState == LifecycleState.STARTING
                    || lifecycleState == LifecycleState.STOPPING) {
                if (lifecycleOwner == Thread.currentThread()) {
                    throw new IllegalStateException(
                            "RegionScheduler.stop re-entered from its own quiescence callback");
                }
                try {
                    LIFECYCLE_LOCK.wait();
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            MinecraftServer authoritativeServer = server;
            if (authoritativeServer != null
                    && !RegionalPlayerEntityTicksV2
                    .schedulerLifecycleTransitionAllowed(authoritativeServer)) {
                if (interrupted) Thread.currentThread().interrupt();
                throw new IllegalStateException(
                        "RegionScheduler.stop lost its between-phase physical-main authority");
            }
            if (lifecycleState == LifecycleState.STOPPED
                    && !active && pool == null && transitionPool == null
                    && server == null) {
                if (interrupted) Thread.currentThread().interrupt();
                Throwable failure = orphanFatalFailure;
                if (failure != null) FailStops.<RuntimeException>rethrow(failure);
                return;
            }
            if (lifecycleState != LifecycleState.RUNNING
                    && lifecycleState != LifecycleState.FAILED) {
                throw new IllegalStateException(
                        "RegionScheduler cannot stop from lifecycle state " + lifecycleState);
            }
            RegionWorkerPool drainingPool = failureGateLocked();
            if (active && drainingPool == null) {
                throw new IllegalStateException("active region scheduler had no worker pool");
            }
            lifecycleState = LifecycleState.STOPPING;
            lifecycleOwner = Thread.currentThread();
            accepting = false;
        }
        Throwable failure = null;
        try {
            stopOutsideLifecycleLock();
        } catch (Throwable thrown) {
            failure = thrown;
        } finally {
            synchronized (LIFECYCLE_LOCK) {
                Throwable terminalFailure = orphanFatalFailure;
                if (terminalFailure != null) {
                    failure = failure == null
                            ? terminalFailure : FailStops.mergeFailureCapped(terminalFailure, failure);
                }
                boolean stopped = !active && pool == null && transitionPool == null
                        && server == null
                        && orphanFatalFailure == null;
                lifecycleState = stopped ? LifecycleState.STOPPED : LifecycleState.FAILED;
                lifecycleOwner = null;
                LIFECYCLE_LOCK.notifyAll();
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Long quiescence/drain path; never call while holding LIFECYCLE_LOCK. */
    private static void stopOutsideLifecycleLock() {
        RegionWorkerPool stoppingPool = pool != null ? pool : transitionPool;
        Throwable stopFailure = stoppingPool == null
                ? orphanFatalFailure : stoppingPool.fatalFailureOrNull();
        boolean failedGeneration = stopFailure != null;

        // Join the pacer before closing pool root admission so terminalizing receipts can finish.
        try {
            TemporalControl.drainPacer();
            if (!failedGeneration && stoppingPool != null) FlatOwnerTasks.drainBeforeRegionStop(server);
        } catch (Throwable retirementFailure) {
            stopFailure = FailStops.mergeFailureCapped(stopFailure, retirementFailure);
            if (stoppingPool != null) {
                stoppingPool.publishFatalFailure(retirementFailure);
                stopFailure = FailStops.mergeFailureCapped(
                        stoppingPool.fatalFailureOrNull(), stopFailure);
            }
            failedGeneration = true;
        }
        if (failedGeneration) stopFailure = FlatOwnerTasks.cancelFailedRegionCut(server, stopFailure);

        if (stoppingPool != null && !stoppingPool.isTerminated()) {
            try {
                stoppingPool.beginDraining(Thread.currentThread());
            } catch (Throwable drainBoundaryFailure) {
                stopFailure = FailStops.mergeFailureCapped(stopFailure, drainBoundaryFailure);
                stoppingPool.publishFatalFailure(drainBoundaryFailure);
                stopFailure = FailStops.mergeFailureCapped(
                        stoppingPool.fatalFailureOrNull(), stopFailure);
                failedGeneration = true;
            }
        }

        List<RegionizedServer> stopLevels;
        try {
            stopLevels = new ArrayList<>(PER_LEVEL.values());
        } catch (Throwable snapshotFailure) {
            stopFailure = FailStops.mergeFailureCapped(stopFailure, snapshotFailure);
            if (stoppingPool != null) {
                stoppingPool.publishFatalFailure(snapshotFailure);
                stopFailure = FailStops.mergeFailureCapped(stoppingPool.fatalFailureOrNull(), stopFailure);
                failedGeneration = true;
            }
            stopLevels = List.of();
        }
        if (!failedGeneration) {
            try {
                RegionalPlayerEntityTicksV2.setEnabled(server, false);
            } catch (Throwable transitionFailure) {
                stopFailure = transitionFailure;
                if (stoppingPool != null) {
                    stoppingPool.publishFatalFailure(transitionFailure);
                    stopFailure = FailStops.mergeFailureCapped(stoppingPool.fatalFailureOrNull(), stopFailure);
                    failedGeneration = true;
                }
            }
        }
        // Collapse async islands back to wall domain while the pool is still available.
        if (!failedGeneration) {
            for (RegionizedServer rs : stopLevels) {
                if (stoppingPool != null && stoppingPool.hasFatalFailure()) {
                    stopFailure = FailStops.mergeFailureCapped(
                            stoppingPool.fatalFailureOrNull(), stopFailure);
                    failedGeneration = true;
                    break;
                }
                try {
                    rs.prepareForSchedulerStop();
                } catch (Throwable collapseFailure) {
                    stopFailure = FailStops.mergeFailureCapped(stopFailure, collapseFailure);
                    if (stoppingPool != null) {
                        stoppingPool.publishFatalFailure(collapseFailure);
                        stopFailure = FailStops.mergeFailureCapped(
                                stoppingPool.fatalFailureOrNull(), stopFailure);
                        failedGeneration = true;
                    }
                    break;
                }
            }
        }
        final List<RegionizedServer> drainLevels = stopLevels;
        if (stoppingPool != null && !stoppingPool.isTerminated()) {
            try {
                Runnable drainProgress = () -> {
                    MinecraftServer physicalOwner = server;
                    if (!RegionalPlayerEntityTicksV2
                            .isPhysicalServerThread(physicalOwner)) {
                        throw new IllegalStateException(
                                "region scheduler drain lost the physical server thread");
                    }
                    stoppingPool.drainMainSafeAll(true);
                    for (RegionizedServer rs : drainLevels) {
                        while (callSuccessBooleanIfHealthy(() -> rs.level
                                .getChunkSource().mainThreadProcessor.pollTask())) {
                            // To empty: a one-item poll could leave a callback behind.
                        }
                    }
                    // Only once no worker can publish to the same loop.
                    if (stoppingPool.workersIdleForMainService()) PassiveConnectionLoops.runQueued();
                    // Bridges above may be needed for entered steps to unwind; MAIN_SYNC below is new simulation
                    // forbidden after fatal.
                    throwWorkerFailureIfAny();
                    while (drainMainSyncTicks()) {
                        // One root can publish another main-owned root.
                    }
                    drainMainTrackingCompletely();
                    healColorGate();
                    rearmPendingRegionWork(stoppingPool, drainLevels);
                    IslandCommands.drainRoutedBatch();
                    // Keep last: earlier stages can expose more advancement work.
                    AdvancementBuffer.drainShutdownPassIfPending();
                };
                stoppingPool.stop(drainProgress);
            } catch (Throwable workerStopFailure) {
                boolean workerFailedGeneration = stoppingPool.hasFatalFailure();
                failedGeneration |= workerFailedGeneration;
                stopFailure = workerFailedGeneration
                        ? FailStops.mergeFailureCapped(workerStopFailure, stopFailure)
                        : FailStops.mergeFailureCapped(stopFailure, workerStopFailure);
            }
            if (!stoppingPool.isTerminated()) {
                FailStops.rethrow(stopFailure != null ? stopFailure : new IllegalStateException(
                        "region worker pool stop returned before quiescence"));
            }
        }
        if (stoppingPool != null && stoppingPool.hasFatalFailure()) {
            failedGeneration = true;
            stopFailure = FailStops.mergeFailureCapped(stoppingPool.fatalFailureOrNull(), stopFailure);
        }

        // Workers have joined: mark inactive and run post-quiescence verification/persistence.
        active = false;
        if (!MAIN_SYNC.isEmpty()) {
            stopFailure = FailStops.mergeFailureCapped(stopFailure, new IllegalStateException(
                    "MAIN_SYNC was non-empty after the worker-pool fixed point"));
        }
        MainSyncService.INSTANCE.clearAll();
        MainTrackingService.INSTANCE.clearAll();
        MAIN_SYNC_WAKE_POSTED.set(false);
        for (RegionizedServer rs : stopLevels) {
            try {
                for (Region region : rs.snapshot()) {
                    if (!region.queue().isEmpty()) {
                        stopFailure = FailStops.mergeFailureCapped(stopFailure, new IllegalStateException(
                                "region work survived the worker-pool fixed point: "
                                        + rs.level.dimension().identifier() + "/"
                                        + Long.toHexString(region.gridKey)));
                    }
                }
            } catch (Throwable inspectionFailure) {
                stopFailure = FailStops.mergeFailureCapped(stopFailure, inspectionFailure);
            }
        }
        for (RegionizedServer rs : stopLevels) {
            try {
                ((TickingChunksAccess) rs.entityManagerHandle()).fabrolia$finishStatusTransitions(!failedGeneration);
            } catch (Throwable statusFailure) {
                stopFailure = FailStops.mergeFailureCapped(publishFatalAndSelectWinner(statusFailure), stopFailure);
                failedGeneration = true;
            }
        }
        if (!failedGeneration) {
            stopFailure = finishQuiescedRuntime(stopLevels, stopFailure, true);
            if (stopFailure != null) FailStops.rethrow(stopFailure);
        }

        if (failedGeneration && !stopLevels.isEmpty()) failedLevels = stopLevels;
        Throwable clearFailure = failedGeneration ? stopFailure : null;
        for (RegionizedServer rs : stopLevels) {
            try {
                rs.regionizer().clear();
            } catch (Throwable cleanup) {
                clearFailure = FailStops.mergeFailureCapped(clearFailure, cleanup);
            }
        }
        if (!failedGeneration && clearFailure != null) FailStops.rethrow(clearFailure);
        try {
            PER_LEVEL.clear();
            forgetIslands();
        } catch (Throwable cleanup) {
            clearFailure = FailStops.mergeFailureCapped(clearFailure, cleanup);
        }
        try {
            LOGGER.info("RegionScheduler: stopped");
        } catch (Throwable diagnosticFailure) {
            clearFailure = FailStops.mergeFailureCapped(clearFailure, diagnosticFailure);
        }
        synchronized (LIFECYCLE_LOCK) {
            Throwable retiredWinner = stoppingPool == null
                    ? null : stoppingPool.fatalFailureOrNull();
            if (retiredWinner != null) {
                clearFailure = FailStops.mergeFailureCapped(retiredWinner, clearFailure);
            }
            if (clearFailure != null) {
                Throwable orphan = orphanFatalFailure;
                if (orphan == null) {
                    orphanFatalFailure = clearFailure;
                } else {
                    clearFailure = FailStops.mergeFailureCapped(orphan, clearFailure);
                }
            }
            if (pool == stoppingPool) pool = null;
            if (transitionPool == stoppingPool) transitionPool = null;
            grid = null;
            server = null;
            mainCurrentLevel = null;
            asyncLive = false;
        }
        if (clearFailure != null) FailStops.rethrow(clearFailure);
    }

    /** Retire a terminated generation before vanilla's final save; false if workers may still be live. */
    public static boolean retireForFinalSave(boolean failed) {
        List<RegionizedServer> levels;
        synchronized (LIFECYCLE_LOCK) {
            if (!workerPoolsTerminated() || lifecycleState == LifecycleState.STARTING
                    || lifecycleState == LifecycleState.STOPPING) return false;
            finalSave = true;
            // A command admitted after the last tick has no boundary left on this server.
            synchronized (DEFERRED_LIFECYCLE_LOCK) {
                DEFERRED_LIFECYCLE_TRANSITIONS.clear();
            }
            if (!failed) return true;
            levels = failedLevels.isEmpty() ? new ArrayList<>(PER_LEVEL.values()) : failedLevels;
            failedLevels = List.of();
            retiring = true;
            active = false;
            accepting = false;
            asyncLive = false;
            pool = null;
            transitionPool = null;
            orphanFatalFailure = null;
            grid = null;
            server = null;
            mainCurrentLevel = null;
            lifecycleState = LifecycleState.STOPPED;
        }
        try {
            StopAfterFailure.begin();
            IslandCommands.forgetClaimsAfterStop();
            Throwable failure = null;
            try {
                RegionalPlayerEntityTicksV2.setEnabled(null, false);
            } catch (Throwable cleanup) {
                failure = cleanup;
            }
            failure = finishQuiescedRuntime(levels, failure, false);
            PER_LEVEL.clear();
            forgetIslands();
            try {
                failure = ReconfigurationDeparture.forgetOpenTurns(ParallelProcessor.getServer(), failure);
                AdvancementBuffer.drainShutdownPassIfPending();
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailureCapped(failure, cleanup);
            }
            if (failure != null) LOGGER.error("Some of the last tick could not be written back before the save", failure);
        } finally {
            retiring = false;
        }
        return true;
    }

    private static void forgetIslands() {
        PENDING_ENTITY_VISIBILITY.clear();
        RemoteLinks.clear();
        ForeignMainWork.clear();
        PlayerTickOrder.reset();
        CommandLevelOrder.reset();
        DistantItems.reset();
    }

    /** Reset final-save and fail-closed flags for a new server in this JVM. */
    public static void forgetFinalSave() {
        finalSave = false;
        StopAfterFailure.forget();
        FabroliaConfig.asyncFailClosedTripped = false;
    }

    private static Throwable finishQuiescedRuntime(
            List<RegionizedServer> levels, Throwable failure, boolean healthy) {
        try {
            TickDomains.retainFinalClocks(levels);
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailureCapped(failure, cleanup);
        }
        try {
            TickDomains.collapseAllToWall(levels);
            RedstoneTorchHistory.collapseAllToWall(levels);
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailureCapped(failure, cleanup);
        }
        try {
            if (healthy) NetherPortalTransfers.flushQuiescent();
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailureCapped(failure, cleanup);
        }
        try {
            CrossDimArrivals.flushAll(levels);
            for (RegionizedServer rs : levels) EndArrivalSavedData.detachToFallback(rs);
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailureCapped(failure, cleanup);
        }
        try {
            for (RegionizedServer rs : levels) FreshBlockEntities.returnToLoader(rs);
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailureCapped(failure, cleanup);
        }
        try {
            for (RegionizedServer rs : levels) OwedLight.handOverAll(rs);
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailureCapped(failure, cleanup);
        }
        try {
            CrossDimLinks.reset();
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailureCapped(failure, cleanup);
        }
        return failure;
    }

    /**
     * Detach and cancel all global/per-region queued obligations after admission closes; never hold LIFECYCLE_LOCK
     * across callbacks.
     */
    static Throwable cancelFailedGenerationQueues(
            RegionWorkerPool expectedPool, Throwable primary) {
        synchronized (LIFECYCLE_LOCK) {
            if (expectedPool == null
                    || (pool != expectedPool && transitionPool != expectedPool)) return primary;
        }
        Throwable failure = primary;
        try {
            failure = NetherPortalTransfers.cancelFailedGeneration(failure);
        } catch (Throwable cleanup) {
            failure = expectedPool.mergeCancellationFailure(failure, cleanup);
        }
        try {
            failure = IslandCommands.cancelFailedGeneration(failure);
        } catch (Throwable cleanup) {
            failure = expectedPool.mergeCancellationFailure(failure, cleanup);
        }
        MainSyncTask mainTask;
        try {
            while ((mainTask = MAIN_SYNC.poll()) != null) {
                failure = expectedPool.cancelQueuedPermit(mainTask.permit(), failure);
            }
        } catch (Throwable cleanup) {
            failure = expectedPool.mergeCancellationFailure(failure, cleanup);
        }
        try {
            MainSyncService.INSTANCE.clearAll();
            MainTrackingService.INSTANCE.clearAll();
            MAIN_SYNC_WAKE_POSTED.set(false);
        } catch (Throwable cleanup) {
            failure = expectedPool.mergeCancellationFailure(failure, cleanup);
        }
        try {
            failure = cancelQueuedMainTracking(failure);
        } catch (Throwable cleanup) {
            failure = expectedPool.mergeCancellationFailure(failure, cleanup);
        }
        try {
            PassiveConnectionLoops.runQueued();
        } catch (Throwable cleanup) {
            failure = expectedPool.mergeCancellationFailure(failure, cleanup);
        }
        ArrayList<RegionizedServer> levels;
        try {
            levels = new ArrayList<>(PER_LEVEL.values());
        } catch (Throwable cleanup) {
            return expectedPool.mergeCancellationFailure(failure, cleanup);
        }
        for (int li = 0, ln = levels.size(); li < ln; li++) {
            RegionizedServer rs = levels.get(li);
            List<Region> regions;
            try {
                regions = rs.snapshot();
            } catch (Throwable cleanup) {
                failure = expectedPool.mergeCancellationFailure(failure, cleanup);
                continue;
            }
            for (int ri = 0, rn = regions.size(); ri < rn; ri++) {
                Region region = regions.get(ri);
                try {
                    failure = cancelFailedGenerationRegionQueues(
                            expectedPool, region, failure);
                } catch (Throwable cleanup) {
                    failure = expectedPool.mergeCancellationFailure(failure, cleanup);
                }
            }
        }
        return failure;
    }

    static boolean failedGenerationQueuesEmpty(RegionWorkerPool expectedPool) {
        synchronized (LIFECYCLE_LOCK) {
            if (expectedPool == null
                    || (pool != expectedPool && transitionPool != expectedPool)) return true;
        }
        try {
            if (!IslandCommands.failedGenerationQueuesEmpty()) return false;
            if (!MAIN_SYNC.isEmpty()) return false;
            if (NetherPortalTransfers.hasPending()) return false;
            if (!PassiveConnectionLoops.isEmpty()) return false;
            for (RegionizedServer rs : PER_LEVEL.values()) {
                for (Region region : rs.snapshot()) {
                    if (!failedGenerationRegionQueuesEmpty(region)) return false;
                }
            }
            return true;
        } catch (Throwable cleanup) {
            expectedPool.recordCancellationFailure(cleanup);
            return false;
        }
    }

    /** Detach and cancel every queued obligation on one region without entering its body. */
    static Throwable cancelFailedGenerationRegionQueues(
            RegionWorkerPool expectedPool, Region region, Throwable primary) {
        Throwable failure = primary;
        for (;;) {
            Runnable queued;
            synchronized (region.admissionLock) {
                queued = region.queue().poll();
                if (queued == null) {
                    queued = region.pollDomainRebaseDeferredTaskForCancellation();
                }
                if (queued == null) {
                    region.clearDomainRebaseDeferredReadyForCancellation();
                    return failure;
                }
            }
            failure = expectedPool.cancelQueuedEntry(queued, failure);
        }
    }

    static boolean failedGenerationRegionQueuesEmpty(Region region) {
        synchronized (region.admissionLock) {
            return region.queue().isEmpty()
                    && region.domainRebaseDeferredAdmissionsEmpty();
        }
    }

    private static void rearmPendingRegionWork(RegionWorkerPool drainingPool,
                                               List<RegionizedServer> levels) {
        boolean armed = false;
        for (RegionizedServer rs : levels) {
            for (Region region : rs.snapshot()) {
                if (region.currentWorker() == null && !region.queue().isEmpty()) {
                    if (!drainingPool.rerouteClosedRegionForShutdown(region)) {
                        armed |= drainingPool.enqueueReady(region);
                    }
                }
            }
        }
        if (armed) drainingPool.wakeAll();
    }

    public static RegionizedServer forLevel(ServerLevel level) {
        if (!active) return null;
        RegionizedServer existing = PER_LEVEL.get(level);
        if (existing != null || !accepting) return existing;
        // Linearized with the stop cut, so its snapshot of the levels cannot miss this runtime.
        synchronized (LIFECYCLE_LOCK) {
            existing = PER_LEVEL.get(level);
            if (existing != null || !active || !accepting) return existing;
            RegionWorkerPool current = pool;
            RegionGrid currentGrid = grid;
            if (current == null) {
                Throwable failure = publishFatalAndSelectWinner(
                        new IllegalStateException(
                                "active RegionScheduler has no pool for level creation"));
                FailStops.<RuntimeException>rethrow(failure);
                return null;
            }
            if (lifecycleState != LifecycleState.RUNNING || currentGrid == null) {
                Throwable failure = current.publishAndSelectFatal(
                        new IllegalStateException(
                                "active RegionScheduler has no running generation for level creation"));
                FailStops.<RuntimeException>rethrow(failure);
                return null;
            }

            final RegionizedServer[] prepared;
            try {
                prepared = new RegionizedServer[1];
            } catch (Throwable preparationFailure) {
                Throwable failure = current.publishAndSelectFatal(preparationFailure);
                FailStops.<RuntimeException>rethrow(failure);
                return null;
            }
            try {
                current.runSuccessBodyIfHealthy(() -> prepared[0] = newRuntime(level, currentGrid));
            } catch (Throwable constructionFailure) {
                Throwable failure = current.publishAndSelectFatal(constructionFailure);
                FailStops.<RuntimeException>rethrow(failure);
                return null;
            }
            RegionizedServer created = prepared[0];
            try {
                current.commitSuccessIfHealthy(() -> PER_LEVEL.put(level, created));
                return created;
            } catch (Throwable publicationFailure) {
                Throwable failure = current.publishAndSelectFatal(publicationFailure);
                try {
                    PER_LEVEL.remove(level, created);
                } catch (Throwable cleanupFailure) {
                    failure = current.publishAndSelectFatal(
                            FailStops.mergeFailureCapped(failure, cleanupFailure));
                }
                FailStops.<RuntimeException>rethrow(failure);
                return null;
            }
        }
    }

    static RegionizedServer newRuntime(ServerLevel level, RegionGrid grid) {
        RegionizedServer runtime = new RegionizedServer(level, grid);
        runtime.registered = DROPPED_LEVELS.contains(level);
        return runtime;
    }

    /** Published with the manager's FIFO, not by a command trying to read the visible index. */
    public static void notePendingEntityVisibility(RegionizedServer runtime) {
        PENDING_ENTITY_VISIBILITY.add(runtime);
        if (publishedForLevel(runtime.level) != runtime) PENDING_ENTITY_VISIBILITY.remove(runtime);
    }

    public static void clearPendingEntityVisibility(RegionizedServer runtime) {
        PENDING_ENTITY_VISIBILITY.remove(runtime);
    }

    /** Caller is at a clean command boundary with a fence, never a continuation of a parked body. */
    static void settleDeferredVisibility() {
        if (PENDING_ENTITY_VISIBILITY.isEmpty()) return;
        for (RegionizedServer runtime : PENDING_ENTITY_VISIBILITY) {
            if (runtime.currentThreadHoldsAllClaims()) {
                ((EntityVisibilityTransitions) runtime.entityManagerHandle()).fabrolia$publishPendingVisibility(runtime);
            }
        }
    }

    /** Resolve a manager against published runtime identity, including during stop quiescence. */
    public static RegionizedServer forEntityManager(Object manager) {
        for (RegionizedServer runtime : PER_LEVEL.values()) {
            if (runtime.entityManagerHandle() == manager) return runtime;
        }
        return null;
    }

    static Collection<RegionizedServer> allLevels() {
        return active ? PER_LEVEL.values() : Collections.emptyList();
    }

    /** Published identities remain authoritative while stop retires entered work. */
    static Collection<RegionizedServer> publishedLevels() {
        return PER_LEVEL.values();
    }

    static RegionizedServer publishedForLevel(ServerLevel level) {
        return PER_LEVEL.get(level);
    }

    /** Physical Main: end islands for an unloading level (deferred to {@link #dropRemovedLevels} if fenced). */
    public static void onLevelUnload(ServerLevel level) {
        RegionizedServer runtime = active ? PER_LEVEL.get(level) : null;
        if (runtime != null) {
            runtime.unloadAnnounced = true;
            if (!runtime.mainHoldsAllClaims()) endIslands(runtime);
        }
        forgetLevel(level);
    }

    private static void endIslands(RegionizedServer runtime) {
        ServerLevel previous = mainCurrentLevel;
        mainCurrentLevel = runtime.level;
        try {
            runtime.endIslands();
            runSuccessBodyIfHealthy(() -> CrossDimArrivals.flushLevel(runtime));
        } finally {
            mainCurrentLevel = previous;
        }
    }

    /** Physical Main, post-tick: drop runtimes for removed levels once drained and player-free. */
    static void dropRemovedLevels(MinecraftServer mcServer) {
        if (!active) return;
        for (RegionizedServer runtime : PER_LEVEL.values()) {
            runtime.forgetOldPetMisses();
            int ticks = runtime.ticksRemoved(mcServer);
            if (ticks == 0) continue;
            if (ticks == 1) endIslands(runtime);
            if (ticks == 1 || !runtime.level.players().isEmpty() || !runtime.disposable()
                    || holdsMainWork(runtime.level)) continue;
            runtime.regionizer().clear();
            DROPPED_LEVELS.add(runtime.level);
            PER_LEVEL.remove(runtime.level, runtime);
            clearPendingEntityVisibility(runtime);
            if (mainCurrentLevel == runtime.level) mainCurrentLevel = null;
            forgetLevel(runtime.level);
        }
    }

    private static boolean holdsMainWork(ServerLevel level) {
        for (MainSyncTask task : MAIN_SYNC) {
            if (task.entity().level() == level) return true;
        }
        return false;
    }

    /** Physical Main: drop all static references to {@code level} (idempotent). */
    private static void forgetLevel(ServerLevel level) {
        CouplingGroups.forget(level);
        CommandLevelOrder.forget(level);
        PlayerTickOrder.forget(level);
        ForeignMainWork.forget(level);
        IslandModState.forget(level);
        ParallelSpawnHelper.onLevelUnload(level);
    }

    /** Queue-only pre-entity barrier of the level entity phase. */
    public static CompletableFuture<Void> dispatchPreEntityWork(ServerLevel level) {
        if (!active) return CompletableFuture.completedFuture(null);
        RegionizedServer owner = forLevel(level);
        if (owner == null) {
            throw new IllegalStateException(
                    "pre-entity dispatch has no active level owner");
        }
        return owner.dispatchPreEntityWork();
    }

    /**
     * Pause every region worker and give physical Main an exclusive exact turn until {@link #resumeExactPlayerTurn()}.
     */
    public static void pauseExactPlayerTurn() {
        pauseExactPlayerTurn(false, null);
    }

    /** Retain next-unit FIFO; false defers preparation until routed Main work can finish. */
    static boolean pauseMainPreparationTurn() {
        return pauseExactPlayerTurn(true, null);
    }

    private static boolean pauseExactPlayerTurn(boolean retainQueuedRegions, BooleanSupplier yieldWhileBusy) {
        RegionWorkerPool current = pool;
        if (!active || current == null) {
            throw new IllegalStateException("exact player turn requires a live region pool");
        }
        MinecraftServer owner = server;
        if (owner == null
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(owner)) {
            throw new IllegalStateException(
                    "exact player turn pause lost the physical server thread");
        }
        Runnable progress = () -> {
            current.drainMainSafeAll(true);
            for (ServerLevel level : owner.getAllLevels()) {
                while (callSuccessBooleanIfHealthy(() -> level.getChunkSource()
                        .mainThreadProcessor.pollTask())) {
                    // Drain causal chunk-main work to a fixed point.
                }
            }
            if (current.workersIdleForMainService()) PassiveConnectionLoops.runQueued();
            throwWorkerFailureIfAny();
            drainMainSyncTicks();
            drainMainTrackingCompletely();
            if (!retainQueuedRegions) {
                IslandCommands.drainRoutedBatch();
            }
        };
        if (retainQueuedRegions) return current.pauseMainPreparationAndAwait(progress, yieldWhileBusy);
        current.pauseExactTurnAndAwait(progress);
        return true;
    }

    /** Physical Main: run {@code body} under an exclusive turn, retaining queued regions. */
    static void runSharedClockTurn(Runnable body) {
        runExclusiveTurn(body, null);
    }

    /** Run {@code body} under an exclusive turn unless a two-island container operation is borrowed. */
    static void runPostTickCallbackTurn(Runnable body) {
        runExclusiveTurn(body, RegionScheduler::hasBorrowedContainerIsland);
    }

    private static boolean hasBorrowedContainerIsland() {
        for (RegionizedServer rs : PER_LEVEL.values()) {
            var islands = rs.islandRegistry.identitySnapshot();
            for (int i = 0; i < islands.size(); i++) {
                if (islands.get(i).containerClaimSource != null) return true;
            }
        }
        return false;
    }

    private static void runExclusiveTurn(Runnable body, BooleanSupplier yieldWhileBusy) {
        boolean acquired = false;
        Throwable failure = null;
        try {
            if (!ownsExactExecutionTurn()) {
                if (yieldWhileBusy != null && yieldWhileBusy.getAsBoolean()) return;
                while (!pauseExactPlayerTurn(true, yieldWhileBusy)) {
                    if (yieldWhileBusy != null && yieldWhileBusy.getAsBoolean()) return;
                    IslandCommands.drainRoutedBatch();
                }
                acquired = true;
            }
            body.run();
        } catch (Throwable thrown) {
            failure = publishFatalAndSelectWinner(thrown);
        } finally {
            if (acquired) {
                try {
                    resumeExactPlayerTurn();
                } catch (Throwable cleanup) {
                    failure = publishFatalAndSelectWinner(FailStops.mergeFailureCapped(failure, cleanup));
                }
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    public static void resumeExactPlayerTurn() {
        RegionWorkerPool current = pool;
        if (current == null) {
            throw new IllegalStateException("exact player turn lost its region pool");
        }
        current.resumeExactTurn();
    }

    /** The pool fence, not a mirrored phase flag, is the physical-owner authority. */
    static boolean ownsExactExecutionTurn() {
        RegionWorkerPool current = pool;
        RegionWorkerPool failureGate = current != null ? current : transitionPool;
        if (failureGate != null) {
            failureGate.throwIfFailed();
        } else {
            Throwable failure = orphanFatalFailure;
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }
        return current != null && current.ownsPausedExactTurn(Thread.currentThread());
    }

    /** Affirmative spatial execution authority for the public island API (observes existing claims/fences). */
    public static boolean ownsCurrentContext(ServerLevel level, BlockPos pos) {
        if (NetherPortalTransfers.owns(level, pos)) return true;
        Thread caller = Thread.currentThread();
        MinecraftServer physicalServer = level.getServer();
        boolean physicalMain = RegionalPlayerEntityTicksV2
                .isPhysicalServerThread(physicalServer);
        RegionizedServer runtime = PER_LEVEL.get(level);
        if (ownsRuntimeGeneration(runtime)) {
            if (runtime.currentThreadHoldsAllClaims()) return true;
            if (caller instanceof RegionWorkerThread worker && worker.exclusiveEntityPhase != null) {
                return worker.exclusiveEntityPhase.ownsTarget(level, pos);
            }
            long chunk = ChunkPos.pack(pos);
            Region target = runtime.regionizer().peekRegionForChunk(chunk);
            EpochDomain domain = null;
            if (target != null) {
                if (runtime.ownsRegion(target)) {
                    if (target.currentWorker() == caller) return true;
                    domain = target.domain;
                }
            } else {
                // Unloaded cell still has an owner in the committed topology snapshot.
                var committed = runtime.arrivalOwnerSnapshot();
                if (committed != null) {
                    domain = committed.get(runtime.regionizer().grid.keyFor(chunk));
                }
            }
            IslandRegistry.PIsland owner = domain != null ? domain.owner : null;
            if (owner != null && owner.domain == domain
                    && owner.domainLevel() == level && !owner.retired) {
                if (physicalMain && IslandCommands.mainHolds(owner)) return true;
                if (caller instanceof RegionWorkerThread worker
                        && !worker.islandDispatchInFlight && worker.currentRegion == null
                        && worker.currentDomain == domain
                        && owner.unitClaim.get() && owner.claimHolder == caller
                        // A region already done for E cannot have a live member helper; ignore stale claimants.
                        && (target == null || target.currentWorker() == null
                            || target.doneEpoch >= domain.epoch)) {
                    return true;
                }
            }
        }
        if (physicalMain && pool == null && transitionPool == null && FlatOwnerTasks.ownsFinalCallback(level)) return true;
        if (physicalServer != null && physicalServer == server && physicalMain) {
            return ownsExactExecutionTurn();
        }
        return false;
    }

    /** Failure-message facts behind a refused {@link #ownsCurrentContext}; never a hot path. */
    public static String describeContext(ServerLevel level, BlockPos pos) {
        Thread caller = Thread.currentThread();
        RegionizedServer runtime = PER_LEVEL.get(level);
        StringBuilder out = new StringBuilder("pos=").append(pos.toShortString())
                .append(" thread=").append(caller.getName());
        if (runtime == null) return out.append(" runtime=none").toString();
        long chunk = ChunkPos.pack(pos);
        Region target = runtime.regionizer().peekRegionForChunk(chunk);
        EpochDomain domain;
        if (target == null) {
            var committed = runtime.arrivalOwnerSnapshot();
            domain = committed == null ? null
                    : committed.get(runtime.regionizer().grid.keyFor(chunk));
            out.append(" region=none committedDomain=").append(domain != null);
        } else {
            domain = target.domain;
            Thread regionWorker = target.currentWorker();
            out.append(" region=").append(runtime.ownsRegion(target) ? "owned" : "foreign")
                    .append(" regionWorker=").append(regionWorker == null ? "none"
                            : regionWorker.getName());
        }
        IslandRegistry.PIsland owner = domain != null ? domain.owner : null;
        out.append(" owner=").append(owner == null ? "none"
                : (owner.retired ? "retired" : "live") + (owner.domain == domain ? "" : ",staleDomain"));
        if (caller instanceof RegionWorkerThread worker) {
            out.append(" coordinator=").append(worker.currentRegion == null)
                    .append(" sameDomain=").append(domain != null && worker.currentDomain == domain);
            if (owner != null) {
                out.append(" claimHeld=").append(owner.unitClaim.get() && owner.claimHolder == caller);
            }
        }
        return out.toString();
    }

    /** Propagate causal lifetime (not gameplay ownership) to work handed to a foreign executor. */
    public static Runnable wrapCausalRegionHandoff(Runnable body) {
        RegionWorkerPool current = pool;
        if (current == null) {
            throw new IllegalStateException("causal handoff requires a live region pool");
        }
        return current.wrapCausalHandoff(body);
    }

    /** Publish a success-only task to a foreign executor with a reserved generation permit. */
    public static void executeTrackedExternal(Executor executor, Runnable body) {
        executeTrackedExternal(executor, body, null);
    }

    /** Variant that runs {@code beforeExecutorVisibility} under the same generation admission as {@code body}. */
    public static void executeTrackedExternal(Executor executor, Runnable body,
                                              Runnable beforeExecutorVisibility) {
        if (executor == null) throw new NullPointerException("executor");
        if (body == null) throw new NullPointerException("body");
        RegionWorkerPool current;
        synchronized (LIFECYCLE_LOCK) {
            current = failureGateLocked();
            Throwable failure = orphanFatalFailure;
            if (current == null && failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }
        }
        if (current != null) {
            current.executeTrackedExternal(executor, body, beforeExecutorVisibility);
        } else {
            if (beforeExecutorVisibility != null) beforeExecutorVisibility.run();
            executor.execute(body);
        }
    }

    // Region-owned entity index maintenance (EntityTickListMixin forwards here)

    public static void onEntityAdd(Entity e) {
        if (!active) return;
        if (!(e.level() instanceof ServerLevel sl)) return;
        RegionizedServer rs = forLevel(sl);
        if (rs != null) rs.indexAdd(e);
    }

    public static void onEntityRemove(Entity e) {
        if (!active) return;
        if (!(e.level() instanceof ServerLevel sl)) return;
        RegionizedServer rs = PER_LEVEL.get(sl); // never create a level container on remove
        if (rs != null) rs.indexRemove(e);
    }

    /** Re-key a moved MAIN_SYNC tree before releasing either endpoint. */
    private static void reindexMovedTree(Entity e) {
        if (!(e.level() instanceof ServerLevel sl)) return;
        RegionizedServer rs = PER_LEVEL.get(sl);
        if (rs != null) rs.reindexMovedTree(e);
    }

    /** Re-key a same-level teleported tree immediately when this thread holds all island claims. */
    public static void reindexTeleportedTree(Entity e) {
        if (!active || !(e.level() instanceof ServerLevel sl)) return;
        RegionizedServer rs = PER_LEVEL.get(sl);
        if (rs != null && rs.currentThreadHoldsAllClaims()) rs.reindexTeleportedTree(e);
    }

    /**
     * Per-region FULL-chunk population, driven by the loader's chunk load/unload event (not updateChunkScheduling,
     * which C2ME bypasses).
     */
    public static void onChunkFullChange(ServerLevel level, long packedChunkPos, boolean nowFull,
                                         LevelChunk chunk) {
        if (!active) return;
        RegionizedServer rs = PER_LEVEL.get(level);
        if (rs != null) rs.onChunkFullTransition(packedChunkPos, nowFull && stillWanted(level, packedChunkPos), chunk);
    }

    /**
     * Vanilla finishes a chunk whose ticket went away while it loaded, and then drops it without an unload event.
     * C2ME's own holder reports in order, and its level is only a target.
     */
    private static boolean stillWanted(ServerLevel level, long packedChunkPos) {
        ChunkHolder holder = level.getChunkSource().chunkMap.getUpdatingChunkIfPresent(packedChunkPos);
        return holder != null && (holder.getClass() != ChunkHolder.class
                || holder.getFullStatus().isOrAfter(FullChunkStatus.FULL));
    }

    // Main-thread sync queue: entities a region task may not tick.

    private static final ConcurrentLinkedDeque<MainSyncTask> MAIN_SYNC =
            new ConcurrentLinkedDeque<>();

    /** One Main-owned entity body (null {@code vehicle} = root tick; non-null = passenger subtree). */
    private record MainSyncTask(Entity entity, Entity vehicle, RegionWorkerPool.ExternalPermit permit,
                                BooleanSupplier admission, Runnable completion,
                                boolean vanillaGuarded, boolean allIslandsFenced,
                                ServerLevel joinLevel, long publishedNanos) implements Runnable {
        MainSyncTask withAllIslandsFenced() {
            return new MainSyncTask(entity, vehicle, permit, admission, completion,
                    vanillaGuarded, true, joinLevel, publishedNanos);
        }

        boolean awaitsGlobalJoin() {
            if (joinLevel == null) return false;
            if (!globalWorkJoined(joinLevel)) return true;
            return entity.level() instanceof ServerLevel current && current != joinLevel
                    && !globalWorkJoined(current);
        }

        @Override
        public void run() {
            if (!(entity.level() instanceof ServerLevel level)) {
                throw new IllegalStateException("MAIN_SYNC entity left its claimed server level");
            }
            if (((ParallelProcessor.TickGuard) entity).fabrolia$tickLease().isArrivalPending()) return;
            if (turnsToSend != null && turnsToSend.contains(entity)) sendTurns(); // its next turn starts
            if (vehicle != null) {
                if (entity.getVehicle() == vehicle) tickOn(level, vehicle);
                return;
            }
            Entity boarded = entity.getVehicle();
            if (boarded != null) {
                if (boarded instanceof ParallelProcessor.TickGuard guard && guard.fabrolia$isPortalPending()) return;
                if (!boarded.isRemoved() && boarded.hasPassenger(entity)) {
                    // It got on after its own turn came up, so it still has that turn. Take it in the seat.
                    entity.checkDespawn();
                    if (!entity.isRemoved() && mainClaimOwnerOf(boarded) == mainClaimOwnerOf(entity)) {
                        tickOn(level, boarded);
                    }
                    return;
                }
                entity.stopRiding();
                if (entity.getVehicle() != null) return;
            }
            IslandFunctionHead.runMainSyncEntityPass(entity, mainClaimOwnerOf(entity), level.getServer());
            entity.checkDespawn();
            if (!entity.isRemoved()) {
                if (vanillaGuarded) ParallelProcessor.tickEntityVanillaGuarded(level, entity, false);
                else ParallelProcessor.tickEntity(level, entity, false);
                turnTaken(level, entity);
            }
        }

        private void tickOn(ServerLevel level, Entity seat) {
            IslandFunctionHead.runMainSyncEntityPass(entity, mainClaimOwnerOf(entity), level.getServer());
            ParallelProcessor.tickPassengerVanillaGuarded(level, seat, entity, false);
            turnTaken(level, entity);
        }
    }

    static void queueMainSyncTick(Entity e) {
        queueMainSyncTick(e, null, () -> true, null, false, false);
    }

    /**
     * Which player-carrying non-player roots keep their serial entity-pass order: {@code all}, {@code cart}, or {@code
     * off}.
     */
    static final String RIDDEN_ORDER = System.getProperty("fabrolia.riddenOrder", "all");
    static final LongAdder RIDDEN_ORDERED = new LongAdder();
    static final LongAdder RIDDEN_SKIPPED = new LongAdder();
    static final LongAdder RIDDEN_DECLINED = new LongAdder();
    static final LongAdder RIDDEN_NOT_SERIAL = new LongAdder();

    static String riddenDiagnostics() {
        return " riddenOrder=" + RIDDEN_ORDER
                + " riddenOrdered=" + RIDDEN_ORDERED.sum()
                + " riddenSkipped=" + RIDDEN_SKIPPED.sum()
                + " riddenDeclined=" + RIDDEN_DECLINED.sum()
                + " riddenNotSerial=" + RIDDEN_NOT_SERIAL.sum();
    }

    /** True if {@link #RIDDEN_ORDER} keeps this player-carrying root in serial order. */
    static boolean riddenOrderCovers(Entity root) {
        if (root instanceof ServerPlayer || root.getVehicle() != null) return false;
        return switch (RIDDEN_ORDER) {
            case "all" -> true;
            case "cart" -> {
                var riders = root.getPassengers();
                yield root.getClass() == Minecart.class
                        && riders.size() == 1
                        && riders.getFirst().getClass() == ServerPlayer.class;
            }
            default -> false;
        };
    }

    /** Park the coordinator so Main ticks a player-carrying root in its serial entity-pass slot. */
    static boolean tryTickRiddenTreeInOrder(RegionizedServer runtime, Region region, Entity root) {
        if (!runtime.asyncActive || !riddenOrderCovers(root)) return false;
        IslandRegistry.PIsland owner = region.domain.owner;
        if (owner == null || !IslandEntityPhaseScope.owns(region)
                || IslandCommands.exclusiveCoordinatorIsland(runtime.level) != owner) {
            RIDDEN_NOT_SERIAL.increment();
            return false;
        }
        var riders = List.copyOf(root.getPassengers());
        return IslandCommands.routeEntityOrdinal(runtime, owner, () -> {
            if (root.isRemoved() || root.level() != runtime.level || root.getVehicle() != null
                    || ((ParallelProcessor.TickGuard) root).fabrolia$tickLease().isArrivalPending()) {
                RIDDEN_SKIPPED.increment();
                return true;
            }
            if (mainClaimOwnerOf(root) != owner || !root.getPassengers().equals(riders)) {
                RIDDEN_DECLINED.increment();
                return false;
            }
            ServerLevel previous = mainCurrentLevel;
            mainCurrentLevel = runtime.level;
            try {
                runPlayerTickWithMainClaim(root, () -> {
                    IslandFunctionHead.runMainSyncEntityPass(root, owner, runtime.level.getServer());
                    root.checkDespawn();
                    if (!root.isRemoved()) ParallelProcessor.tickEntity(runtime.level, root, false);
                }, null, PlayerRemoteState.FENCE_ENTITY_TICK);
            } finally {
                mainCurrentLevel = previous;
            }
            RIDDEN_ORDERED.increment();
            return true;
        });
    }

    /** Hand a passenger subtree carrying a player this worker does not own over to MAIN_SYNC. */
    public static boolean deferForeignPlayerPassenger(Entity vehicle, Entity passenger) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread)
                || !containsForeignPlayer(passenger)) {
            return false;
        }
        queueMainSyncTick(passenger, vehicle, () -> true, null, false, false);
        return true;
    }

    /** Hand a passenger subtree that needs Main or the global fence (e.g. picked up by a boat/cart) over to MAIN_SYNC. */
    public static boolean deferMainOnlyPassenger(Entity vehicle, Entity passenger) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)
                || !(passenger.level() instanceof ServerLevel level)) {
            return false;
        }
        var runtime = publishedForLevel(level);
        EpochDomain domain = worker.currentRegion != null ? worker.currentRegion.domain : worker.currentDomain;
        IslandRegistry.PIsland owner = domain != null ? domain.owner : null;
        if (runtime != null && runtime.asyncActive && owner != null
                && (ParallelProcessor.sleepsOutsideIsland(passenger, runtime, owner)
                || ParallelProcessor.leashedOutsideIsland(passenger, runtime, owner)
                || TntExplosionFootprint.explosiveTreeLeavesIsland(runtime, owner, passenger)
                || ParallelProcessor.usesDistantPortal(passenger)
                || ParallelProcessor.leadsSpectatorsThroughPortal(passenger)
                || ParallelProcessor.exitsTheEnd(passenger))) {
            publishMainSync(passenger, vehicle, () -> true, null, false, true, null);
            return true;
        }
        if (ParallelProcessor.requiresMainThreadBesidesPlayers(passenger)) {
            queueMainSyncTick(passenger, vehicle, () -> true, null, false, false);
            return true;
        }
        return false;
    }

    /** Hand a newly-attached copper-golem passenger subtree over to MAIN_SYNC if its footprint is unclaimed. */
    public static boolean deferUnclaimedCopperPassenger(Entity vehicle, Entity passenger) {
        if (!(passenger.level() instanceof ServerLevel level)) return false;
        if (Thread.currentThread() instanceof RegionWorkerThread worker) {
            if (!ParallelProcessor.containsCopperGolemTree(passenger)) return false;
            var runtime = publishedForLevel(level);
            EpochDomain domain = worker.currentRegion != null ? worker.currentRegion.domain : worker.currentDomain;
            if (runtime == null || !runtime.asyncActive || (domain != null
                    && !CopperIslandClaims.treeNeedsMain(runtime, domain.owner, passenger))) return false;
        } else if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(level.getServer())
                || globalWorkJoined(level) || !ParallelProcessor.containsCopperGolemTree(passenger)) {
            return false;
        }
        publishMainSync(passenger, vehicle, () -> true, null, false, true, level);
        return true;
    }

    private static boolean containsForeignPlayer(Entity entity) {
        if (entity instanceof ServerPlayer player
                && !PlayerTurnOwnership.currentThreadOwns(player)) {
            return true;
        }
        for (Entity passenger : entity.getPassengers()) {
            if (containsForeignPlayer(passenger)) return true;
        }
        return false;
    }

    /** Queue a vanilla-guarded MAIN_SYNC entity tick with admission and completion hooks. */
    static void queueMainSyncGuardedTick(Entity e, BooleanSupplier admission,
                                         Runnable completion) {
        queueMainSyncTick(e, null, admission, completion, true, false);
    }

    /** Queue a cross-owner MAIN_SYNC entity tick evaluated only after all islands are fenced. */
    static void queueMainSyncFencedTick(Entity e, BooleanSupplier admission,
                                        Runnable completion) {
        queueMainSyncTick(e, null, admission, completion, false, true);
    }

    /** Queue a fenced MAIN_SYNC tick that also awaits the level's global pre-entity work join. */
    static void queueMainSyncJoinedTick(Entity entity, BooleanSupplier admission, Runnable completion) {
        publishMainSync(entity, null, admission, completion, false, true, (ServerLevel) entity.level());
    }

    /** Physical Main only: true when no global pre-entity work is pending for {@code level}. */
    static boolean globalWorkJoined(ServerLevel level) {
        var runtime = publishedForLevel(level);
        return runtime == null || !runtime.globalPreEntityWorkPending;
    }

    private static void queueMainSyncTick(Entity e, Entity vehicle, BooleanSupplier admission,
                                          Runnable completion, boolean vanillaGuarded,
                                          boolean allIslandsFenced) {
        publishMainSync(e, vehicle, admission, completion, vanillaGuarded, allIslandsFenced, null);
    }

    private static void publishMainSync(Entity e, Entity vehicle, BooleanSupplier admission,
                                        Runnable completion, boolean vanillaGuarded, boolean allIslandsFenced,
                                        ServerLevel joinLevel) {
        if (admission == null) throw new NullPointerException("admission");
        // Main consumes a FIFO. A faster later turn must not publish its fenced blast first.
        if (MobTurn.active()) {
            MobTurn.ordered(allIslandsFenced ? "main-fence" : "main-sync");
            MobTurn.record(() -> publishMainSync(e, vehicle, admission, completion, vanillaGuarded,
                    allIslandsFenced, joinLevel));
            return;
        }
        RegionWorkerPool owner = pool;
        if (owner == null) {
            throw new IllegalStateException("MAIN_SYNC publication without a live region pool");
        }
        if (!owner.publishExternalRoot(permit ->
                MAIN_SYNC.add(new MainSyncTask(e, vehicle, permit, admission, completion,
                        vanillaGuarded, allIslandsFenced, joinLevel, System.nanoTime())))) {
            throw new IllegalStateException("MAIN_SYNC publication rejected by worker-pool lifecycle");
        }
        if (allIslandsFenced || joinLevel != null) return; // the idle drain cannot run these
        IslandRegistry.PIsland island = IslandMainCall.runningIsland();
        if (island != null && !island.queuedMainSync) island.queuedMainSync = true;
    }

    /** Run one physical-Main entity body while its current island is quiescent. */
    public static void runWithMainEntityClaim(Entity entity, Runnable body) {
        runWithMainEntityClaim(entity, body, null);
    }

    /** Variant allowing {@code finishWithoutBody} to close an obligation that went terminal while waiting. */
    public static void runWithMainEntityClaim(Entity entity, Runnable body,
                                              BooleanSupplier finishWithoutBody) {
        runWithMainEntityClaim(entity, body, finishWithoutBody, null, false);
    }

    /**
     * {@link #runWithMainEntityClaim} for a player tick; escalates to global fence if remote state reaches outside the
     * island.
     */
    public static void runPlayerTickWithMainClaim(Entity entity, Runnable body,
                                                  BooleanSupplier finishWithoutBody,
                                                  String fenceOperation) {
        if (fenceOperation == null) throw new NullPointerException("fenceOperation");
        runWithMainEntityClaim(entity, body, finishWithoutBody, fenceOperation, false);
    }

    /** Listener ticks whose claim followed the player into another level ({@code d12ListenerLevelFollows}). */
    static final LongAdder LISTENER_LEVEL_FOLLOWS = new LongAdder();

    /**
     * {@link #runPlayerTickWithMainClaim} for a listener tick; follows the player across level transfers during claim
     * wait.
     */
    public static void runListenerTickWithMainClaim(Entity player, Runnable body,
                                                    BooleanSupplier finishWithoutBody) {
        runWithMainEntityClaim(player, body, finishWithoutBody,
                PlayerRemoteState.FENCE_LISTENER_TICK, true);
    }

    private static void runClaimedEntityBody(Entity entity, Runnable body,
                                             String remoteStateFence) {
        if (remoteStateFence != null && PlayerRemoteState.treeReachesOutsideIsland(entity)) {
            AsyncIslandPlayerTicks.runFencedMainMutation(remoteStateFence, body);
        } else {
            runSuccessBodyIfHealthy(body);
        }
    }

    private static void runWithMainEntityClaim(Entity entity, Runnable body,
                                               BooleanSupplier finishWithoutBody,
                                               String remoteStateFence, boolean followLevel) {
        if (entity == null || body == null) throw new NullPointerException();
        if (!(entity.level() instanceof ServerLevel startLevel)) {
            Throwable failure = null;
            try {
                runSuccessBodyIfHealthy(body);
            } catch (Throwable primary) {
                failure = publishFatalAndSelectWinner(primary);
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(
                        publishFatalAndSelectWinner(failure));
            }
            return;
        }
        MinecraftServer minecraftServer = startLevel.getServer();
        if (minecraftServer != null
                && !RegionalPlayerEntityTicksV2
                        .isPhysicalServerThread(minecraftServer)) {
            throw new IllegalStateException(
                    "MAIN_SYNC entity claim entered off physical Main");
        }
        ServerLevel level = startLevel;
        RegionizedServer runtime = publishedForLevel(level);
        boolean resolved = true;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (followLevel && attempt > 0 && entity.level() != level) {
                if (finishWithoutBody != null && callSuccessBooleanIfHealthy(finishWithoutBody)) return;
                if (!(entity.level() instanceof ServerLevel moved)) {
                    throw new IllegalStateException("MAIN_SYNC listener tick lost its server level");
                }
                level = moved;
                runtime = publishedForLevel(level);
                resolved = true;
                LISTENER_LEVEL_FOLLOWS.increment();
            }
            if (resolved) {
                resolved = false;
                if (runtime == null || !IslandCommands.requiresMainFence(runtime)
                        || runtime.currentThreadHoldsAllClaims()) {
                    if (entity.level() != level) {
                        if (finishWithoutBody != null && callSuccessBooleanIfHealthy(finishWithoutBody)) return;
                        throw new IllegalStateException(
                                "MAIN_SYNC entity changed level before unclaimed body");
                    }
                    Throwable failure = null;
                    try {
                        runSuccessBodyIfHealthy(body);
                    } catch (Throwable primary) {
                        failure = publishFatalAndSelectWinner(primary);
                    }
                    if (failure != null) {
                        FailStops.<RuntimeException>rethrow(
                                publishFatalAndSelectWinner(failure));
                    }
                    return;
                }
            }
            if (finishWithoutBody != null && callSuccessBooleanIfHealthy(finishWithoutBody)) return;
            if (entity.level() != level || publishedForLevel(level) != runtime) {
                if (finishWithoutBody != null && callSuccessBooleanIfHealthy(finishWithoutBody)) return;
                throw new IllegalStateException(
                        "MAIN_SYNC entity changed level/runtime before claim");
            }
            IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(
                    entity.chunkPosition().pack());
            if (owner == null) {
                if (entity.level() != level || publishedForLevel(level) != runtime) {
                    if (finishWithoutBody != null && callSuccessBooleanIfHealthy(finishWithoutBody)) return;
                    throw new IllegalStateException(
                            "MAIN_SYNC entity changed level/runtime at owner gap");
                }
                Throwable failure = null;
                try {
                    // Admit the body again after the claim wait: a plain health read would race a fatal failure.
                    runClaimedEntityBody(entity, body, remoteStateFence);
                } catch (Throwable primary) {
                    failure = publishFatalAndSelectWinner(primary);
                }
                if (failure != null) {
                    FailStops.<RuntimeException>rethrow(
                            publishFatalAndSelectWinner(failure));
                }
                return;
            }
            boolean release;
            try {
                release = IslandCommands.mainClaimScoped(owner);
            } catch (Throwable claimFailure) {
                FailStops.<RuntimeException>rethrow(
                        publishFatalAndSelectWinner(claimFailure));
                return;
            }
            Throwable failure = null;
            boolean bodyCompleted = false;
            try {
                if (finishWithoutBody != null && callSuccessBooleanIfHealthy(finishWithoutBody)) {
                    bodyCompleted = true;
                } else if (entity.level() == level && publishedForLevel(level) == runtime
                        && runtime.islandOwnerOfChunk(entity.chunkPosition().pack()) == owner
                        && !owner.retired) {
                    runClaimedEntityBody(entity, body, remoteStateFence);
                    bodyCompleted = true;
                }
            } catch (Throwable primary) {
                failure = publishFatalAndSelectWinner(primary);
            } finally {
                if (release) {
                    try {
                        IslandCommands.mainRelease(owner);
                    } catch (Throwable releaseFailure) {
                        failure = publishFatalAndSelectWinner(
                                FailStops.mergeFailureCapped(failure, releaseFailure));
                    }
                }
            }
            if (failure == null) {
                try {
                    commitSuccessIfHealthy(() -> {});
                } catch (Throwable peerFailure) {
                    failure = publishFatalAndSelectWinner(peerFailure);
                }
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(
                        publishFatalAndSelectWinner(failure));
            }
            if (bodyCompleted) return;
        }
        if (finishWithoutBody != null && callSuccessBooleanIfHealthy(finishWithoutBody)) return;
        throw new IllegalStateException(
                "MAIN_SYNC entity changed island during claim acquisition");
    }

    /** Publishes a failed Main operation into the generation's first-wins fatal slot and returns the winner. */
    public static Throwable publishFatalAndSelectWinner(Throwable candidate) {
        synchronized (LIFECYCLE_LOCK) {
            RegionWorkerPool observedPool = failureGateLocked();
            Throwable publicationFailure = null;
            try {
                publishFatalFailure(candidate);
            } catch (Throwable cleanup) {
                publicationFailure = cleanup;
            }

            return selectFatalWinner(observedPool, candidate, publicationFailure);
        }
    }

    /** Select W only in the pool generation that owns {@code expected}. */
    static Throwable publishFatalAndSelectWinner(RegionizedServer expected,
                                                 Throwable candidate) {
        if (candidate == null) candidate = new NullPointerException("fatal failure");
        RegionWorkerPool expectedPool;
        synchronized (LIFECYCLE_LOCK) {
            expectedPool = expected != null
                    && PER_LEVEL.get(expected.level) == expected ? pool : null;
        }
        return expectedPool == null
                ? candidate : expectedPool.publishAndSelectFatal(candidate);
    }

    private static Throwable selectFatalWinner(RegionWorkerPool observedPool,
                                               Throwable candidate,
                                               Throwable publicationFailure) {
        Throwable winner = observedPool == null
                ? null : observedPool.fatalFailureOrNull();
        RegionWorkerPool currentPool = failureGateLocked();
        if (winner == null && currentPool != null) {
            winner = currentPool.fatalFailureOrNull();
        }
        if (winner == null) winner = orphanFatalFailure;
        if (winner == null) winner = candidate;
        if (winner != candidate) winner = FailStops.mergeFailureCapped(winner, candidate);
        if (publicationFailure != null) {
            winner = FailStops.mergeFailureCapped(winner, publicationFailure);
        }
        return winner;
    }

    private static void runMainSyncEntityTask(MainSyncTask queued) {
        Entity e = queued.entity();
        if (!queued.admission().getAsBoolean()
                || e.isRemoved() || !(e.level() instanceof ServerLevel)) {
            return;
        }
        runPlayerTickWithMainClaim(e, queued, null, PlayerRemoteState.FENCE_ENTITY_TICK);
    }

    /** True if the head of MAIN_SYNC can share the fence of the task before it. */
    private static boolean nextSharesFence() {
        MainSyncTask next = MAIN_SYNC.peek();
        return next != null && next.allIslandsFenced() && !next.awaitsGlobalJoin()
                && joinLateCopperTree(next) == next;
    }

    private static final class PetHooks {
        static final boolean UNKNOWN = changed(TamableAnimal.class) || changed(FollowOwnerGoal.class);
        static final boolean UNKNOWN_PATH = changed(WalkNodeEvaluator.class) || changed(PathTypeCache.class);

        private static boolean changed(Class<?> type) {
            try {
                for (var method : type.getDeclaredMethods()) {
                    String mixin = AppliedMixinHooks.mixin(method);
                    if (mixin == null || mixin.startsWith("com.axalotl.fabrolia.")) continue;
                    // We use the actual block lookup, including its hooks. The neighbour pass
                    // (context, x, y, z, fallback type) is unreachable over open space or fluid.
                    var args = method.getParameterTypes();
                    if (type == WalkNodeEvaluator.class && (args.length >= 2 && args[0] == BlockGetter.class
                            && args[1] == BlockPos.class || args.length >= 5 && args[0] == PathfindingContext.class
                            && args[1] == int.class && args[2] == int.class && args[3] == int.class
                            && args[4] == PathType.class)) continue;
                    return true;
                }
                return false;
            } catch (LinkageError | TypeNotPresentException | SecurityException incompatible) {
                return true;
            }
        }
    }

    /** A negative result is shared by every follower. No animal, collision or entity query on the destination. */
    record PetMiss(ServerPlayer player, RegionizedServer runtime, IslandRegistry.PIsland owner, Object cells,
                   BlockPos at, long tick, long main) {
        boolean current(ServerPlayer live, RegionizedServer level, IslandRegistry.PIsland island, long now) {
            return live == player && level == runtime && owner == island && !owner.retired && cells == owner.cells
                    && live.level() == level.level && at.equals(live.blockPosition())
                    && Long.compareUnsigned(owner.domain.unitGameTime - tick, 1) <= 0
                    && Long.compareUnsigned(now - main, 1) <= 0;
        }

        /** The blocks of {@link #noPetFloor}. */
        boolean covers(BlockPos pos) {
            int y = pos.getY() - at.getY();
            return Math.abs(pos.getX() - at.getX()) <= 3 && Math.abs(pos.getZ() - at.getZ()) <= 3 && y >= -2 && y <= 1;
        }
    }

    static boolean petWillMiss(Entity pet, RegionizedServer runtime) {
        if (PetHooks.UNKNOWN || PetHooks.UNKNOWN_PATH || !plainPet(pet) || !pet.getPassengers().isEmpty()
                || ParallelProcessor.requiresMainThread(pet)
                || !(((TamableAnimal) pet).getOwner() instanceof ServerPlayer player)
                || player.getClass() != ServerPlayer.class) return false;
        var state = AsyncIslandPlayerTicks.state(player);
        long now = MainClock.tick();
        state.petDemandUntil = now + 3;
        var miss = state.petMiss;
        return miss != null && state.eligible && !state.mainDisconnectPending && !state.lifecycleInvalidated
                && miss.current(player, runtime, state.listedIsland, now);
    }

    static void publishPetMiss(AsyncIslandPlayerTicks.PlayerState state, ServerPlayer player,
                               RegionizedServer runtime, IslandRegistry.PIsland owner) {
        long now = MainClock.tick();
        var at = player.blockPosition();
        var level = runtime.level;
        if (now > state.petDemandUntil || !ownsPetLanding(runtime, owner, at)
                || !noPetFloor(level.getPathTypeCache(), level, at)) {
            state.petMiss = null;
            return;
        }
        synchronized (runtime.petMisses) {
            state.petMiss = new PetMiss(player, runtime, owner, owner.cells, at, owner.domain.unitGameTime, now);
            if (!runtime.petMisses.contains(state)) runtime.petMisses.add(state);
        }
    }

    /** A block changed: a pet that found no floor there looks again. */
    public static void petFloorMayChange(ServerLevel level, BlockPos pos) {
        RegionizedServer runtime = publishedForLevel(level);
        if (runtime == null || runtime.petMisses.isEmpty()) return;
        for (var state : runtime.petMisses) {
            PetMiss miss = state.petMiss;
            if (miss != null && miss.covers(pos)) state.petMiss = null;
        }
    }

    // WalkNodeEvaluator returns OPEN over OPEN, WATER or LAVA. Check all three possible foot
    // heights and the floor under the lowest, without speculating about leaves, size or collisions.
    static boolean noPetFloor(PathTypeCache types, BlockGetter level, BlockPos at) {
        var pos = new BlockPos.MutableBlockPos();
        for (int x = -3; x <= 3; x++) for (int z = -3; z <= 3; z++) for (int y = -2; y <= 1; y++) {
            var block = level.getBlockState(pos.setWithOffset(at, x, y, z)).getBlock();
            if (block != Blocks.AIR && block != Blocks.CAVE_AIR && block != Blocks.VOID_AIR
                    && block != Blocks.WATER && block != Blocks.LAVA) return false;
            // A pet sees an old type while it is cached. Our own look must not leave one behind.
            long key = pos.asLong();
            PathType type = types.get(PathTypeCache.index(key), key);
            if (type == null) type = WalkNodeEvaluator.getPathTypeFromState(level, pos);
            if (type != PathType.OPEN && type != PathType.WATER && type != PathType.LAVA) return false;
        }
        return true;
    }

    private static boolean plainPet(Entity pet) {
        Class<?> type = pet.getClass();
        return type == Wolf.class || type == Cat.class || type == Parrot.class
                || type == Nautilus.class || type == ZombieNautilus.class;
    }

    // A pet's goal samples up to ten positions around the player. Run the unmodified tick with both
    // endpoints held, including on a failed search: even a failed attempt consumes random draws.
    private static boolean tryPetLanding(MainSyncTask task, RegionizedServer.PetLanding landing) {
        var source = landing.source();
        var runtime = landing.runtime();
        IslandRegistry.PIsland held = null, destination = null;
        Throwable failure = null;
        boolean entered = false;
        try {
            if (source == null || source.retired || PetHooks.UNKNOWN || task.joinLevel() != null || turnsToSend != null
                    || DEFERRED_TAILS.get() != null || IslandCommands.mainHoldsAnyClaim()
                    // A per-level quiesce can own the source without a global fence or a single-claim receipt.
                    || source.claimHolder == Thread.currentThread() || runtime.mainClaimsFenceActive()
                    || IslandCommands.fenceWindowHeld() || publishedForLevel(runtime.level) != runtime) return false;
            IslandCommands.mainClaim(source);
            held = source;
            // The claim wait and the admission pump may run arbitrary chunk services. Resolve the owner
            // afterwards. From here on never wait for another island while retaining the first one.
            var pet = (TamableAnimal) landing.pet();
            if (!plainPet(pet)) return false;
            if (mainClaimOwnerOf(pet) != source || !callSuccessBooleanIfHealthy(landing)
                    || mainClaimOwnerOf(pet) != source || pet.level() != runtime.level || source.retired
                    || runtime.islandOwnerOfCell(((RegionKeyed) pet).fabrolia$getRegionKey()) != source
                    || pet.portalProcess != null || pet.isPassenger() || !pet.getPassengers().isEmpty()
                    || pet.isSleeping()
                    || !(pet.getDeltaMovement().horizontalDistanceSqr() < 1) || !(pet.getBbWidth() <= 2)
                    || IslandFunctionHead.owesMainSyncPass(pet)) return false;
            var ref = pet.getOwnerReference();
            if (ref == null) return false;
            var player = runtime.level.getServer().getPlayerList().getPlayer(ref.getUUID());
            if (player == null || player.getClass() != ServerPlayer.class) return false;
            var target = mainClaimOwnerOf(player);
            if (target == null || target == source || target.domainLevel() != runtime.level
                    || !IslandCommands.tryMainClaim(target, "pet landing")) return false;
            destination = target;
            if (!PlayerTurnOwnership.currentThreadOwns(player) || player.level() != runtime.level
                    || player.isRemoved() || player.isChangingDimension() || player.hasDisconnected()
                    || player.isSleeping() || pet.getOwner() != player || pet.unableToMoveToOwner()) return false;
            if (!ownsPetLanding(runtime, target, player.blockPosition())) return false;
            // Admission has already run. Completion re-keys a successful landing before either release.
            var admitted = new MainSyncTask(pet, null, task.permit(), () -> true, () -> reindexMovedTree(pet),
                    false, false, null, task.publishedNanos());
            entered = true;
            runOneMainSync(admitted);
            return true;
        } catch (Throwable thrown) {
            failure = publishFatalAndSelectWinner(thrown);
            return false;
        } finally {
            if (destination != null) failure = IslandCommands.releaseMainClaim(destination, failure);
            if (held != null) failure = IslandCommands.releaseMainClaim(held, failure);
            if (failure != null) {
                if (!entered) failure = cancelQueuedMainSync(task, failure);
                FailStops.rethrow(failure);
            }
        }
    }

    /** Three blocks of search, the box, the collision reads around it and the step after the landing.
     *  The pet's other goals look further, so the whole halo must lie around it. A full ticket alone is not a loaded chunk. */
    static boolean ownsPetLanding(RegionizedServer runtime, IslandRegistry.PIsland target, BlockPos at) {
        var grid = runtime.regionizer().grid;
        for (int x = (at.getX() - 6) >> 4; x <= (at.getX() + 6) >> 4; x++) {
            for (int z = (at.getZ() - 6) >> 4; z <= (at.getZ() + 6) >> 4; z++) {
                long cell = grid.keyFor(x, z);
                if (!target.cells.contains(cell) || runtime.islandOwnerOfCell(cell) != target
                        || runtime.level.getChunkSource().getChunkNow(x, z) == null) return false;
            }
        }
        return true;
    }

    /** Run {@code first} and any consecutive fenced tasks behind it under one global fence. */
    private static void runFencedMainSyncs(MainSyncTask first) {
        if (first.admission() instanceof RegionizedServer.PetLanding landing && tryPetLanding(first, landing)) return;
        if (!nextSharesFence()) {
            runOneMainSync(first);
            return;
        }
        ArrayList<MainSyncTask> outer = DEFERRED_TAILS.get();
        ArrayList<MainSyncTask> tails = new ArrayList<>();
        boolean[] started = new boolean[1];
        Throwable failure = null;
        DEFERRED_TAILS.set(tails);
        try {
            AsyncIslandPlayerTicks.runFencedMainMutation("globally fenced MAIN_SYNC entity tick", () -> {
                started[0] = true;
                runTurns(() -> {
                    runOneMainSync(first);
                    while (nextSharesFence()) runOneMainSync(MAIN_SYNC.poll());
                });
            });
        } catch (Throwable thrown) {
            failure = publishFatalAndSelectWinner(thrown);
            if (!started[0]) failure = cancelQueuedMainSync(first, failure);
        } finally {
            if (outer == null) DEFERRED_TAILS.remove(); else DEFERRED_TAILS.set(outer);
        }
        if (outer != null) outer.addAll(tails);
        else failure = runDeferredTails(tails, failure);
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    private static void runOneMainSync(MainSyncTask queued) {
        Throwable failure = null;
        boolean permitStarted = false;
        boolean deferred = false;
        try {
            if (!queued.permit().beginMainSync()) {
                throw new IllegalStateException("MAIN_SYNC entry executed more than once");
            }
            permitStarted = true;
            if (queued.allIslandsFenced()) {
                AsyncIslandPlayerTicks.runFencedMainMutation(
                        "globally fenced MAIN_SYNC entity tick",
                        () -> {
                            runMainSyncEntityTask(queued);
                            reindexMovedTree(queued.entity());
                        });
            } else {
                runMainSyncEntityTask(queued);
            }
        } catch (Throwable thrown) {
            // Set before publishing so finally never defers a failed body if publishing throws.
            failure = thrown;
            failure = publishFatalAndSelectWinner(thrown);
        } finally {
            if (permitStarted) {
                ArrayList<MainSyncTask> tails = DEFERRED_TAILS.get();
                if (failure == null && tails != null) {
                    // Defer completion tails until the bucket releases its island claim (they may re-claim this
                    // island).
                    tails.add(queued);
                    deferred = true;
                } else {
                    failure = finishMainSync(queued, failure);
                }
            }
        }
        if (deferred) return;
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(
                    publishFatalAndSelectWinner(failure));
        }
    }

    /** Main-confined: MAIN_SYNC bodies of the current claimed bucket awaiting their tail. */
    private static final ThreadLocal<java.util.ArrayList<MainSyncTask>> DEFERRED_TAILS = new ThreadLocal<>();

    /** Completion (success only) then permit terminal; returns the merged failure. */
    private static Throwable finishMainSync(MainSyncTask queued, Throwable failure) {
        if (failure == null && queued.completion() != null) {
            try {
                runSuccessBodyIfHealthy(queued.completion());
            } catch (Throwable completionFailure) {
                failure = publishFatalAndSelectWinner(
                        FailStops.mergeFailureCapped(failure, completionFailure));
            }
        }
        failure = queued.permit().finish(failure);
        if (failure != null) failure = publishFatalAndSelectWinner(failure);
        return failure;
    }

    /** Run the deferred tails of one bucket after its claim was released. */
    private static Throwable runDeferredTails(ArrayList<MainSyncTask> tails, Throwable failure) {
        for (MainSyncTask task : tails) {
            try {
                failure = FailStops.mergeFailureCapped(failure, finishMainSync(task, failure));
            } catch (Throwable thrown) {
                failure = publishFatalAndSelectWinner(FailStops.mergeFailureCapped(failure, thrown));
            }
        }
        return failure;
    }

    /** Main-side island owner of an entity for bucket keying; null = no island claim needed. */
    static IslandRegistry.PIsland mainClaimOwnerOf(Entity entity) {
        if (!(entity.level() instanceof ServerLevel level)) return null;
        RegionizedServer runtime = publishedForLevel(level);
        if (runtime == null) return null;
        return runtime.islandOwnerOfChunk(entity.chunkPosition().pack());
    }

    /** Main thread only: drain every queued MAIN_SYNC entity, grouped by island. */
    /** Main-confined: entities that took a turn under the current claim. Vanilla sends after all turns of a tick. */
    private static ReferenceLinkedOpenHashSet<Entity> turnsToSend;

    private static void turnTaken(ServerLevel level, Entity entity) {
        if (turnsToSend != null) turnsToSend.add(entity);
        else IslandEntityTracking.publishAfterMainTick(level, entity);
    }

    private static void sendTurns() {
        for (Entity entity : turnsToSend) {
            if (entity.level() instanceof ServerLevel level) IslandEntityTracking.publishAfterMainTick(level, entity);
        }
        turnsToSend.clear();
    }

    /** Runs several turns of one claim, then sends them while the claim still holds. */
    private static void runTurns(Runnable turns) {
        ReferenceLinkedOpenHashSet<Entity> outer = turnsToSend;
        turnsToSend = new ReferenceLinkedOpenHashSet<>();
        try {
            turns.run();
            sendTurns();
        } finally {
            turnsToSend = outer;
        }
    }

    public static boolean drainMainSyncTicks() {
        return drainMainSyncTicks(DrainMode.COMPLETE);
    }

    /** Non-blocking variant for Main's barrier pump: serves idle islands, keeps busy ones queued. */
    public static boolean drainReadyMainSyncTicks() {
        return drainMainSyncTicks(DrainMode.READY);
    }

    /**
     * Non-blocking level-tick tail catch-up: serves idle islands and raises standing service requests for overdue busy
     * ones.
     */
    public static boolean drainOverdueMainSyncTicks() {
        return drainMainSyncTicks(DrainMode.OVERDUE);
    }

    /**
     * Safe point outside an entity phase: serves currently idle island buckets; skips inside a body, fence, or claim.
     */
    public static boolean drainMainSyncOutOfPhase() {
        if (MAIN_SYNC.isEmpty() && MainSyncService.INSTANCE.size() == 0) return false;
        if (RegionWorkerPool.currentThreadCausalOwnerOrNull() != null
                || IslandCommands.fenceWindowHeld()
                || IslandCommands.mainHoldsAnyClaim()) {
            return false;
        }
        boolean ran = drainMainSyncTicks(DrainMode.OUT_OF_PHASE);
        if (ran) runSuccessBodyIfHealthy(RegionScheduler::drainMainSafeNow);
        return ran;
    }

    private enum DrainMode { COMPLETE, READY, OVERDUE, OUT_OF_PHASE }

    /** Wait for global work before reading a late copper-golem rider's footprint. */
    private static MainSyncTask joinLateCopperTree(MainSyncTask task) {
        if (task.joinLevel() == null && task.entity().level() instanceof ServerLevel level
                && ParallelProcessor.containsCopperGolemTree(task.entity())) {
            return new MainSyncTask(task.entity(), task.vehicle(), task.permit(), task.admission(),
                    task.completion(), task.vanillaGuarded(), task.allIslandsFenced(), level, task.publishedNanos());
        }
        return task;
    }

    /** Escalate a tree whose player reaches outside its island to a fenced MAIN_SYNC task. */
    private static MainSyncTask fenceRemotePlayerState(MainSyncTask queued) {
        if (queued.allIslandsFenced()
                || !PlayerRemoteState.treeReachesOutsideIsland(queued.entity())) {
            return queued;
        }
        return queued.withAllIslandsFenced();
    }

    /** Main-confined nesting depth of MAIN_SYNC drains. */
    private static int mainSyncDrainDepth;
    // Detached fenced head prevents a nested pump from overtaking the FIFO barrier.
    private static boolean flushingBeforeMainSyncFence;

    private static boolean drainMainSyncTicks(DrainMode mode) {
        if (flushingBeforeMainSyncFence) return false;
        if (MAIN_SYNC.isEmpty()) {
            if (mainSyncDrainDepth == 0) MainSyncService.INSTANCE.clearAll();
            return false;
        }
        mainSyncDrainDepth++;
        try {
            return drainMainSyncBatched(mode);
        } finally {
            mainSyncDrainDepth--;
        }
    }

    private static boolean drainMainSyncBatched(DrainMode mode) {
        IslandBuckets<MainSyncTask> buckets = new IslandBuckets<>(
                RegionScheduler::runOneMainSync,
                RegionScheduler::cancelQueuedMainSync,
                MainSyncTask::publishedNanos,
                task -> ParallelProcessor.containsServerPlayerTick(task.entity()),
                MainSyncService.INSTANCE);
        if (mode == DrainMode.READY) {
            buckets.postponeWhile(task -> IslandFunctionHead.mainSyncPassMayEscalate(task.entity()));
        }
        boolean ran = false;
        MainSyncTask queued;
        while ((queued = MAIN_SYNC.poll()) != null) {
            try {
                queued = joinLateCopperTree(queued);
                queued = fenceRemotePlayerState(queued);
            } catch (Throwable failure) {
                buckets.abort(cancelQueuedMainSync(queued, publishFatalAndSelectWinner(failure)));
            }
            if (queued.allIslandsFenced() || queued.awaitsGlobalJoin()) {
                if (mode == DrainMode.OUT_OF_PHASE) {
                    flushingBeforeMainSyncFence = queued.joinLevel() != null;
                    try {
                        ran |= buckets.flushIdleIslands(true);
                    } finally {
                        flushingBeforeMainSyncFence = false;
                        MAIN_SYNC.addFirst(queued);
                        requeueMainSync(buckets.drainRemaining());
                    }
                    return ran;
                }
                boolean blocked = false;
                flushingBeforeMainSyncFence = queued.joinLevel() != null;
                try {
                    if (mode == DrainMode.COMPLETE) {
                        ran |= !buckets.isEmpty();
                        buckets.flush();
                    } else {
                        ran |= mode == DrainMode.OVERDUE
                                ? buckets.flushReadyRequestingService(true)
                                : buckets.flushReady();
                        blocked = !buckets.isEmpty();
                    }
                    blocked |= queued.awaitsGlobalJoin();
                } catch (Throwable thrown) {
                    // Cancel the detached fenced task's permit before rethrowing.
                    FailStops.<RuntimeException>rethrow(publishFatalAndSelectWinner(
                            cancelQueuedMainSync(queued, thrown)));
                } finally {
                    flushingBeforeMainSyncFence = false;
                }
                if (blocked) {
                    MAIN_SYNC.addFirst(queued);
                    requeueMainSync(buckets.drainRemaining());
                    return ran;
                }
                if (queued.allIslandsFenced()) {
                    runFencedMainSyncs(queued);
                    ran = true;
                } else {
                    buckets.add(mainClaimOwnerOf(queued.entity()), queued);
                }
                continue;
            }
            buckets.add(mainClaimOwnerOf(queued.entity()), queued);
        }
        switch (mode) {
            case COMPLETE -> {
                buckets.flush();
                ran = true;
            }
            case READY -> ran |= buckets.flushReady();
            case OVERDUE -> ran |= buckets.flushReadyRequestingService(false);
            case OUT_OF_PHASE -> ran |= buckets.flushIdleIslands(true);
        }
        if (mainSyncDrainDepth == 1) {
            MainSyncService.INSTANCE.reconcile(buckets.registeredOwners(), System.nanoTime());
        }
        requeueMainSync(buckets.drainRemaining());
        return ran;
    }

    private static Throwable cancelQueuedMainSync(MainSyncTask task, Throwable failure) {
        RegionWorkerPool current = pool;
        return current == null ? failure : current.cancelQueuedPermit(task.permit(), failure);
    }

    /** Put detached tasks back at the queue head in their original order. */
    private static void requeueMainSync(ArrayList<MainSyncTask> tasks) {
        for (int i = tasks.size() - 1; i >= 0; i--) MAIN_SYNC.addFirst(tasks.get(i));
    }

    /** Standing MAIN_SYNC service requests ({@code PIsland.mainSyncWanted}). */
    static final class MainSyncService extends StandingServiceRequests {
        static final MainSyncService INSTANCE = new MainSyncService();

        private MainSyncService() {
            super("MAIN_SYNC");
        }

        @Override boolean wanted(IslandRegistry.PIsland island) { return island.mainSyncWanted; }
        @Override void setWanted(IslandRegistry.PIsland island, boolean wanted) { island.mainSyncWanted = wanted; }
        @Override long since(IslandRegistry.PIsland island) { return island.mainSyncWantedSinceNanos; }
        @Override void setSince(IslandRegistry.PIsland island, long nanos) { island.mainSyncWantedSinceNanos = nanos; }
    }

    /** Standing MAIN_TRACKING service requests ({@code PIsland.mainTrackingWanted}). */
    static final class MainTrackingService extends StandingServiceRequests {
        static final MainTrackingService INSTANCE = new MainTrackingService();

        private MainTrackingService() {
            super("MAIN_TRACKING");
        }

        @Override boolean wanted(IslandRegistry.PIsland island) { return island.mainTrackingWanted; }
        @Override void setWanted(IslandRegistry.PIsland island, boolean wanted) { island.mainTrackingWanted = wanted; }
        @Override long since(IslandRegistry.PIsland island) { return island.mainTrackingWantedSinceNanos; }
        @Override void setSince(IslandRegistry.PIsland island, long nanos) { island.mainTrackingWantedSinceNanos = nanos; }
    }

    /** One kind of standing per-island service request; the flag lives on the island. */
    abstract static class StandingServiceRequests implements IslandServiceRequests {
        static final long STUCK_NANOS = 5_000_000_000L;
        private final String lane;
        private final ArrayList<IslandRegistry.PIsland> requested = new ArrayList<>();
        private long lastStuckLogNanos;

        StandingServiceRequests(String lane) {
            this.lane = lane;
        }

        abstract boolean wanted(IslandRegistry.PIsland island);
        abstract void setWanted(IslandRegistry.PIsland island, boolean wanted);
        abstract long since(IslandRegistry.PIsland island);
        abstract void setSince(IslandRegistry.PIsland island, long nanos);

        @Override
        public synchronized void request(IslandRegistry.PIsland island) {
            if (wanted(island) || island.retired) return;
            setSince(island, System.nanoTime());
            requested.add(island);
            setWanted(island, true);
        }

        @Override
        public synchronized void serviced(IslandRegistry.PIsland island) {
            if (!wanted(island)) return;
            setWanted(island, false);
            MainFallbackStats.SERVICE_STOPS.record(lane, System.nanoTime() - since(island));
            for (int i = requested.size() - 1; i >= 0; i--) {
                if (requested.get(i) == island) requested.remove(i);
            }
        }

        @Override
        public synchronized void clearAll() {
            if (requested.isEmpty()) return;
            for (IslandRegistry.PIsland island : requested) setWanted(island, false);
            requested.clear();
        }

        /** End every request whose island has no queued work (or retired); report stuck ones. */
        synchronized void reconcile(Set<IslandRegistry.PIsland> withWork, long now) {
            for (int i = requested.size() - 1; i >= 0; i--) {
                IslandRegistry.PIsland island = requested.get(i);
                if (island.retired || !withWork.contains(island)) {
                    setWanted(island, false);
                    MainFallbackStats.SERVICE_STOPS.record(lane + " (ended without work)",
                            now - since(island));
                    requested.remove(i);
                } else if (now - since(island) > STUCK_NANOS
                        && now - lastStuckLogNanos > STUCK_NANOS) {
                    lastStuckLogNanos = now;
                    LOGGER.error("[async-islands] {} service request stuck {}s — the island "
                                    + "never reached a boundary Main could claim; forensics: {}",
                            lane, (now - since(island)) / 1_000_000_000L,
                            IslandCommands.claimForensics(island));
                }
            }
        }

        synchronized int size() {
            return requested.size();
        }
    }

    /** Raises/ends standing per-island service requests for one bucket owner. */
    interface IslandServiceRequests {
        void request(IslandRegistry.PIsland island);
        void serviced(IslandRegistry.PIsland island);
        void clearAll();
    }

    private static final AtomicBoolean MAIN_SYNC_WAKE_POSTED = new AtomicBoolean();

    /** Post one idle-wait wake after an island with work for Main releases its claim. */
    public static void requestMainSyncService() {
        MinecraftServer current = server;
        if (current == null || !active) return;
        if (!MAIN_SYNC_WAKE_POSTED.compareAndSet(false, true)) return;
        try {
            current.schedule(new TickTask(current.getTickCount(), RegionScheduler::serviceMainSyncWake));
        } catch (Throwable publicationFailure) {
            MAIN_SYNC_WAKE_POSTED.set(false);
            FailStops.<RuntimeException>rethrow(publishFatalAndSelectWinner(publicationFailure));
        }
    }

    /** Serve idle islands only from the monitor-free top-level wait drain between tick phases. */
    private static void serviceMainSyncWake() {
        MAIN_SYNC_WAKE_POSTED.set(false);
        MinecraftServer current = server;
        if (!active || current == null
                || !RconCommandFenceScope.exactMonitorFreeMainTask(current)
                || !RegionalPlayerEntityTicksV2.schedulerLifecycleTransitionAllowed(current)
                || RegionWorkerPool.currentThreadCausalOwnerOrNull() != null
                || IslandCommands.fenceWindowHeld()
                || IslandCommands.mainHoldsAnyClaim()) {
            return;
        }
        try {
            drainMainSyncOutOfPhase();
            if (!IslandCommands.mainHoldsAnyClaim()) drainReadyMainTracking();
        } catch (Throwable thrown) {
            FailStops.<RuntimeException>rethrow(publishFatalAndSelectWinner(thrown));
        }
    }

    /** Main-confined island-keyed work list; runs each island's bucket under one Main claim. */
    static final class IslandBuckets<T> {
        static final long STALE_NANOS = 50_000_000L;
        static final long HEAL_AFTER_WAIT_NANOS = 50_000_000L;
        private final Consumer<T> body;
        private final BiFunction<T, Throwable, Throwable> cancel;
        private final ToLongFunction<T> publishedNanos;
        private final Predicate<T> urgent;
        private final IslandServiceRequests requests;
        private final LinkedHashMap<IslandRegistry.PIsland, ArrayDeque<T>> buckets =
                new LinkedHashMap<>();
        private final ArrayDeque<T> unclaimed = new ArrayDeque<>();
        private Predicate<T> postpone;

        IslandBuckets(Consumer<T> body,
                      BiFunction<T, Throwable, Throwable> cancel,
                      ToLongFunction<T> publishedNanos,
                      Predicate<T> urgent,
                      IslandServiceRequests requests) {
            this.body = body;
            this.cancel = cancel;
            this.publishedNanos = publishedNanos;
            this.urgent = urgent;
            this.requests = requests;
        }

        void postponeWhile(Predicate<T> test) {
            this.postpone = test;
        }

        void add(IslandRegistry.PIsland owner, T item) {
            if (owner == null) unclaimed.add(item);
            else buckets.computeIfAbsent(owner, ignored -> new ArrayDeque<>()).add(item);
        }

        boolean isEmpty() {
            return unclaimed.isEmpty() && buckets.isEmpty();
        }

        Set<IslandRegistry.PIsland> registeredOwners() {
            return buckets.keySet();
        }

        /** Pass 1 only: run what is idle now; busy islands stay registered. */
        boolean flushReady() {
            if (isEmpty()) return false;
            Throwable failure = null;
            boolean ran = false;
            try {
                ran = !unclaimed.isEmpty();
                runQueue(unclaimed);
                ran |= runIdle(false);
            } catch (Throwable thrown) {
                failure = publishFatalAndSelectWinner(thrown);
            }
            if (failure != null) abort(failure);
            return ran;
        }

        /** Run buckets of idle islands (keeping unclaimed work registered). */
        boolean flushIdleIslands(boolean ownLevel) {
            if (buckets.isEmpty()) return false;
            Throwable failure = null;
            boolean ran = false;
            try {
                ran = runIdle(ownLevel);
            } catch (Throwable thrown) {
                failure = publishFatalAndSelectWinner(thrown);
            }
            if (failure != null) abort(failure);
            return ran;
        }

        /** Non-blocking tail pass: serve idle islands, request service for overdue busy ones, then retry idle. */
        boolean flushReadyRequestingService(boolean requestAll) {
            if (requests == null) {
                throw new IllegalStateException("island bucket drain has no service-request owner");
            }
            if (isEmpty()) return false;
            Throwable failure = null;
            boolean ran = false;
            try {
                ran = !unclaimed.isEmpty();
                runQueue(unclaimed);
                ran |= runIdle(false);
                if (!buckets.isEmpty()) {
                    long now = System.nanoTime();
                    boolean raised = false;
                    for (var entry : buckets.entrySet()) {
                        if (requestAll || overdue(entry.getValue(), now)) {
                            requests.request(entry.getKey());
                            raised = true;
                        }
                    }
                    if (raised) ran |= runIdle(false);
                }
            } catch (Throwable thrown) {
                failure = publishFatalAndSelectWinner(thrown);
            }
            if (failure != null) abort(failure);
            return ran;
        }

        /** Remove and return every still-registered task in bucket order. */
        ArrayList<T> drainRemaining() {
            ArrayList<T> out = new ArrayList<>();
            for (ArrayDeque<T> queue : buckets.values()) out.addAll(queue);
            buckets.clear();
            out.addAll(unclaimed);
            unclaimed.clear();
            return out;
        }

        private boolean runIdle(boolean ownLevel) {
            boolean ran = false;
            var it = buckets.entrySet().iterator();
            while (it.hasNext()) {
                var entry = it.next();
                IslandRegistry.PIsland owner = entry.getKey();
                if (postpone != null && entry.getValue().peek() != null
                        && postpone.test(entry.getValue().peek())) continue;
                boolean inherited = inherits(owner);
                if (!inherited && !IslandCommands.tryMainClaim(owner)) continue;
                boolean complete = runBucket(owner, entry.getValue(), inherited, ownLevel);
                ran = true;
                if (complete) it.remove();
            }
            return ran;
        }

        private boolean runBucket(IslandRegistry.PIsland owner, ArrayDeque<T> queue,
                                  boolean inherited, boolean ownLevel) {
            ServerLevel phaseLevel = mainCurrentLevel;
            if (ownLevel && owner.level != null) mainCurrentLevel = owner.level;
            boolean complete;
            try {
                complete = inherited ? runQueue(queue) : runClaimed(owner, queue);
            } finally {
                if (ownLevel) mainCurrentLevel = phaseLevel;
            }
            if (complete && requests != null) requests.serviced(owner);
            return complete;
        }

        private boolean overdue(ArrayDeque<T> queue, long now) {
            if (publishedNanos != null
                    && now - publishedNanos.applyAsLong(queue.peekFirst()) > STALE_NANOS) {
                return true;
            }
            if (urgent != null) {
                for (T item : queue) {
                    if (urgent.test(item)) return true;
                }
            }
            return false;
        }

        private void abort(Throwable failure) {
            for (ArrayDeque<T> queue : buckets.values()) {
                for (T item : queue) failure = cancel.apply(item, failure);
            }
            buckets.clear();
            for (T item : unclaimed) failure = cancel.apply(item, failure);
            unclaimed.clear();
            if (requests != null) {
                try {
                    requests.clearAll();
                } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailureCapped(failure, cleanup);
                }
            }
            FailStops.<RuntimeException>rethrow(publishFatalAndSelectWinner(failure));
        }

        void flush() {
            if (isEmpty()) return;
            Throwable failure = null;
            try {
                runQueue(unclaimed);
                runIdle(false);
                if (!buckets.isEmpty()) waitForRemaining(false);
            } catch (Throwable thrown) {
                failure = publishFatalAndSelectWinner(thrown);
            }
            if (failure != null) abort(failure);
        }

        /** Announce claim interest on all remaining islands at once and serve each as soon as its unit ends. */
        private void waitForRemaining(boolean heal) {
            Set<IslandRegistry.PIsland> announced =
                    Collections.newSetFromMap(new IdentityHashMap<>());
            long waited = 0L;
            try {
                for (IslandRegistry.PIsland owner : buckets.keySet()) {
                    owner.announceClaimInterest();
                    announced.add(owner);
                }
                long spinStart = System.nanoTime();
                long waitedSince = spinStart;
                final long healFrom = spinStart + HEAL_AFTER_WAIT_NANOS;
                while (!buckets.isEmpty()) {
                    boolean progressed = false;
                    var round = buckets.entrySet().iterator();
                    while (round.hasNext()) {
                        var entry = round.next();
                        IslandRegistry.PIsland owner = entry.getKey();
                        boolean inherited = inherits(owner);
                        if (!inherited && !IslandCommands.tryMainClaim(owner)) continue;
                        long now = System.nanoTime();
                        waited += now - waitedSince;
                        waitedSince = now;
                        if (announced.remove(owner)) owner.withdrawClaimInterest();
                        runBucket(owner, entry.getValue(), inherited, false);
                        round.remove();
                        progressed = true;
                        waitedSince = System.nanoTime();
                    }
                    if (buckets.isEmpty()) break;
                    if (!progressed) {
                        throwWorkerFailureIfAny();
                        boolean routed = IslandCommands.hasRoutedPending();
                        if (!routed) {
                            for (IslandRegistry.PIsland owner : buckets.keySet()) {
                                if (owner.hasRoutedWaiter()) { routed = true; break; }
                            }
                        }
                        if (routed) {
                            IslandCommands.drainRoutedBatch();
                            continue;
                        }
                        IslandRegistry.PIsland parked = null;
                        for (IslandRegistry.PIsland owner : buckets.keySet()) {
                            parked = owner.playerOrderPark();
                            if (parked != null) break;
                        }
                        if (parked != null) {
                            // Temporarily withdraw interest so observer islands can start and release the park.
                            List<IslandRegistry.PIsland> again = new ArrayList<>(announced);
                            for (IslandRegistry.PIsland owner : again) {
                                announced.remove(owner);
                                owner.withdrawClaimInterest();
                            }
                            try {
                                PlayerTickOrder.awaitParkForMain(parked, false);
                            } finally {
                                for (IslandRegistry.PIsland owner : again) {
                                    owner.announceClaimInterest();
                                    announced.add(owner);
                                }
                            }
                            continue;
                        }
                        if (!poolRunning()) {
                            throw new IllegalStateException(
                                    "island bucket drain found retained island claims after the worker pool stopped");
                        }
                        if (System.nanoTime() - spinStart > 5_000_000_000L) {
                            spinStart = System.nanoTime();
                            for (IslandRegistry.PIsland owner : buckets.keySet()) {
                                LOGGER.error("[async-islands] island bucket drain stuck 5s — retained-claim forensics: {}",
                                        IslandCommands.claimForensics(owner));
                            }
                        }
                        if (heal) {
                            long now = System.nanoTime();
                            if (now - healFrom >= 0 || healSweepIdleFor(now) >= HEAL_AFTER_WAIT_NANOS) {
                                healColorGate();
                            }
                        }
                        IslandCommands.drainMainChunkServices();
                        LockSupport.parkNanos(20_000L);
                    }
                }
            } finally {
                for (IslandRegistry.PIsland owner : announced) owner.withdrawClaimInterest();
                MainFallbackStats.BUCKET_WAITS.record(waited);
            }
        }

        private static boolean inherits(IslandRegistry.PIsland owner) {
            if (IslandCommands.mainHolds(owner) || owner.retired) return true;
            ServerLevel level = owner.level;
            RegionizedServer runtime = level == null ? null : publishedForLevel(level);
            return runtime == null || runtime.currentThreadHoldsAllClaims()
                    || !IslandCommands.requiresMainFence(runtime);
        }

        private boolean runClaimed(IslandRegistry.PIsland owner, ArrayDeque<T> queue) {
            Throwable failure = null;
            boolean complete = false;
            ArrayList<MainSyncTask> outer = DEFERRED_TAILS.get();
            ArrayList<MainSyncTask> tails = new ArrayList<>();
            DEFERRED_TAILS.set(tails);
            try {
                try {
                    complete = runQueue(queue);
                } catch (Throwable thrown) {
                    failure = thrown;
                    failure = publishFatalAndSelectWinner(thrown);
                } finally {
                    if (outer == null) DEFERRED_TAILS.remove(); else DEFERRED_TAILS.set(outer);
                    try {
                        IslandCommands.mainRelease(owner);
                        commitSuccessIfHealthy(() -> {});
                    } catch (Throwable releaseFailure) {
                        failure = FailStops.mergeFailureCapped(failure, releaseFailure);
                        failure = publishFatalAndSelectWinner(failure);
                    }
                }
            } finally {
                if (outer != null) outer.addAll(tails);
                else failure = runDeferredTails(tails, failure);
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
            return complete;
        }

        private boolean runQueue(ArrayDeque<T> queue) {
            if (queue.isEmpty()) return true;
            runTurns(() -> {
                T item;
                while ((item = queue.peek()) != null) {
                    if (postpone != null && postpone.test(item)) return;
                    queue.poll();
                    body.accept(item);
                }
            });
            return queue.isEmpty();
        }
    }

    // Main-owned tracker publications (IslandEntityTracking.MainTrackingTask) and VanillaChunkSends.

    private static final ConcurrentLinkedDeque<MainTrackingPublication> MAIN_TRACKING =
            new ConcurrentLinkedDeque<>();
    private static final AtomicBoolean MAIN_TRACKING_DRAIN_SCHEDULED = new AtomicBoolean();

    /** A Main publication body with its abort path. */
    public interface MainTrackingPublication extends Runnable {
        IslandRegistry.PIsland claimOwner();
        void cancelUnrun();
        long publishedNanos();
    }

    /** Queue a Main-owned tracker publication for the next island-bucketed drain (never runs inline). */
    public static void publishMainTracking(MinecraftServer server, MainTrackingPublication publication) {
        MAIN_TRACKING.add(publication);
        if (MAIN_TRACKING_DRAIN_SCHEDULED.compareAndSet(false, true)) {
            server.schedule(new TickTask(server.getTickCount(), RegionScheduler::drainMainTracking));
        }
    }

    private static void drainMainTracking() {
        // Clear before draining so publications arriving mid-drain schedule a follow-up pass.
        MAIN_TRACKING_DRAIN_SCHEDULED.set(false);
        drainReadyMainTracking();
    }

    private static IslandBuckets<MainTrackingPublication> trackingBuckets() {
        return new IslandBuckets<>(
                Runnable::run,
                (publication, failure) -> {
                    try {
                        publication.cancelUnrun();
                    } catch (Throwable cleanup) {
                        return FailStops.mergeFailureCapped(failure, cleanup);
                    }
                    return failure;
                },
                MainTrackingPublication::publishedNanos, null, MainTrackingService.INSTANCE);
    }

    private static int mainTrackingDrainDepth;

    /** Main thread only: publish for every currently idle island; keep busy islands queued. */
    public static boolean drainReadyMainTracking() {
        return drainMainTracking(false);
    }

    /** Non-blocking level-tick tail catch-up: serve idle islands and request service for overdue busy ones. */
    public static boolean drainOverdueMainTracking() {
        return drainMainTracking(true);
    }

    private static boolean drainMainTracking(boolean overdue) {
        if (MAIN_TRACKING.isEmpty()) {
            if (mainTrackingDrainDepth == 0) MainTrackingService.INSTANCE.clearAll();
            return false;
        }
        IslandBuckets<MainTrackingPublication> buckets = trackingBuckets();
        MainTrackingPublication queued;
        while ((queued = MAIN_TRACKING.poll()) != null) {
            buckets.add(queued.claimOwner(), queued);
        }
        boolean ran;
        mainTrackingDrainDepth++;
        try {
            ran = overdue ? buckets.flushReadyRequestingService(false) : buckets.flushReady();
            if (mainTrackingDrainDepth == 1) {
                MainTrackingService.INSTANCE.reconcile(buckets.registeredOwners(), System.nanoTime());
            }
        } finally {
            mainTrackingDrainDepth--;
            ArrayList<MainTrackingPublication> busy = buckets.drainRemaining();
            for (int i = busy.size() - 1; i >= 0; i--) MAIN_TRACKING.addFirst(busy.get(i));
        }
        return ran;
    }

    /** Main thread only: publish everything, waiting for busy islands (exact-turn, shutdown). */
    public static void drainMainTrackingCompletely() {
        if (MAIN_TRACKING.isEmpty()) return;
        IslandBuckets<MainTrackingPublication> buckets = trackingBuckets();
        MainTrackingPublication queued;
        while ((queued = MAIN_TRACKING.poll()) != null) {
            buckets.add(queued.claimOwner(), queued);
        }
        buckets.flush();
    }

    /** Fail-stop/stop sweep: every queued publication releases its token without publishing. */
    static Throwable cancelQueuedMainTracking(Throwable failure) {
        MainTrackingPublication queued;
        while ((queued = MAIN_TRACKING.poll()) != null) {
            try {
                queued.cancelUnrun();
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailureCapped(failure, cleanup);
            }
        }
        return failure;
    }

    /** Generic submit at (level, chunk). Inline under authenticated existing ownership. */
    public static void executeAt(ServerLevel level, ChunkPos pos, Runnable task) {
        executeAt(level, pos, null, task);
    }

    private static void executeAt(ServerLevel level, ChunkPos pos, Entity entity, Runnable task) {
        if (!active) {
            FlatOwnerTasks.execute(level, pos, entity, task);
            return;
        }
        boolean exactRoot = ownsExactRootExecution(task);
        RegionizedServer rs = forLevel(level);
        if (rs == null) {
            throw new IllegalStateException(
                    "region task targeted a level outside the active scheduler generation");
        }
        // Retry once if an idle eviction retired the looked-up Region before in-lock ownsRuntime.
        for (int attempt = 0; attempt < 2; attempt++) {
            Region r = rs.regionFor(pos);
            if (exactRoot) {
                runRegionRootInlineIfHealthy(r, task);
                return;
            }
            // A held claim is execution authority: enqueueing behind it would deadlock a waiting caller.
            if (ownsCurrentContext(level, pos.getWorldPosition())) {
                runRootInlineIfHealthy(task);
                return;
            }
            // The pool picks region claim or main-safe under admissionLock; checked here, a rebase cut could slip in.
            if (enqueueRegionTask(r, task)) {
                wakeWorkers();
                return;
            }
            if (!active || PER_LEVEL.get(level) != rs) break;
            if (r.state() == RegionState.ACTIVE && rs.ownsRegion(r)) break;
        }
        throw new IllegalStateException(
                "region task rejected at the scheduler drain/retirement boundary");
    }

    static boolean shouldRunMainSafe(RegionizedServer rs, Region r) {
        if (!FabroliaConfig.useRegionColorGate()) {
            return false;
        }
        EpochDomain d = r.domain;
        // Island regions never route claim-free main-safe while async is active (or a unit is in flight).
        IslandRegistry.PIsland unitOwner = d.owner;
        if (unitOwner != null) {
            if (rs.asyncActive) {
                return false;
            }
            if (unitOwner.unitClaim.get()) {
                return false;
            }
        }
        long epoch = d.epoch;
        if (r.doneEpoch >= epoch) {
            return true;
        }
        // An orphan (born after the dispatch snapshot) must not claim: higher neighbours may already be eligible.
        return d.dispatchedEpoch == epoch && r.groupedEpoch != epoch;
    }

    public static void executeForEntity(Entity entity, Runnable task) {
        Objects.requireNonNull(entity, "entity");
        Level level;
        try {
            level = entity.level();
        } catch (Throwable unexpected) {
            Throwable winner = publishFatalAndSelectWinner(unexpected);
            FailStops.<RuntimeException>rethrow(cancelRejectedRoot(null, task, winner));
            return;
        }
        if (!(level instanceof ServerLevel sl)) {
            runRootInlineIfHealthy(task);
            return;
        }
        if (!active) {
            FlatOwnerTasks.execute(sl, null, entity, task);
            return;
        }
        executeAt(sl, entity.chunkPosition(), entity, task);
    }

    public static void wakeWorkers() {
        if (pool != null) pool.wakeAll();
    }

    /** Unpark up to {@code k} parked workers (see {@link RegionWorkerPool#wake}). */
    public static void wakeWorkers(int k) {
        RegionWorkerPool p = pool;
        if (p != null) p.wake(k);
    }

    /** Approximate diagnostic snapshot from a single pool generation. */
    public static String workerActivity() {
        RegionWorkerPool current;
        synchronized (LIFECYCLE_LOCK) {
            current = active ? pool : null;
        }
        return current == null ? "readySteals=0, unitResumes=0, remoteCalculations=0, "
                + "sensorSorts=0, remoteSensorRuns=0, remoteTrackerRuns=0"
                : current.workerActivity();
    }

    @FunctionalInterface
    public interface IntRangeTask {
        void run(int fromInclusive, int toExclusive);
    }

    /** Push a region onto the worker pool's ready-queue (O(1) claim path). */
    public static void enqueueReady(Region r) {
        RegionizedServer owner = PER_LEVEL.get(r.level);
        if (owner == null || !owner.ownsRegion(r)) {
            throw new IllegalStateException("stale region ready task crossed scheduler generation");
        }
        RegionWorkerPool p = pool;
        if (p == null || !p.enqueueReady(r)) {
            throw new IllegalStateException("region ready task rejected by worker-pool lifecycle");
        }
    }

    /** Ready publication for a region that may retire concurrently; returns false if no longer ACTIVE/owned. */
    static boolean tryRearmReady(Region r, EpochDomain source, long sourceEpoch) {
        RegionizedServer owner = PER_LEVEL.get(r.level);
        if (owner == null) {
            throw new IllegalStateException("stale region ready task crossed scheduler generation");
        }
        if (r.state() != RegionState.ACTIVE || !owner.ownsRegion(r)) return false;
        RegionWorkerPool p = pool;
        if (p != null && p.rearmReady(r, source, sourceEpoch)) return true;
        if (r.state() != RegionState.ACTIVE || !owner.ownsRegion(r)) return false;
        throw new IllegalStateException("region ready task rejected by worker-pool lifecycle");
    }

    /** Atomically publish a region task and its ready-lane signal. */
    public static boolean enqueueRegionTask(Region region, Runnable task) {
        if (ownsExactRootExecution(task)) {
            runRegionRootInlineIfHealthy(region, task);
            return true;
        }
        RegionizedServer owner = PER_LEVEL.get(region.level);
        if (owner == null || !owner.ownsRegion(region)) return false;
        RegionWorkerPool p = pool;
        if (p == null || !p.enqueueRegionTask(region, task)) return false;
        p.wake(1);
        return true;
    }

    /** Final generation/identity check executed inside Region admission. */
    static boolean ownsRuntime(RegionWorkerPool expectedPool, Region region) {
        if (!active || pool != expectedPool || region == null
                || region.state() != RegionState.ACTIVE) return false;
        RegionizedServer owner = PER_LEVEL.get(region.level);
        return owner != null && owner.ownsRegion(region);
    }

    /**
     * Attach a failure cancellation terminal to a root; guaranteed to invoke either body or cancellation at most once.
     */
    public static Runnable cancellableRoot(Runnable body, Consumer<Throwable> cancellation) {
        if (body == null || cancellation == null) throw new NullPointerException();
        return new FailureCancellableRoot(body, cancellation);
    }

    private static final class FailureCancellableRoot
            implements Runnable, RegionTaskFanIn.CancellableQueueEntry {
        private static final int QUEUED = 0;
        private static final int RUNNING = 1;
        private static final int TERMINAL = 2;
        private static final int CANCELLED = 3;

        private final Runnable body;
        private final Consumer<Throwable> cancellation;
        private final AtomicInteger state = new AtomicInteger(QUEUED);

        private FailureCancellableRoot(Runnable body, Consumer<Throwable> cancellation) {
            this.body = body;
            this.cancellation = cancellation;
        }

        @Override
        public void run() {
            if (!state.compareAndSet(QUEUED, RUNNING)) {
                if (state.get() == CANCELLED) return;
                throw new IllegalStateException("cancellable root executed more than once");
            }
            Throwable failure = null;
            try {
                body.run();
                throwWorkerFailureIfAny();
            } catch (Throwable thrown) {
                // Select W before exposing TERMINAL so failed-generation sweep never sees healthy state during unwind.
                failure = publishFatalAndSelectWinner(thrown);
            } finally {
                state.set(TERMINAL);
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }

        @Override
        public void cancelQueuedBeforeStart() {
            cancelQueuedBeforeStartWithFailure(new CancellationException(
                    "queued region root cancelled before execution"));
        }

        @Override
        public void cancelQueuedBeforeStartWithFailure(Throwable primary) {
            if (!state.compareAndSet(QUEUED, CANCELLED)) return;
            cancellation.accept(primary != null ? primary : new CancellationException(
                    "queued region root cancelled before execution"));
        }
    }

    static Throwable cancelRejectedRoot(RegionWorkerPool owner, Runnable task, Throwable primary) {
        if (owner != null) return owner.cancelQueuedEntry(task, primary);
        Throwable failure = primary;
        if (task instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
            try {
                cancellable.cancelQueuedBeforeStartWithFailure(primary);
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailureCapped(failure, cleanup);
            }
        }
        return failure;
    }

    /** Inline roots still need the same atomic W-vs-entry cut as queued roots. */
    static void runRootInlineIfHealthy(Runnable task) {
        try {
            runSuccessBodyIfHealthy(task);
        } catch (Throwable failure) {
            FailStops.<RuntimeException>rethrow(
                    cancelRejectedRoot(pool, task, failure));
        }
    }

    /** Open an explicit region lifetime witness around an inline root under the exact player turn. */
    private static void runRegionRootInlineIfHealthy(Region region, Runnable task) {
        boolean receiptOpen = false;
        boolean bodyAdmissionAttempted = false;
        Throwable failure = null;
        try {
            synchronized (region.admissionLock) {
                RegionizedServer owner = PER_LEVEL.get(region.level);
                if (!active || owner == null || !owner.ownsRegion(region)) {
                    throw new IllegalStateException(
                            "exact region root lost its scheduler runtime");
                }
                EpochDomain domain = region.domain;
                long epoch = domain == null ? Long.MIN_VALUE : domain.epoch;
                if (!region.tryOpenMainSafeBodyTransaction(domain, epoch)) {
                    throw new IllegalStateException(
                            "exact region root crossed a domain-rebase cut");
                }
                receiptOpen = true;
            }
            bodyAdmissionAttempted = true;
            runRootInlineIfHealthy(task);
        } catch (Throwable primary) {
            failure = publishFatalAndSelectWinner(primary);
        }
        if (receiptOpen) {
            try {
                region.finishClaimTransaction();
            } catch (Throwable cleanup) {
                failure = publishFatalAndSelectWinner(
                        FailStops.mergeFailureCapped(failure, cleanup));
            }
        }
        if (failure != null) {
            if (!bodyAdmissionAttempted) {
                failure = cancelRejectedRoot(pool, task, failure);
            }
            FailStops.<RuntimeException>rethrow(
                    publishFatalAndSelectWinner(failure));
        }
    }

    private static boolean ownsExactRootExecution(Runnable task) {
        try {
            return ownsExactExecutionTurn();
        } catch (Throwable failure) {
            FailStops.<RuntimeException>rethrow(
                    cancelRejectedRoot(pool, task, failure));
            return false;
        }
    }

    /** Submit an unaddressed callback for a later exclusive physical-Main turn. */
    public static void enqueueGlobal(Runnable task) {
        FlatOwnerTasks.postUnaddressed(task);
    }

    /** Internal dispatch groups manage their own regions/slices and join within the phase. */
    static void enqueueOwnedGroup(Runnable task) {
        if (ownsExactRootExecution(task)) {
            runRootInlineIfHealthy(task);
            return;
        }
        RegionWorkerPool p = pool;
        if (p != null && p.enqueueGlobal(task)) return;
        Throwable failure = p == null ? workerFailureOrNull() : p.fatalFailureOrNull();
        if (failure == null) {
            failure = new IllegalStateException(
                    "global region task rejected by worker-pool lifecycle");
        }
        FailStops.<RuntimeException>rethrow(cancelRejectedRoot(p, task, failure));
    }

    /** Submit a physical-Main-only body; runs inline when already on physical Main. */
    public static void enqueueGlobalMainOnly(Runnable task) {
        MinecraftServer current = server;
        if (RegionalPlayerEntityTicksV2.isPhysicalServerThread(current)) {
            runRootInlineIfHealthy(task);
            return;
        }
        RegionWorkerPool p = pool;
        if (p != null && p.enqueueGlobalMainOnly(task)) return;
        Throwable fatal = p == null ? workerFailureOrNull() : p.fatalFailureOrNull();
        if (fatal != null) {
            FailStops.<RuntimeException>rethrow(
                    cancelRejectedRoot(p, task, fatal));
        }
        Throwable rejection = new IllegalStateException(
                !active || p == null || p.isTerminated()
                        ? "main-only task submitted off-main after scheduler termination"
                        : "main-only task rejected at worker-pool drain boundary");
        FailStops.<RuntimeException>rethrow(
                cancelRejectedRoot(p, task, rejection));
    }

    /** Publish a physical-Main body to the main-only lane without running inline even from Main. */
    public static void enqueueMainOnlyLater(Runnable task) {
        RegionWorkerPool p = pool;
        if (p != null && p.enqueueGlobalMainOnly(task)) return;
        Throwable fatal = p == null ? workerFailureOrNull() : p.fatalFailureOrNull();
        Throwable rejection = fatal != null ? fatal
                : new IllegalStateException("main-only task rejected: no live worker pool");
        FailStops.<RuntimeException>rethrow(cancelRejectedRoot(p, task, rejection));
    }

    /** Generation-bound island-unit publication; returns false only when {@code expected} left admission. */
    static boolean enqueueUnit(RegionizedServer expected, Runnable task) {
        if (task == null) throw new NullPointerException("task");

        if (ownsExactExecutionTurn()) {
            synchronized (LIFECYCLE_LOCK) {
                if (!acceptsUnitForLocked(expected)) return false;
            }
            runRootInlineIfHealthy(task);
            return true;
        }

        synchronized (LIFECYCLE_LOCK) {
            if (!acceptsUnitForLocked(expected)) return false;
            RegionWorkerPool expectedPool = pool;
            if (expectedPool.enqueueUnit(task)) return true;
            Throwable failure = expectedPool.fatalFailureOrNull();
            if (failure == null) {
                failure = new IllegalStateException(
                        "current island runtime rejected a unit publication");
            }
            failure = expectedPool.publishAndSelectFatal(failure);
            FailStops.<RuntimeException>rethrow(
                    cancelRejectedRoot(expectedPool, task, failure));
            return false;
        }
    }

    static RegionWorkerPool.RetainedUnit retainUnit(
            RegionizedServer expected, Runnable poll, Consumer<Throwable> abort) {
        synchronized (LIFECYCLE_LOCK) {
            RegionWorkerPool current = pool;
            if (current == null || PER_LEVEL.get(expected.level) != expected) {
                throw new IllegalStateException("retained island continuation crossed scheduler generation");
            }
            return current.retainUnit(poll, abort);
        }
    }

    /** Return the async level owning this LevelTicks instance, or null if not an async lane. */
    public static RegionizedServer forTicksInstance(Object scheduler) {
        if (!active) return null;
        for (RegionizedServer rs : PER_LEVEL.values()) {
            if (rs.asyncActive
                    && (rs.blockTicksAccess == scheduler || rs.fluidTicksAccess == scheduler)) {
                return rs;
            }
        }
        return null;
    }

    /** Shared predicate for whether async island mode is configured and unfailed. */
    static boolean asyncModeWantedAtLevelHead() {
        return !FabroliaConfig.asyncFailClosedTripped
                && FabroliaConfig.regionEventScheduler
                && FabroliaConfig.useRegionColorGate()
                && FabroliaConfig.enableRegionThreading
                && !FabroliaConfig.disabled;
    }

    private static volatile boolean asyncLive;

    public static boolean asyncLive() {
        return asyncLive;
    }

    static void updateAsyncLive() {
        asyncLive = anyAsyncActive();
    }

    /** Snapshot of currently active async levels. */
    public static List<RegionizedServer> allAsync() {
        if (!active) return Collections.emptyList();
        ArrayList<RegionizedServer> out = new ArrayList<>(2);
        for (RegionizedServer rs : PER_LEVEL.values()) {
            if (rs.asyncActive) out.add(rs);
        }
        return out;
    }

    /** True if any level currently runs async islands. */
    public static boolean anyAsyncActive() {
        if (!active) return false;
        for (RegionizedServer rs : PER_LEVEL.values()) {
            if (rs.asyncActive) return true;
        }
        return false;
    }

    /** True while the worker pool is alive. */
    public static boolean poolRunning() {
        RegionWorkerPool p = pool;
        return p != null && p.isRunning();
    }

    /** True while the live region generation still admits ordinary roots. */
    public static boolean admitsRoots() {
        RegionWorkerPool p = pool;
        return p != null && p.admitsRoots();
    }

    /** True when the calling thread is the coordinator currently running {@code owner}'s unit. */
    public static boolean isOwningCoordinator(IslandRegistry.PIsland owner) {
        return Thread.currentThread() instanceof RegionWorkerThread w
                && w.currentDomain != null && w.currentDomain.owner == owner;
    }

    /** Cold-path ownership check across live island claims (covers non-worker claim holders). */
    static boolean currentThreadHoldsLiveIslandClaim() {
        Thread current = Thread.currentThread();
        for (RegionizedServer runtime : PER_LEVEL.values()) {
            for (IslandRegistry.PIsland island : runtime.islandRegistry.identitySnapshot()) {
                if (island.unitClaim.get() && island.claimHolder == current) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Pump global/Main-safe dependencies without taking unrelated ready work while holding an island claim. */
    static boolean workerHelpBarrierDependenciesOnce() {
        RegionWorkerPool p = pool;
        return p != null
                && Thread.currentThread() instanceof RegionWorkerThread me
                && p.workBarrierDependenciesOnce(me);
    }

    /** Owner-first entity-barrier step inside an already-published dispatch obligation. */
    static boolean workerHelpOwnEntityOnce(
            Region region,
            EpochDomain.EntityDispatchPublication publication,
            long epoch) {
        RegionWorkerPool p = pool;
        if (p == null || !(Thread.currentThread() instanceof RegionWorkerThread me)) {
            return false;
        }
        return p.helpAcceptedEntityRegion(me, region, publication, epoch);
    }

    /** Barrier-pump step; physical Main consumes only explicit Main lanes. */
    public static boolean stealOneRegionTask() {
        RegionWorkerPool p = pool;
        MinecraftServer current = server;
        boolean physicalMain = RegionalPlayerEntityTicksV2
                .isPhysicalServerThread(current);
        return p != null && p.stealOne(physicalMain);
    }

    /** Main waits: see {@link RegionWorkerPool#callSpareIfAllWorkersHoldUnits}. */
    public static void callSpareWorker() {
        RegionWorkerPool p = pool;
        if (p != null) p.callSpareIfAllWorkersHoldUnits();
    }

    /** Surface an off-thread tick failure unchanged on the current caller. */
    public static void throwWorkerFailureIfAny() {
        Throwable failure = workerFailureOrNull();
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Non-throwing read used to suppress success-only tails after a peer selected W. */
    public static Throwable workerFailureOrNull() {
        RegionWorkerPool p = pool;
        if (p == null) p = transitionPool;
        Throwable failure = p == null ? null : p.fatalFailureOrNull();
        return failure != null ? failure : orphanFatalFailure;
    }

    /** The level whose island tick failed first; null when nothing failed or the failure came from elsewhere. */
    static ServerLevel failedLevelOrNull() {
        RegionWorkerPool p = pool;
        if (p == null) p = transitionPool;
        return p == null ? null : p.failedLevelOrNull();
    }

    /** Accept a prepared success publication only if no fatal winner linearized first. */
    public static void commitSuccessIfHealthy(Runnable commit) {
        if (commit == null) throw new NullPointerException("commit");
        RegionWorkerPool causalOwner =
                RegionWorkerPool.currentThreadCausalOwnerOrNull();
        if (causalOwner != null) {
            causalOwner.commitSuccessIfHealthy(commit);
            return;
        }
        synchronized (LIFECYCLE_LOCK) {
            RegionWorkerPool p = failureGateLocked();
            if (p != null) {
                p.commitSuccessIfHealthy(commit);
                return;
            }
            Throwable failure = orphanFatalFailure;
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
            try {
                commit.run();
                return;
            } catch (Throwable thrown) {
                if (orphanFatalFailure == null && !finalSave) orphanFatalFailure = thrown;
                FailStops.<RuntimeException>rethrow(orphanFatalFailure != null ? orphanFatalFailure : thrown);
            }
        }
    }

    /**
     * Select the body gate and, when no live pool admission is required, linearize
     * logical entry directly (including post-join persistence while the terminated
     * generation remains the failure authority). Finish via {@link #finishNoPoolSuccessBody(Throwable)}.
     */
    private static RegionWorkerPool beginSuccessBodyIfHealthy() {
        synchronized (LIFECYCLE_LOCK) {
            RegionWorkerPool current = failureGateLocked();
            if (current != null) {
                if (lifecycleState == LifecycleState.STOPPING
                        && lifecycleOwner == Thread.currentThread()
                        && current.isTerminated()) {
                    current.commitSuccessIfHealthy(() -> {});
                    return null;
                }
                return current;
            }
            Throwable failure = orphanFatalFailure;
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
            return null;
        }
    }

    /**
     * Terminal edge for a directly admitted body; commits against whichever gate is current now.
     */
    private static Throwable finishNoPoolSuccessBody(Throwable primary) {
        synchronized (LIFECYCLE_LOCK) {
            if (primary != null) return publishFatalAndSelectWinner(primary);
            RegionWorkerPool current = failureGateLocked();
            if (current != null) {
                try {
                    current.commitSuccessIfHealthy(() -> {});
                    return null;
                } catch (Throwable failure) {
                    return failure;
                }
            }
            return orphanFatalFailure;
        }
    }

    /** Run one fallible stage only if it wins entry before the generation's first fatal failure. */
    public static void runSuccessBodyIfHealthy(Runnable body) {
        if (body == null) throw new NullPointerException("body");
        RegionWorkerPool causalOwner =
                RegionWorkerPool.currentThreadCausalOwnerOrNull();
        if (causalOwner != null) {
            causalOwner.runSuccessBodyIfHealthy(body);
            return;
        }
        RegionWorkerPool p = beginSuccessBodyIfHealthy();
        if (p != null) {
            p.runSuccessBodyIfHealthy(body);
            return;
        }
        Throwable failure = null;
        try {
            body.run();
        } catch (Throwable thrown) {
            failure = thrown;
        }
        failure = finishNoPoolSuccessBody(failure);
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Runs {@code WorldBorder.tick()}; fences all islands on the single tick that ends a move. */
    public static void admitWorldBorderTick(WorldBorder border, Runnable tick) {
        // The end of a move empties Lithium's WorldBorderPositionListenerMulti map while islands register in it.
        if (border.getStatus() != BorderStatus.STATIONARY && border.getLerpTime() <= 1L) {
            AsyncIslandPlayerTicks.runFencedMainMutation("the end of a border move", tick);
            return;
        }
        runSuccessBodyIfHealthy(tick);
    }

    /** Allocation-free boolean form of {@link #runSuccessBodyIfHealthy(Runnable)}. */
    public static boolean callSuccessBooleanIfHealthy(BooleanSupplier body) {
        if (body == null) throw new NullPointerException("body");
        RegionWorkerPool causalOwner =
                RegionWorkerPool.currentThreadCausalOwnerOrNull();
        if (causalOwner != null) {
            return causalOwner.callSuccessBooleanIfHealthy(body);
        }
        RegionWorkerPool p = beginSuccessBodyIfHealthy();
        if (p != null) return p.callSuccessBooleanIfHealthy(body);
        Throwable failure = null;
        boolean result;
        try {
            result = body.getAsBoolean();
        } catch (Throwable thrown) {
            failure = thrown;
            result = false;
        }
        failure = finishNoPoolSuccessBody(failure);
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        return result;
    }

    /**
     * Publish a failure caught by a Fabrolia physical-Main task into the first-wins crash slot.
     */
    public static void publishFatalFailure(Throwable failure) {
        if (failure == null) throw new NullPointerException("failure");
        synchronized (LIFECYCLE_LOCK) {
            RegionWorkerPool p = failureGateLocked();
            if (p != null) {
                p.publishFatalFailure(failure);
            } else if (orphanFatalFailure == null && !finalSave) {
                orphanFatalFailure = failure;
            }
        }
    }

    /** F2b: registration-time cell stamp for the persistent BE index (not gated on {@code active}). */
    public static void onBlockEntityTickerAdded(Level level, TickingBlockEntity ticker) {
        if (!(level instanceof ServerLevel sl)) return;
        // Record before PER_LEVEL lookup: a sleeping delegate (e.g. Lithium) may drop getPos() later.
        BlockPos pos = ticker.getPos();
        if (pos != null) {
            BLOCK_ENTITY_TICKER_POSITIONS.remember(ticker, pos.immutable());
        }
        RegionizedServer rs = PER_LEVEL.get(sl);
        if (rs != null) rs.stashPendingBeAdd(ticker);
    }

    /** Resolve a wrapper's current position, falling back to its registration-time position. */
    static BlockPos resolveBlockEntityTickerPosition(TickingBlockEntity ticker) {
        return BLOCK_ENTITY_TICKER_POSITIONS.resolve(ticker, ticker.getPos());
    }

    /** Drain worker-safe roots; physical Main additionally drains its exclusive lane. */
    public static void drainMainSafeNow() {
        RegionWorkerPool p = pool;
        MinecraftServer current = server;
        boolean physicalMain = RegionalPlayerEntityTicksV2
                .isPhysicalServerThread(current);
        if (p != null) p.drainMainSafeAll(physicalMain);
    }

    static boolean pollMainTicketRequest() {
        RegionWorkerPool p = pool;
        return p != null && p.pollMainTicketRequest();
    }

    /** See {@link RegionWorkerPool#drainMainOnlyBefore}. */
    static void drainMainOnlyBefore(long tick, IslandRegistry.PIsland island) {
        RegionWorkerPool p = pool;
        if (p != null) p.drainMainOnlyBefore(tick, island);
    }

    private static long lastHealNanos;
    private static long healIntervalNanos = 2_000_000L;
    private static long lastFullHealNanos;
    static final long FULL_HEAL_INTERVAL_NANOS = 1_000_000_000L;
    static final long STRANDED_SIGHTING_WINDOW_NANOS = 100_000_000L;
    static final long FULL_SWEEP_SIGHTING_WINDOW_NANOS = 2 * FULL_HEAL_INTERVAL_NANOS;
    static final long STALE_CLAIM_MIN_AGE_NANOS = 1_000_000_000L;

    /** Reset Main's heal backoff at a new global-domain entity dispatch. */
    static void resetHealBackoff() {
        MinecraftServer current = server;
        if (current != null && current.isSameThread()) healIntervalNanos = 2_000_000L;
    }

    /** Main thread: how long since the last admitted heal sweep began. */
    static long healSweepIdleFor(long now) {
        return now - lastHealNanos;
    }

    /** Completes regions born mid-tick: they are in no group, and one stale lower color blocks all its dependents. */
    public static void healColorGate() {
        if (!active || !FabroliaConfig.useRegionColorGate()) return;
        runSuccessBodyIfHealthy(RegionScheduler::healColorGateEntered);
    }

    private static void healColorGateEntered() {
        if (!active || !FabroliaConfig.useRegionColorGate()) return;
        throwWorkerFailureIfAny();
        long now = System.nanoTime();
        if (now - lastHealNanos < healIntervalNanos) return;
        lastHealNanos = now;
        boolean full = now - lastFullHealNanos >= FULL_HEAL_INTERVAL_NANOS;
        if (full) lastFullHealNanos = now;
        boolean effect = false;
        for (RegionizedServer rs : PER_LEVEL.values()) {
            throwWorkerFailureIfAny();
            if (full) {
                var regions = rs.healSnapshot(now);
                for (int i = 0, n = regions.size(); i < n; i++) {
                    throwWorkerFailureIfAny();
                    if (healRegion(rs, regions.get(i), now, FULL_SWEEP_SIGHTING_WINDOW_NANOS)) effect = true;
                }
            } else {
                if (healDomainScope(rs, rs.globalDomain, now)) effect = true;
            }
        }
        throwWorkerFailureIfAny();
        healIntervalNanos = effect ? 2_000_000L : Math.min(healIntervalNanos << 1, 16_000_000L);
    }

    /** Frequent heal pass over one global domain's dispatch members and their not-yet-done neighbours. */
    private static boolean healDomainScope(RegionizedServer rs, EpochDomain d, long now) {
        if (d == null) return false;
        long epoch = d.epoch;
        if (d.dispatchedEpoch != epoch) return false;
        if (d.owner != null) return false;
        List<Region> scope = d.healScope;
        boolean effect = false;
        Set<Region> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Region> frontier = new ArrayDeque<>();
        for (int i = 0, n = scope.size(); i < n; i++) {
            throwWorkerFailureIfAny();
            Region member = scope.get(i);
            visited.add(member);
            if (healRegion(rs, member, now, STRANDED_SIGHTING_WINDOW_NANOS)) effect = true;
            frontier.add(member);
        }
        ThreadedRegionizer reg = rs.regionizer();
        Region m;
        while ((m = frontier.poll()) != null) {
            int rx = (int) m.gridKey;
            int rz = (int) (m.gridKey >>> 32);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    throwWorkerFailureIfAny();
                    if (dx == 0 && dz == 0) continue;
                    Region nb = reg.peekByGridKey(
                            ((rx + dx) & 0xFFFFFFFFL) | (((long) (rz + dz) & 0xFFFFFFFFL) << 32));
                    if (nb == null || nb.domain != d || nb.state() != RegionState.ACTIVE
                            || nb.doneEpoch >= epoch || nb.groupedEpoch == epoch
                            || !visited.add(nb)) {
                        continue;
                    }
                    if (healRegion(rs, nb, now, STRANDED_SIGHTING_WINDOW_NANOS)) effect = true;
                    if (!nb.hasSealedDone(epoch) && nb.doneEpoch < epoch) frontier.add(nb);
                }
            }
        }
        return effect;
    }

    /**
     * Heal one region in its own timeline; returns true only on a real rescue (orphan seal, re-arm, dead-holder
     * recovery).
     */
    private static boolean healRegion(RegionizedServer rs, Region r, long now,
                                      long sightingWindowNanos) {
        boolean effect = false;
        if (r.state() != RegionState.ACTIVE) return false;
        EpochDomain d = r.domain;
        long epoch = d.epoch;
        if (d.dispatchedEpoch != epoch) return false;
        boolean wasSealedDone = r.hasSealedDone(epoch);
        ColorGate.tryMarkDone(r, rs);
        // A grouped region is completed by its worker; only an ungrouped seal is a rescue.
        if (!wasSealedDone && r.hasSealedDone(epoch) && r.groupedEpoch != epoch) effect = true;
        // Re-arm eligible queue-only work after two consecutive unwitnessed sightings.
        if (r.currentWorker() == null
                && !r.queue().isEmpty()
                && ColorGate.inUnitWindow(r, rs)) {
            if (now - r.strandedQueueSeenNanos > sightingWindowNanos) {
                r.strandedQueueSightings = 0;
            }
            r.strandedQueueSeenNanos = now;
            if (r.strandedQueueSightings++ >= 1) {
                r.strandedQueueSightings = 0;
                enqueueReady(r);
                wakeWorkers(1);
                effect = true;
            }
        } else {
            r.strandedQueueSightings = 0;
        }
        // Dead or retained claims: only one acquisition (same claimSeq) seen outside any body repeatedly counts.
        Region.ClaimSnapshot claim = r.snapshotClaim();
        Thread holder = claim == null ? null : claim.holder();
        Region published = holder instanceof RegionWorkerThread w0 ? w0.currentRegion : r;
        if (claim == null || holder != r.currentWorker() || claim.seq() != r.claimSeq) {
            r.staleClaimSightings = 0;
            r.staleClaimSeqSeen = -1L;
            r.staleClaimGenSeen = -1L;
        } else if (holder instanceof RegionWorkerThread hw && published != r) {
            // Only dead holders are force-released; live holders are only logged so a region can never double-run.
            if (!holder.isAlive()) {
                LOGGER.error("[event-sched] DEAD WORKER CLAIM on region {} ({}): holder {} terminated "
                        + "without releasing (queue={}) — force-releasing and re-arming",
                        Long.toHexString(r.gridKey), r.level.dimension().identifier(),
                        holder.getName(), r.queue().size());
                r.staleClaimSightings = 0;
                r.staleClaimSeqSeen = -1L;
                r.staleClaimGenSeen = -1L;
                ((RegionWorkerThread) holder).currentRegion = null;
                r.stampRelease("heal-dead");
                r.release(holder);
                try {
                    if (!r.queue().isEmpty()) {
                        enqueueReady(r);
                        wakeWorkers(1);
                    }
                    ColorGate.tryMarkDone(r, rs);
                } finally {
                    r.finishClaimTransaction();
                }
                effect = true;
            } else if (claim.inBody()) {
                r.staleClaimSightings = 0;
                r.staleClaimSeqSeen = -1L;
                r.staleClaimGenSeen = -1L;
            } else if (r.staleClaimSeqSeen != claim.seq() || r.staleClaimGenSeen != claim.gen()) {
                r.staleClaimSeqSeen = claim.seq();
                r.staleClaimGenSeen = claim.gen();
                r.staleClaimFirstSeenNanos = now;
                r.staleClaimSightings = 1;
            } else if (++r.staleClaimSightings >= 3
                    && now - r.staleClaimFirstSeenNanos >= STALE_CLAIM_MIN_AGE_NANOS
                    && now - lastStaleClaimLogNanos > 10_000_000_000L) {
                StackTraceElement[] hs = holder.getStackTrace();
                if (holder == r.currentWorker() && claim.seq() == r.claimSeq) {
                    lastStaleClaimLogNanos = now;
                    StringBuilder sb = new StringBuilder();
                    for (int si = 0; si < Math.min(hs.length, 14); si++) {
                        sb.append("\n      at ").append(hs[si]);
                    }
                    String ledger = claim.stamped()
                            ? "acquired via '" + claim.acquirePath() + "' (gen=" + claim.gen() + ") "
                                    + (now - claim.acquiredNanos()) / 1_000_000L
                                    + "ms ago, release stamped via '" + claim.releasePath()
                                    + "' but never released"
                            : "never stamped, so it entered no claim body (last stamped claim: gen="
                                    + claim.gen() + " via '" + claim.acquirePath()
                                    + "', released via '" + claim.releasePath() + "')";
                    LOGGER.error("[event-sched] RETAINED CLAIM on region {} ({}): holder {} keeps acquisition #{} "
                            + "outside any claim body for {}ms over {} sightings: {} "
                            + "(holderRegion={} holderDomain={} queue={}). "
                            + "Holder stack, sampled after the last sighting:{}",
                            Long.toHexString(r.gridKey), r.level.dimension().identifier(),
                            holder.getName(), claim.seq(),
                            (now - r.staleClaimFirstSeenNanos) / 1_000_000L,
                            r.staleClaimSightings, ledger,
                            published == null ? "-" : Long.toHexString(published.gridKey),
                            hw.currentDomain == null || hw.currentDomain.owner == null
                                    ? "-" : ("island#" + hw.currentDomain.owner.id),
                            r.queue().size(),
                            sb);
                }
            }
        } else {
            r.staleClaimSightings = 0;
            r.staleClaimSeqSeen = -1L;
            r.staleClaimGenSeen = -1L;
        }
        return effect;
    }

    private static long lastStaleClaimLogNanos;

    /** Region workers count as server execution threads. */
    public static boolean isRegionWorker(Thread t) {
        return t instanceof RegionWorkerThread;
    }
}
