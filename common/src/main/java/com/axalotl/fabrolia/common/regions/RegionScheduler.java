package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBuffer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import com.axalotl.fabrolia.common.ParallelProcessor;

/**
 * Top-level region scheduler. Lifecycle tied to {@link MinecraftServer}: started
 * in SERVER_STARTING after {@link ParallelProcessor#setServer},
 * stopped in SERVER_STOPPING.
 *
 * <p>Gated by {@link FabroliaConfig#enableRegionThreading} — when off, the scheduler stays
 * dormant, the entity index is not maintained, and ServerLevelMixin takes the chunked
 * fabrolia-pool path. Runtime toggle re-bootstraps the index from EntityTickList.
 *
 * <p>Region-owned surface: {@link #dispatchPreEntityWork(ServerLevel)} submits one
 * task per non-empty region over the region's own entity set; the caller barriers on the
 * returned future. Index maintenance flows through {@link #onEntityAdd}/{@link #onEntityRemove}
 * (EntityTickListMixin) and lazy cross-cell moves in RegionizedServer.tickOwned.
 */
public final class RegionScheduler {

    /** The level main is currently ticking (source-domain resolution for
     *  main-thread cross-dimension teleports). Main thread writes only. */
    public static volatile net.minecraft.server.level.ServerLevel mainCurrentLevel;

    private static final Logger LOGGER = LoggerFactory.getLogger(RegionScheduler.class);

    private RegionScheduler() {}

    private static volatile MinecraftServer server;
    private static volatile RegionWorkerPool pool;
    /** Startup failure/admission authority before the runtime is scheduler-visible. */
    private static volatile RegionWorkerPool transitionPool;

    private static volatile RegionGrid grid;
    private static final Map<ServerLevel, RegionizedServer> PER_LEVEL = new ConcurrentHashMap<>();
    /** Levels that {@link #dropRemovedLevels} has let go of. Whatever still asks for one gets a runtime that goes again. */
    private static final Set<ServerLevel> DROPPED_LEVELS =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    /** Physical Main only: it repeats the post-tick boundary right now ({@link #repeatPostTickBoundary}). */
    private static boolean boundaryRepeat;
    /**
     * Stable BE-wrapper positions (2026-08-21 universal-crafter incident).
     * Lithium's fully sleeping delegate reports {@code getPos()==null}; this
     * registration stamp survives regions-off and lets the next bulk rebuild
     * distinguish that sleeper from a genuinely positionless ticker.
     */
    private static final BlockEntityTickerPositionIndex<TickingBlockEntity, BlockPos>
            BLOCK_ENTITY_TICKER_POSITIONS = new BlockEntityTickerPositionIndex<>();
    private static volatile boolean active;
    private static volatile boolean accepting;
    /** Short scheduler lifecycle lock.  It is never held while joining a worker. */
    private static final Object LIFECYCLE_LOCK = new Object();
    private enum LifecycleState { STOPPED, STARTING, RUNNING, STOPPING, FAILED }
    private static volatile LifecycleState lifecycleState = LifecycleState.STOPPED;
    /** Main writes back what a failed generation left ({@link #retireForFinalSave}). */
    private static volatile boolean retiring;
    private static Thread lifecycleOwner;
    private static long lifecycleGeneration;

    /** Failure published while no pool reference is available (startup/teardown edge). */
    private static volatile Throwable orphanFatalFailure;
    /** The levels of a failed generation, until {@link #retireForFinalSave} wrote back what they still held. */
    private static java.util.List<RegionizedServer> failedLevels = java.util.List.of();
    /** Vanilla's final save runs, or ran, and no generation is left: a failure belongs to its caller only. */
    private static volatile boolean finalSave;
    /**
     * Lifecycle commands entered from an accepted pool body cannot stop that
     * pool inline: their enclosing ExternalPermit is itself part of stop's fixed
     * point.  Keep those commands in a scheduler-owned FIFO until the exact
     * physical-Main post-tickServer boundary has returned from every such body.
     * The lock protects publication/inspection only and is never held while a
     * transition quiesces or joins workers.
     */
    private static final Object DEFERRED_LIFECYCLE_LOCK = new Object();
    private static final ArrayDeque<DeferredLifecycleTransition>
            DEFERRED_LIFECYCLE_TRANSITIONS = new ArrayDeque<>();

    private static RegionWorkerPool failureGateLocked() {
        return pool != null ? pool : transitionPool;
    }

    private static final class StartDraft {
        RegionGrid grid;
        java.util.Map<ServerLevel, RegionizedServer> levels;
        int bootstrappedEntities;
    }

    /**
     * A lifecycle command can itself be nested in a pool-owned Main success body
     * (for example the tickConnection console drain). Stopping that pool inline
     * would wait for the command's own ExternalPermit. Publish one exact FIFO
     * baton instead; the post-tickServer boundary enters it only after the
     * complete command/tick stack has returned and retired that permit.
     *
     * @return true when the transition was accepted for detached execution.
     */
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
        // This command already owns a live causal permit, so the commit adds no
        // second ExternalPermit.  Queue publication and first-W selection retain
        // one cut; a W which won first leaves no accepted orphan baton.
        commitSuccessIfHealthy(() -> {
            synchronized (DEFERRED_LIFECYCLE_LOCK) {
                DEFERRED_LIFECYCLE_TRANSITIONS.addLast(task);
            }
        });
        return true;
    }

    /**
     * Exact consumer for deferred lifecycle commands. Called only after the
     * top-level {@code processPacketsAndTick -> tickServer} invocation returns.
     * Consequently the command fence, tickChildren wrapper, and the publishing
     * ExternalPermit have all closed before stop is allowed to await its pool.
     */
    public static void drainDeferredLifecycleTransitionsAtPostTickBoundary(
            MinecraftServer mcServer) {
        if (mcServer == null) throw new NullPointerException("mcServer");
        servicePostTickBoundary(mcServer);
        dropRemovedLevels(mcServer);
        drainDeferredLifecycleFifo(mcServer);
    }

    /**
     * The services of the post-tick boundary, repeated between two ticks: while Main holds its next
     * tick for a queued Nether cohort ({@link NetherPortalTransfers#holdsNextTick}) or waits for the
     * islands to finish its tick ({@link MainClock#awaitsIslands}). That wait is still this boundary,
     * and the work it waits for can need any of them (a preparation turn, the claim of a coordinator
     * parked on a routed body, a routed drain). A repetition is no tick: what ages by Main ticks asks
     * {@link #repeatingPostTickBoundary}.
     */
    static void repeatPostTickBoundary(MinecraftServer mcServer) {
        boundaryRepeat = true;
        try {
            servicePostTickBoundary(mcServer);
        } finally {
            boundaryRepeat = false;
        }
    }

    /** Physical Main: whether the post-tick boundary it serves now is a repetition (no tick passed). */
    static boolean repeatingPostTickBoundary() {
        return boundaryRepeat;
    }

    /** The Main services of the post-tick boundary, in this order ({@link #repeatPostTickBoundary}). */
    static void servicePostTickBoundary(MinecraftServer mcServer) {
        requireDeferredLifecycleBoundary(mcServer);
        NetherPortalTransfers.serviceMain(mcServer);
        // Player reconfigurations parked behind an owed listener tick: no claim or fence is held here.
        ReconfigurationDeparture.releaseParkedAtPostTickBoundary(mcServer);
        // Islands stopped by a MAIN_SYNC service request since the last entity
        // phase are served here, ahead of the tracker publications (pump/tail order).
        // Parked island waiters (escalated function heads, routed commands):
        // Main holds no claim or fence at this boundary. Routed before and after
        // MAIN_SYNC so neither overtakes work published before the other.
        // Design 12 p3: a plain post-tick boundary may grant the routed fence lease.
        if (IslandCommands.hasRoutedPending()) IslandCommands.drainRoutedBatch(true);
        drainMainSyncOutOfPhase();
        if (IslandCommands.hasRoutedPending()) IslandCommands.drainRoutedBatch(true);
        // FIX11 c4: a routed body Main ran after the connection tick lands its owed player
        // bodies of this tick here, before the next tick's #tick head.
        AsyncIslandPlayerTicks.landBeforeConnections(mcServer);
        drainReadyMainTracking();
        FlatOwnerTasks.drainSharedAtTickBoundary(mcServer);
        CrossDimArrivals.sealAtPostTickBoundary();
    }

    /**
     * A topology rebuild otherwise runs at a level's tick head. Main runs a pending one while it
     * holds the next tick for a queued Nether cohort ({@link NetherPortalTransfers#holdsNextTick}):
     * a destination chunk that no island owns joins an island only at a rebuild, and the cohort's
     * attempt reads owned chunks only. Without this the cohort waited for the tick that waited for
     * it (the hold's first build, 2026-12-18). The rebuild quiesces the level's islands itself; a
     * newborn island gets the clock of one born between two Main ticks ({@link BirthClock#betweenTicks}).
     */
    static void rebuildPendingTopologyWhileHeld(MinecraftServer mcServer) {
        requireDeferredLifecycleBoundary(mcServer);
        // Level order, as the tick heads rebuild (CrossDimLinks pairs the overworld and the nether).
        for (ServerLevel level : mcServer.getAllLevels()) {
            RegionizedServer runtime = PER_LEVEL.get(level);
            if (runtime != null && runtime.asyncActive && runtime.topologyRebuildPending()) {
                // As at the level's tick head (onLevelTickStart): work the rebuild replays from Main
                // stages into this level's lanes, not those of the level Main ticked last.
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

            // Retain the completed head until its terminal W cut has returned.
            // No later FIFO request can overtake a failing or still-running head.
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
            // The fixed CAS is the W-vs-entry linearization edge. In particular,
            // do not use runSuccessBodyIfHealthy here: its ExternalPermit would
            // recreate the exact self-deadlock this baton exists to remove.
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
            // A clean transition must observe a peer W selected while start/stop
            // was running before it can expose successful command completion.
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

    /**
     * No island holds a part of the world any more, and Main has written back what the islands left.
     * {@link #isActive()} answers false before that, as soon as the last worker is gone.
     */
    public static boolean isGone() {
        return !active && lifecycleState != LifecycleState.STOPPING && lifecycleState != LifecycleState.FAILED
                && !retiring;
    }

    /**
     * True when no region worker can still run a unit: no pool is published, or every
     * published pool has terminated. False after a pre-quiescence stop failure, which
     * keeps the live runtime (and its workers) published for diagnosis or a retry.
     */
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
    public static RegionGrid grid() { return grid; }

    /**
     * Exact scheduler-generation admission predicate for an island unit.
     *
     * <p>{@code active} alone is deliberately insufficient: normal stop keeps the
     * old runtime visible while it drains already-accepted bodies.  A delayed pacer
     * ticket from that runtime must be refused before body entry, and must never
     * publish its lifecycle refusal into a later scheduler generation.
     */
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

    /**
     * Commit pacer bookkeeping/successors only against the pool generation that
     * owns the ticket.  False means that generation retired before the commit;
     * the caller must cancel its OFFERING receipt locally and publish no W.
     */
    static boolean commitUnitSuccessIfCurrent(RegionizedServer expected,
                                              Runnable commit) {
        if (commit == null) throw new NullPointerException("commit");
        synchronized (LIFECYCLE_LOCK) {
            if (!acceptsUnitForLocked(expected)) return false;
            pool.commitSuccessIfHealthy(commit);
            return true;
        }
    }

    /**
     * Run one autonomous-pacer stage against the pool generation which owns its
     * {@code Entry.rs}.  A stale entry is bookkeeping only and returns false; it
     * must never fall through to the static current/replacement pool.
     *
     * <p>The scheduler lock is released before the potentially unbounded exact-turn
     * wait.  Normal stop first publishes {@code accepting=false}, then interrupts
     * and joins this exact pacer daemon before retiring the captured pool, so a
     * lifecycle race is reclassified by the body's own generation checks or exits
     * through the normal-stop interrupt path.
     */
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
                // Keep the scheduler cut only through the bounded Thread.start
                // publication. The pool commit owns its first-W cut and keeps every
                // new worker behind the pool monitor until accepting=true is visible.
                transitionGate.commitSuccessIfHealthy(transitionGate::start);
            }

            RegionWorkerPool bootstrapGate = transitionGate;
            bootstrapGate.runSuccessBodyIfHealthy(() -> {
                TickDomains.clearFinalClocks();
                RegionGrid startedGrid = new RegionGrid(RegionGrid.DEFAULT_SHIFT);
                java.util.Map<ServerLevel, RegionizedServer> startedLevels =
                        new java.util.IdentityHashMap<>();
                buildDraft.grid = startedGrid;
                buildDraft.levels = startedLevels;
                TemporalControl.adoptServerRate(mcServer);

                // Build the entire generation off to the side. Nothing publishes
                // active=true, a grid, or a partially-filled PER_LEVEL map yet.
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
                    for (net.minecraft.server.level.ChunkHolder h : rta.fabrolia$visibleHolders()) {
                        if (net.minecraft.server.level.ChunkLevel.fullStatus(h.getTicketLevel())
                                .isOrAfter(net.minecraft.server.level.FullChunkStatus.FULL)) {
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
                // The synchronous diagnostic mode was removed; say so instead of silently ignoring it.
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
            // Runtime publication and the optional preference hook are distinct
            // entered stages.  Do not report a healthy start over a pool W which
            // won before this final success edge.
            commitSuccessIfHealthy(() -> {});
            return;
        } catch (Throwable startFailure) {
            // Thread.start/bootstrap and the post-ACTIVE preference hook are
            // runtime-transition bodies. Close the new generation immediately;
            // pool stop and index rollback below are mandatory cleanup only.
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
            // Publish scheduler retirement before stopping the autonomous pacer.
            // Pool root admission deliberately remains open until that exact daemon
            // has joined: it may still be terminalizing a poll-only AttemptReceipt,
            // and that bookkeeping is an accepted child of the unit already owned by
            // this generation rather than a fresh simulation root.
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

    /** Long quiescence/drain path.  Never call while holding LIFECYCLE_LOCK. */
    private static void stopOutsideLifecycleLock() {
        RegionWorkerPool stoppingPool = pool != null ? pool : transitionPool;
        Throwable stopFailure = stoppingPool == null
                ? orphanFatalFailure : stoppingPool.fatalFailureOrNull();
        boolean failedGeneration = stopFailure != null;

        // STOPPING + scheduler accepting=false is already visible, so no pacer
        // ticket or completing unit can publish a successor. Retire and join the
        // exact daemon before closing generic pool roots: a healthy receipt which
        // became terminal at this boundary may otherwise try to return its local
        // cadence authority through runSuccessBodyIfHealthy after beginDraining,
        // where the pacer is intentionally neither Main nor a pool worker.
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

        // The pacer join above is bounded by that daemon alone; it does not wait
        // for pool work. Any unrelated root which entered in this short interval
        // is already tracked by the pool and is covered by the fixed-point drain.
        // Close root admission even when pacer retirement selected W so failed-
        // generation cancellation cannot race a late producer.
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

        java.util.List<RegionizedServer> stopLevels;
        try {
            stopLevels = new java.util.ArrayList<>(PER_LEVEL.values());
        } catch (Throwable snapshotFailure) {
            stopFailure = FailStops.mergeFailureCapped(stopFailure, snapshotFailure);
            if (stoppingPool != null) {
                stoppingPool.publishFatalFailure(snapshotFailure);
                stopFailure = FailStops.mergeFailureCapped(stoppingPool.fatalFailureOrNull(), stopFailure);
                failedGeneration = true;
            }
            stopLevels = java.util.List.of();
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
        // A region queue owned by an async island may deliberately wait for that
        // island's next logical unit. Re-arming such a queue during generic pool
        // drain either spins forever at ColorGate or executes a future tick early.
        // First use the normal ASYNC->SYNC quiesce/carry/collapse protocol while
        // the pool is still available; only wall-domain obligations enter stop().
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
        final java.util.List<RegionizedServer> drainLevels = stopLevels;
        if (stoppingPool != null && !stoppingPool.isTerminated()) {
            try {
                Runnable drainProgress = () -> {
                    MinecraftServer physicalOwner = server;
                    if (!RegionalPlayerEntityTicksV2
                            .isPhysicalServerThread(physicalOwner)) {
                        throw new IllegalStateException(
                                "region scheduler drain lost the physical server thread");
                    }
                    // Ticket/raid/portal writes are admitted pool roots, but only the
                    // real server thread may enter them. Workers deliberately cannot
                    // consume this lane, so Main services it on every fixed-point pass.
                    stoppingPool.drainMainSafeAll(true);
                    for (RegionizedServer rs : drainLevels) {
                        // An accepted worker can enqueue more than one cold-chunk bridge
                        // before its active-step publication reaches the pool cut. Drain the
                        // exact processor to empty; a one-item poll could leave callback #2
                        // until after running=false, where its causal child would be refused.
                        while (callSuccessBooleanIfHealthy(() -> rs.level
                                .getChunkSource().mainThreadProcessor.pollTask())) {
                            // fixed point for this level's main-thread bridge
                        }
                    }
                    // A fake player's transport queue runs only when Main operates its
                    // channel; its queued pool tasks are obligations of this fixed point.
                    // Drained only once no worker can publish to the same loop concurrently.
                    if (stoppingPool.workersIdleForMainService()) PassiveConnectionLoops.runQueued();
                    // Chunk processors above may be required to let a step
                    // reach its finally chain.  MAIN_SYNC bodies below are
                    // new simulation and are forbidden once any such task has
                    // published the generation fatal.
                    throwWorkerFailureIfAny();
                    while (drainMainSyncTicks()) {
                        // One root can publish another main-owned root.
                    }
                    drainMainTrackingCompletely();
                    healColorGate();
                    rearmPendingRegionWork(stoppingPool, drainLevels);
                    IslandCommands.drainRoutedBatch();
                    // This must remain the last progress stage. Chunk callbacks,
                    // MAIN_SYNC, heal, and re-arm can all expose more advancement
                    // evaluation work. Tracked producers advance the pool's shutdown
                    // activity epoch at terminal, so a completion after this drain
                    // forces another full progress pass before generation close.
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
                // Pre-quiescence failure keeps the live runtime published for diagnosis/retry.
                FailStops.rethrow(stopFailure != null ? stopFailure : new IllegalStateException(
                        "region worker pool stop returned before quiescence"));
            }
        }
        if (stoppingPool != null && stoppingPool.hasFatalFailure()) {
            failedGeneration = true;
            stopFailure = FailStops.mergeFailureCapped(stoppingPool.fatalFailureOrNull(), stopFailure);
        }

        // Thread.join supplied the publication edge. Only now make the runtime dark and
        // perform final-clock/portal/arrival persistence work. Any failure retains every
        // registry/reference and leaves lifecycle FAILED; a later explicit stop can retry.
        // A failed simulation generation is different: its queued obligations were
        // explicitly terminalized, so success-only persistence/drain stages are forbidden
        // and all runtime references are detached before the exact primary is rethrown.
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
                    if (!region.queue().isEmpty() || !region.helpQueue.isEmpty()) {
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
                ((com.axalotl.fabrolia.common.parallelised.utils.TickingChunksAccess)
                        rs.entityManagerHandle()).fabrolia$finishStatusTransitions(!failedGeneration);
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

    /**
     * Physical Main in {@code stopServer}, after both runtimes stopped: vanilla saves players and worlds now, also
     * after a crash. A failed generation closed every gate; once none of its workers is left, Main is alone with the
     * world as vanilla is, so this retires the generation, opens the gates, and writes back what a healthy stop has
     * written back by now. Until the next server starts a failure belongs to its caller, as in vanilla: one chunk
     * that cannot be saved does not keep the others from being saved.
     *
     * @param failed whether one of the runtimes ended with a failure
     * @return false while a worker of the failed generation may still run: nobody may save the world then
     */
    public static boolean retireForFinalSave(boolean failed) {
        java.util.List<RegionizedServer> levels;
        synchronized (LIFECYCLE_LOCK) {
            if (!workerPoolsTerminated() || lifecycleState == LifecycleState.STARTING
                    || lifecycleState == LifecycleState.STOPPING) return false;
            finalSave = true;
            if (!failed) return true;
            levels = failedLevels.isEmpty() ? new java.util.ArrayList<>(PER_LEVEL.values()) : failedLevels;
            failedLevels = java.util.List.of();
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

    /** What was noted about the islands of a stopped generation. */
    private static void forgetIslands() {
        RemoteLinks.clear();
        ForeignMainWork.clear();
        PlayerTickOrder.reset();
        CommandLevelOrder.reset();
        DistantItems.reset();
    }

    /** A new server in this JVM: nothing of the one before refuses it anything. */
    public static void forgetFinalSave() {
        finalSave = false;
        StopAfterFailure.forget();
        FabroliaConfig.asyncFailClosedTripped = false;
    }

    /** {@code healthy}: transfers through a Nether portal end now. After a failure they were cancelled. */
    private static Throwable finishQuiescedRuntime(
            java.util.List<RegionizedServer> levels, Throwable failure, boolean healthy) {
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
     * Failed-generation queue cut, called only after the pool has closed admission and
     * every worker step/root publisher is quiescent. Entries are detached, never run.
     * Explicit cancellation hooks terminalize nested fan-ins/futures and every queued
     * MAIN_SYNC permit; cleanup failures remain bounded diagnostics on the exact primary.
     * Only the registered generation owns these global lanes. Its lifecycle cannot
     * detach or replace it until pool stop returns; never hold LIFECYCLE_LOCK across
     * cancellation callbacks, which may complete outstanding pool obligations.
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
            // No standing service request may outlive the cancelled work.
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
            // Netty-equivalent cancellation: after W each queued pool task on a passive
            // loop only terminalizes its permit and rethrows W into Netty's task log. The
            // loop also runs the bot's own queued Netty tasks, as its next flush would.
            PassiveConnectionLoops.runQueued();
        } catch (Throwable cleanup) {
            failure = expectedPool.mergeCancellationFailure(failure, cleanup);
        }
        java.util.ArrayList<RegionizedServer> levels;
        try {
            levels = new java.util.ArrayList<>(PER_LEVEL.values());
        } catch (Throwable cleanup) {
            return expectedPool.mergeCancellationFailure(failure, cleanup);
        }
        for (int li = 0, ln = levels.size(); li < ln; li++) {
            RegionizedServer rs = levels.get(li);
            java.util.List<Region> regions;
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
            // A failed inspection cannot replace the generation primary or authorize
            // teardown over an unknown queue. Retain it as bounded diagnostics and let
            // the stop thread retry the cancellation/inspection fixed point.
            expectedPool.recordCancellationFailure(cleanup);
            return false;
        }
    }

    /**
     * Detach every body obligation owned by one region generation without ever
     * entering its simulation body.  The ordinary, helper and post-rebase lanes
     * share admissionLock for this terminal sweep so a concurrent rebase flush
     * cannot move the final accepted ExternalTask behind the emptiness check.
     */
    static Throwable cancelFailedGenerationRegionQueues(
            RegionWorkerPool expectedPool, Region region, Throwable primary) {
        Throwable failure = primary;
        for (;;) {
            Runnable queued;
            synchronized (region.admissionLock) {
                queued = region.queue().poll();
                if (queued == null) queued = region.helpQueue.poll();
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

    /** Fixed-point view paired with cancelFailedGenerationRegionQueues. */
    static boolean failedGenerationRegionQueuesEmpty(Region region) {
        synchronized (region.admissionLock) {
            return region.queue().isEmpty()
                    && region.helpQueue.isEmpty()
                    && region.domainRebaseDeferredAdmissionsEmpty();
        }
    }

    private static void rearmPendingRegionWork(RegionWorkerPool drainingPool,
                                               java.util.List<RegionizedServer> levels) {
        boolean armed = false;
        for (RegionizedServer rs : levels) {
            for (Region region : rs.snapshot()) {
                if (region.currentWorker() == null
                        && (!region.queue().isEmpty() || !region.helpQueue.isEmpty())) {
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
        // Creation is cold (once per dimension), so linearize it with the lifecycle cut.
        // A stop snapshot can no longer miss a computeIfAbsent that observed stale true.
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
                // Construction reads fallible ServerLevel state. It is therefore an
                // admitted body of this exact generation, not cold work which may run
                // after a peer W or escape without selecting its Throwable globally.
                current.runSuccessBodyIfHealthy(() -> prepared[0] = newRuntime(level, currentGrid));
            } catch (Throwable constructionFailure) {
                Throwable failure = current.publishAndSelectFatal(constructionFailure);
                FailStops.<RuntimeException>rethrow(failure);
                return null;
            }
            RegionizedServer created = prepared[0];
            try {
                // LIFECYCLE_LOCK fixes the owning generation; the pool cut fixes
                // map visibility before W. If ConcurrentHashMap publication itself
                // throws, that exact Throwable becomes W and the partial key is
                // removed by the failure envelope below.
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

    /**
     * Resolve a manager against published runtime identity, including the
     * stop/OFF interval after async intent is cleared but before entered
     * claims have quiesced. Absence from allAsync is not exclusion authority.
     */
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

    /**
     * Physical Main, the loader's event or the level's own end: a mod takes {@code level} out of the running server
     * (a dungeon or minigame dimension), or the stopped server closes it. Vanilla does not tick the level again, so
     * its islands end before anything of it is torn down. Inside a fence they end in {@link #dropRemovedLevels}.
     */
    public static void onLevelUnload(ServerLevel level) {
        RegionizedServer runtime = active ? PER_LEVEL.get(level) : null;
        if (runtime != null) {
            runtime.unloadAnnounced = true;
            if (!runtime.mainHoldsAllClaims()) endIslands(runtime);
        }
        forgetLevel(level);
    }

    private static void endIslands(RegionizedServer runtime) {
        // As at the level's tick head: what Main replays in the rebuild goes into the lanes of this level.
        ServerLevel previous = mainCurrentLevel;
        mainCurrentLevel = runtime.level;
        try {
            runtime.endIslands();
            runSuccessBodyIfHealthy(() -> CrossDimArrivals.flushLevel(runtime));
        } finally {
            mainCurrentLevel = previous;
        }
    }

    /**
     * Physical Main, after the whole server tick: a level that a mod took out of the running server does not tick
     * and leaves the memory, as in vanilla. Its runtime goes in the second tick after the removal at the earliest,
     * and not before the last player has left: a player inside still has its connection tick.
     * The loader's event is not needed for this: not every mod fires it.
     */
    static void dropRemovedLevels(MinecraftServer mcServer) {
        if (!active) return;
        for (RegionizedServer runtime : PER_LEVEL.values()) {
            int ticks = runtime.ticksRemoved(mcServer);
            if (ticks == 0) continue;
            if (ticks == 1) endIslands(runtime);
            if (ticks == 1 || !runtime.level.players().isEmpty() || !runtime.disposable()
                    || holdsMainWork(runtime.level)) continue;
            runtime.regionizer().clear();
            DROPPED_LEVELS.add(runtime.level);
            PER_LEVEL.remove(runtime.level, runtime);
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

    /** Physical Main: nothing static keeps {@code level}, which can be repeated. */
    private static void forgetLevel(ServerLevel level) {
        CouplingGroups.forget(level);
        CommandLevelOrder.forget(level);
        PlayerTickOrder.forget(level);
        ForeignMainWork.forget(level);
        com.axalotl.fabrolia.common.parallelised.utils.ParallelSpawnHelper.onLevelUnload(level);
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
     * Stop every region worker at one lifecycle-lock edge and give physical Main
     * an exclusive exact turn. Publications remain queued until
     * {@link #resumeExactPlayerTurn()}.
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
            // Workers are now fenced or completing their last admitted step. Drain
            // both worker-safe and physical-Main-only roots before validating the
            // exact-turn fixed point; no worker is authorized to consume ticket roots.
            current.drainMainSafeAll(true);
            for (ServerLevel level : owner.getAllLevels()) {
                while (callSuccessBooleanIfHealthy(() -> level.getChunkSource()
                        .mainThreadProcessor.pollTask())) {
                    // Drain causal chunk-main work to a fixed point. The pool
                    // revalidates its queues and permits after the final fenced pass.
                }
            }
            // Transport publications to a fake player's EmbeddedChannel run only when Main
            // operates that channel (vanilla: resumeFlushing at the end of tickChildren),
            // so a bot /tp between ticks would otherwise hold this fixed point forever.
            // Drained only once no worker can publish to the same loop concurrently.
            if (current.workersIdleForMainService()) PassiveConnectionLoops.runQueued();
            throwWorkerFailureIfAny();
            // A causal worker may have published a main-owned entity obligation
            // immediately before the exact-turn request. External permits keep the
            // fixed point open until physical main finishes those accepted entries.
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

    /** Physical Main, outside a long-lived scheduler permit. Retain unpaid region entries;
     * finish accepted routed bodies before retrying. Only release a fence acquired here. */
    static void runSharedClockTurn(Runnable body) {
        runExclusiveTurn(body, null);
    }

    /** Only a nonempty external cut asks for this turn. An already running two-island
     * operation can finish at its own pace without holding back unrelated island units. */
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
            // Fast-fail the authorization probe.  This is not by itself a body
            // admission: every true branch must still use runSuccessBodyIfHealthy
            // so a W racing the probe cannot be followed by an inline root.
            failureGate.throwIfFailed();
        } else {
            Throwable failure = orphanFatalFailure;
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }
        return current != null && current.ownsPausedExactTurn(Thread.currentThread());
    }

    /**
     * Affirmative spatial execution authority for the public island API. This
     * observes existing claims/turn fences; it neither acquires one nor admits
     * a success body past the fatal cut.
     */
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
                // A cell with no region (its chunks are unloaded or not yet
                // loaded) is still owned: by the committed topology snapshot
                // that islandOwnerOfChunk dispatches by and that a region born
                // there is assigned from. Without this a raid whose center is
                // not loaded was dispatched to an island that then refused it.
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
                        // A real member helper only runs inside the unit window
                        // (ColorGate: doneEpoch < E, checked before and after its
                        // claim CAS). A holder of a region already done for E is a
                        // stale claimant about to back out (e.g. on an unsealed
                        // empty halo) and must not revoke this coordinator.
                        && (target == null || target.currentWorker() == null
                            || target.doneEpoch >= domain.epoch)) {
                    return true;
                }
            }
        }
        // Server-thread identity alone does not fence region workers.
        if (physicalMain && pool == null && transitionPool == null && FlatOwnerTasks.ownsFinalCallback(level)) return true;
        if (physicalServer != null && physicalServer == server && physicalMain) {
            return ownsExactExecutionTurn();
        }
        // Disabled guards or apparent idleness are not quiescence receipts.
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

    /**
     * Explicit causal-context propagation for a region worker which hands work to
     * another executor before joining it.  Callers submit the returned wrapper to
     * that executor; late execution after the parent step closes is safely treated
     * as a post-turn root.
     * This retains causal lifetime only; a foreign executor does not inherit
     * gameplay ownership and must route owner mutations through executeAt.
     */
    public static Runnable wrapCausalRegionHandoff(Runnable body) {
        RegionWorkerPool current = pool;
        if (current == null) {
            throw new IllegalStateException("causal handoff requires a live region pool");
        }
        return current.wrapCausalHandoff(body);
    }

    /**
     * Publish a success-only task to a foreign executor with a generation permit
     * reserved before executor visibility. Region shutdown therefore waits for the
     * exact accepted body; when no region generation exists, the task retains its
     * ordinary flat-runtime ownership.
     */
    public static void executeTrackedExternal(Executor executor, Runnable body) {
        executeTrackedExternal(executor, body, null);
    }

    /**
     * Variant which publishes a retained-result marker immediately before executor
     * visibility under the same generation admission as {@code body}.
     */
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

    // ---------------------------------------------------------------------
    // Region-owned entity index maintenance (EntityTickListMixin forwards here)
    // ---------------------------------------------------------------------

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

    /**
     * Still under the global fence of a fenced MAIN_SYNC body: a body that moved
     * its tree into another cell (pet teleport to its owner, End-gateway exit) is
     * re-keyed now. The region index is otherwise re-keyed lazily by the next
     * visit, and that visit would come from the old island, ticking the entity on
     * its worker inside the new owner's domain.
     */
    private static void reindexMovedTree(Entity e) {
        if (!(e.level() instanceof ServerLevel sl)) return;
        RegionizedServer rs = PER_LEVEL.get(sl);
        if (rs != null) rs.reindexMovedTree(e);
    }

    /**
     * A same-level teleport (every one ends in {@code Entity.teleportSetPosition})
     * that runs while this thread holds every island claim of the level: Main under
     * a command, pearl or MAIN_SYNC fence. Re-key the moved tree now. Left to the
     * lazy re-key, the next visit comes from the OLD island: its worker would move
     * the entity into the new owner's region index while that island's unit runs,
     * and the new owner would tick it in the same window (an A5 player then fails
     * with "A5 entity ordinal overlapped another island body"). A teleport without
     * all claims stays inside its own island and keeps the lazy path.
     */
    public static void reindexTeleportedTree(Entity e) {
        if (!active || !(e.level() instanceof ServerLevel sl)) return;
        RegionizedServer rs = PER_LEVEL.get(sl);
        if (rs != null && rs.currentThreadHoldsAllClaims()) rs.reindexTeleportedTree(e);
    }

    /**
     * Per-region FULL-chunk population, driven by the loader's reliable chunk load/unload
     * event (Fabric {@code ServerChunkEvents}, NeoForge {@code ChunkEvent}). A LevelChunk
     * is exactly a FULL chunk, so its load/unload IS the FULL gain/loss — symmetric and
     * fired on every transition, unlike the c2me-bypassed vanilla updateChunkScheduling
     * seam (c2me's setTicketLevel throws; the decrement was silently lost, regions never
     * went empty, eviction reclaimed nothing — live 2026-06-27). Never creates a level
     * container (get, not computeIfAbsent).
     */
    public static void onChunkFullChange(ServerLevel level, long packedChunkPos, boolean nowFull,
                                         net.minecraft.world.level.chunk.LevelChunk chunk) {
        if (!active) return;
        RegionizedServer rs = PER_LEVEL.get(level);
        if (rs != null) rs.onChunkFullTransition(packedChunkPos, nowFull, chunk);
    }

    // ---------------------------------------------------------------------
    // Main-thread sync queue: entities a region task may not tick (modded API
    // contract, UUID blacklist, and every direct ServerPlayer entry).
    // Main drains this inside the barrier pump, overlapping the region work.
    // ---------------------------------------------------------------------

    /** Deque: a non-blocking drain returns still-busy islands' tasks to the head in order. */
    private static final java.util.concurrent.ConcurrentLinkedDeque<MainSyncTask> MAIN_SYNC =
            new java.util.concurrent.ConcurrentLinkedDeque<>();

    /**
     * One Main-owned entity body. {@code vehicle} is null for a root (vanilla's
     * guarded entity loop: checkDespawn, then tickNonPassenger); otherwise
     * {@code entity} is a passenger subtree of {@code vehicle} that a region
     * worker handed over ({@link #deferForeignPlayerPassenger}) and the body is
     * vanilla's tickPassenger, which has no checkDespawn.
     */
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
            // runWithMainEntityClaim has established this entity's current level
            // and owner before entering this already-allocated queue body.
            if (!(entity.level() instanceof ServerLevel level)) {
                throw new IllegalStateException("MAIN_SYNC entity left its claimed server level");
            }
            if (((ParallelProcessor.TickGuard) entity).fabrolia$tickLease().isArrivalPending()) return;
            if (vehicle != null) {
                // Remounted or dismounted since the hand-over: its current vehicle's
                // passenger loop (or its own root visit) owns this tick now.
                if (entity.getVehicle() != vehicle) return;
                IslandFunctionHead.runMainSyncEntityPass(entity, mainClaimOwnerOf(entity), level.getServer());
                ParallelProcessor.tickPassengerVanillaGuarded(level, vehicle, entity, false);
                return;
            }
            // Per-tick datapack roots for an entity no function pass took since
            // its last tick (Main-owned players; Main ticks lagging their island).
            IslandFunctionHead.runMainSyncEntityPass(entity, mainClaimOwnerOf(entity), level.getServer());
            entity.checkDespawn();
            if (!entity.isRemoved()) {
                if (vanillaGuarded) ParallelProcessor.tickEntityVanillaGuarded(level, entity, false);
                else ParallelProcessor.tickEntity(level, entity, false);
            }
        }
    }

    static void queueMainSyncTick(Entity e) {
        queueMainSyncTick(e, null, () -> true, null, false, false);
    }

    /**
     * FIX11 26.4 (diagnosis from GitHub pull request #4): which root visits keep their place in
     * the island's serial entity pass when the tree carries a Main-owned player. {@code all} (the
     * default): every non-player root; {@code cart}: the pull request's scope, a plain minecart with
     * exactly one plain player rider; {@code off}: c1's MAIN_SYNC tick after the island's unit.
     */
    static final String RIDDEN_ORDER = System.getProperty("fabrolia.riddenOrder", "all");
    static final java.util.concurrent.atomic.LongAdder RIDDEN_ORDERED = new java.util.concurrent.atomic.LongAdder();
    static final java.util.concurrent.atomic.LongAdder RIDDEN_SKIPPED = new java.util.concurrent.atomic.LongAdder();
    static final java.util.concurrent.atomic.LongAdder RIDDEN_DECLINED = new java.util.concurrent.atomic.LongAdder();
    static final java.util.concurrent.atomic.LongAdder RIDDEN_NOT_SERIAL = new java.util.concurrent.atomic.LongAdder();

    static String riddenDiagnostics() {
        return " riddenOrder=" + RIDDEN_ORDER
                + " riddenOrdered=" + RIDDEN_ORDERED.sum()
                + " riddenSkipped=" + RIDDEN_SKIPPED.sum()
                + " riddenDeclined=" + RIDDEN_DECLINED.sum()
                + " riddenNotSerial=" + RIDDEN_NOT_SERIAL.sum();
    }

    /** The root visits {@link #RIDDEN_ORDER} keeps in order (the caller checked that the tree carries a player). */
    static boolean riddenOrderCovers(Entity root) {
        if (root instanceof net.minecraft.server.level.ServerPlayer || root.getVehicle() != null) return false;
        return switch (RIDDEN_ORDER) {
            case "all" -> true;
            case "cart" -> {
                var riders = root.getPassengers();
                yield root.getClass() == net.minecraft.world.entity.vehicle.minecart.Minecart.class
                        && riders.size() == 1
                        && riders.getFirst().getClass() == net.minecraft.server.level.ServerPlayer.class;
            }
            default -> false;
        };
    }

    /**
     * A root visit in the island's serial entity pass whose tree carries a Main-owned player.
     * Vanilla ticks the tree at this place, before the island's later entities and its block
     * entities (a moving piston pushes the vehicle in its own tick). c1 queued it to MAIN_SYNC,
     * which runs after the island's unit. Instead the coordinator parks here and Main runs the
     * same MAIN_SYNC body ({@link IslandCommands#routeEntityOrdinal}).
     *
     * @return true when the tree's tick of this visit is done (ticked, or no longer due); false
     *         when the caller keeps the MAIN_SYNC path
     */
    static boolean tryTickRiddenTreeInOrder(RegionizedServer runtime, Region region, Entity root) {
        if (!runtime.asyncActive || !riddenOrderCovers(root)) return false;
        IslandRegistry.PIsland owner = region.domain.owner;
        if (owner == null || !IslandEntityPhaseScope.owns(region)
                || IslandCommands.exclusiveCoordinatorIsland(runtime.level) != owner) {
            RIDDEN_NOT_SERIAL.increment();
            return false;
        }
        var riders = java.util.List.copyOf(root.getPassengers());
        return IslandCommands.routeEntityOrdinal(runtime, owner, () -> {
            // Another body of the same fenced batch may have moved, dismounted or removed it.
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
                // c1's MAIN_SYNC root body (MainSyncTask.run) under the same claim helper. Main
                // already holds this island: lent by the parked coordinator (FIX11 item 4,
                // mainHolds(owner)), or as part of the routed batch's fence frame or lease. So it
                // takes no further claim; a tree whose open menu or block break points into
                // another island still nests the all-island fence (PlayerRemoteState).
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

    /**
     * A region worker reached vanilla's passenger loop for a subtree that carries
     * a player this thread does not own (2026-10-18 production crash: a minecart
     * picked up a horse with its rider during its own island tick, and the loop
     * then ticked the Main-owned rider on the worker). The root visit routes every
     * player tree to MAIN_SYNC before its tick, but the vehicle's own tick can
     * attach such a subtree after that decision. The subtree's tick then moves to
     * MAIN_SYNC in the same tick, under its island's claim, like a tree that was
     * ridden at visit time; from the next tick on its root visit routes the whole
     * tree. Only the place of the subtree's tick within the tick changes.
     *
     * @return true when the subtree was handed to Main; the caller must not tick it
     */
    public static boolean deferForeignPlayerPassenger(Entity vehicle, Entity passenger) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread)
                || !containsForeignPlayer(passenger)) {
            return false;
        }
        queueMainSyncTick(passenger, vehicle, () -> true, null, false, false);
        return true;
    }

    /** A vehicle can acquire a rider after the root's original admission. Never restart
     * the vehicle or tick an unprotected rider on its helper's authority. */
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

    /** A ServerPlayer in the subtree whose state the current thread may not mutate. */
    private static boolean containsForeignPlayer(Entity entity) {
        if (entity instanceof net.minecraft.server.level.ServerPlayer player
                && !PlayerTurnOwnership.currentThreadOwns(player)) {
            return true;
        }
        for (Entity passenger : entity.getPassengers()) {
            if (containsForeignPlayer(passenger)) return true;
        }
        return false;
    }

    /**
     * A5 transition body with the exact vanilla crash boundary.  Compatibility-lane
     * entities and A5 players both propagate their vanilla crash unchanged.  The
     * guarded variant additionally authenticates the exact A5 body; neither lane may
     * consume an exception and reopen ownership as if the entity tick completed.
     */
    static void queueMainSyncGuardedTick(Entity e, BooleanSupplier admission,
                                         Runnable completion) {
        queueMainSyncTick(e, null, admission, completion, true, false);
    }

    /**
     * A rare cross-owner entity body. Admission is evaluated only after physical
     * Main has quiesced every autonomous island, so it may read live ticket and
     * ownership state that the region task's coherent per-chunk memo predates.
     */
    static void queueMainSyncFencedTick(Entity e, BooleanSupplier admission,
                                        Runnable completion) {
        queueMainSyncTick(e, null, admission, completion, false, true);
    }

    /** An unproved copper footprint can include ownerless global cells as well as islands. */
    static void queueMainSyncJoinedTick(Entity entity, BooleanSupplier admission, Runnable completion) {
        publishMainSync(entity, null, admission, completion, false, true, (ServerLevel) entity.level());
    }

    /** Physical Main only: island claims alone do not join the level's global callbacks. */
    static boolean globalWorkJoined(ServerLevel level) {
        var runtime = publishedForLevel(level);
        return runtime == null || !runtime.globalPreEntityWorkPending;
    }

    /**
     * Publishes a Main-owned entity body with a completion edge which runs on
     * physical Main after the body but before its pool obligation is released.  A5 uses
     * this edge to keep island admission closed until an ordered fallback body has
     * actually finished; merely enqueueing the body is not a completed handoff.
     * A closed admission is a successful no-op and still runs completion; a failed
     * body is fail-stop and must not publish a success transition from that
     * completion edge.
     */
    private static void queueMainSyncTick(Entity e, Entity vehicle, BooleanSupplier admission,
                                          Runnable completion, boolean vanillaGuarded,
                                          boolean allIslandsFenced) {
        publishMainSync(e, vehicle, admission, completion, vanillaGuarded, allIslandsFenced, null);
    }

    private static void publishMainSync(Entity e, Entity vehicle, BooleanSupplier admission,
                                        Runnable completion, boolean vanillaGuarded, boolean allIslandsFenced,
                                        ServerLevel joinLevel) {
        if (admission == null) throw new NullPointerException("admission");
        RegionWorkerPool owner = pool;
        if (owner == null) {
            throw new IllegalStateException("MAIN_SYNC publication without a live region pool");
        }
        if (!owner.publishExternalRoot(permit ->
                MAIN_SYNC.add(new MainSyncTask(e, vehicle, permit, admission, completion,
                        vanillaGuarded, allIslandsFenced, joinLevel, System.nanoTime())))) {
            throw new IllegalStateException("MAIN_SYNC publication rejected by worker-pool lifecycle");
        }
    }

    /**
     * Runs one physical-Main entity operation while its exact current island is
     * quiescent. MAIN_SYNC entities still share world/interaction state with
     * autonomous neighbours; Main ownership alone is not mutual exclusion.
     */
    public static void runWithMainEntityClaim(Entity entity, Runnable body) {
        runWithMainEntityClaim(entity, body, null);
    }

    /**
     * A specific queued obligation may become terminal while Main waits for a
     * claim. Its owner may close that exact obligation before any world body;
     * ordinary callers retain the strict identity contract above.
     */
    public static void runWithMainEntityClaim(Entity entity, Runnable body,
                                              java.util.function.BooleanSupplier finishWithoutBody) {
        runWithMainEntityClaim(entity, body, finishWithoutBody, null, false);
    }

    /**
     * {@link #runWithMainEntityClaim} for a player tick body (a MAIN_SYNC entity
     * tick, a Main listener tick). Such a body also resolves the player's open menu
     * and block-break progress ({@link PlayerRemoteState}); when those point into
     * another island than the one claimed, the body runs under the global fence
     * instead, which nests under a single claim Main already holds.
     * {@code fenceOperation} names that fence in the fallback diagnostics.
     */
    public static void runPlayerTickWithMainClaim(Entity entity, Runnable body,
                                                  java.util.function.BooleanSupplier finishWithoutBody,
                                                  String fenceOperation) {
        if (fenceOperation == null) throw new NullPointerException("fenceOperation");
        runWithMainEntityClaim(entity, body, finishWithoutBody, fenceOperation, false);
    }

    /** Listener ticks whose claim followed the player into another level ({@code d12ListenerLevelFollows}). */
    static final java.util.concurrent.atomic.LongAdder LISTENER_LEVEL_FOLLOWS =
            new java.util.concurrent.atomic.LongAdder();

    /**
     * {@link #runPlayerTickWithMainClaim} for a player's listener tick (Main's connection tick of a
     * Main-owned player, or one deferred into its Main ingress). Vanilla runs the listener tick of
     * every connection in the level the player is in at that moment. Main's claim wait pumps routed
     * bodies and lent ridden-tree ticks, and a worker can complete a Nether transfer of the player
     * meanwhile, so the player may stand in another level once the claim is won. Instead of failing,
     * the next attempt resolves the player's current level and island again and claims that island
     * (owner crash 2026-12-12 20:40:06, "MAIN_SYNC entity changed level/runtime before claim").
     * {@code finishWithoutBody} still runs first on every attempt; a caller that must order the tick
     * behind a pending transfer queues it there.
     */
    public static void runListenerTickWithMainClaim(Entity player, Runnable body,
                                                    java.util.function.BooleanSupplier finishWithoutBody) {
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
                                               java.util.function.BooleanSupplier finishWithoutBody,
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
                // A listener tick follows its player (runListenerTickWithMainClaim): the claim
                // wait of the previous attempt let the player change level. The caller's
                // cancellation still decides first. A runtime swap under the same level is no
                // move and still fails below.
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
                    // The permit admitted this Main operation, but another entered body can
                    // still win the shared fatal slot while Main waits for the exact claim.
                    // Give the actual vanilla body its own atomic admission after the
                    // wait/revalidation; a plain health read here has a W-vs-entry race.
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
                    // Release is mandatory cleanup, but a peer W selected
                    // during it still forbids a normal body return.  The empty
                    // fixed commit is the post-cleanup success linearization edge.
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

    /**
     * Publishes a failed Main operation into the generation's first-wins fatal slot
     * and returns that exact authoritative object. A concurrent winner remains
     * primary; this operation (including cleanup diagnostics already attached to it)
     * is then context only.
     */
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

    /**
     * Select W only in the pool generation which owns {@code expected}.
     * A late callback from a retired runtime must never publish into the pool
     * currently stored in the scheduler's static slot.
     */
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

    /**
     * Runs one accepted MAIN_SYNC task: permit begin/finish, body, completion.
     * Called from the island bucket runner (Main already holds the entity's
     * island claim, so {@link #runWithMainEntityClaim} inherits it) or, for
     * fenced tasks, in queue order under the global fence.
     */
    /** The head of the queue can run in the fence of the task before it. */
    private static boolean nextSharesFence() {
        MainSyncTask next = MAIN_SYNC.peek();
        return next != null && next.allIslandsFenced() && !next.awaitsGlobalJoin()
                && joinLateCopperTree(next) == next;
    }

    /**
     * Runs {@code first} and every fenced task directly behind it in one fence. A volley of
     * TNT or arrows that leaves its island queues hundreds of them in one tick, and a fence of
     * its own would make each one wait for the units that started since the last.
     */
    private static void runFencedMainSyncs(MainSyncTask first) {
        if (!nextSharesFence()) {
            runOneMainSync(first);
            return;
        }
        java.util.ArrayList<MainSyncTask> outer = DEFERRED_TAILS.get();
        java.util.ArrayList<MainSyncTask> tails = new java.util.ArrayList<>();
        boolean[] started = new boolean[1];
        Throwable failure = null;
        DEFERRED_TAILS.set(tails);
        try {
            AsyncIslandPlayerTicks.runFencedMainMutation("globally fenced MAIN_SYNC entity tick", () -> {
                started[0] = true;
                runOneMainSync(first);
                while (nextSharesFence()) runOneMainSync(MAIN_SYNC.poll());
            });
        } catch (Throwable thrown) {
            failure = publishFatalAndSelectWinner(thrown);
            // Without the fence the first task is out of the queue and its permit still open.
            if (!started[0]) failure = cancelQueuedMainSync(first, failure);
        } finally {
            if (outer == null) DEFERRED_TAILS.remove(); else DEFERRED_TAILS.set(outer);
        }
        // Completion edges run after the fence, like those of a claimed bucket after its claim.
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
            // Recorded before publication: if publishing throws, the finally
            // below still sees a failed body and never defers it as a success.
            failure = thrown;
            failure = publishFatalAndSelectWinner(thrown);
        } finally {
            if (permitStarted) {
                java.util.ArrayList<MainSyncTask> tails = DEFERRED_TAILS.get();
                if (failure == null && tails != null) {
                    // Inside a claimed island bucket: the completion edge (A5
                    // listener ingress: packets that may claim this same island)
                    // runs after the bucket releases the claim, as it did with
                    // per-entity claims.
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
        // This is a success continuation, not resource cleanup.  In
        // particular A5's callback reopens/schedules the listener lane;
        // running it after a partial entity mutation would consume the
        // failed turn as if vanilla had completed it.  The pool permit is
        // the actual resource and is released below for both outcomes.
        if (failure == null && queued.completion() != null) {
            try {
                // A worker fatal which won while the claimed body was running must
                // stop it atomically at the last possible point before entry.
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

    /** Runs the deferred tails of one bucket after its claim was released. */
    private static Throwable runDeferredTails(java.util.ArrayList<MainSyncTask> tails, Throwable failure) {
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

    /**
     * Main thread only. Ticks every queued MAIN_SYNC entity this call, grouped by
     * island so Main takes each island's claim once per drain instead of once
     * per entity (a per-entity claim parked Main behind every island's running
     * unit and stalled the island through its claim interest; 33-38% of Main on
     * the 2026-09-27 production profiles). Same-island order is the queue order;
     * islands are independent within a tick by the separation invariant, so
     * cross-island reordering is unobservable. Fenced tasks keep queue order:
     * the buckets are flushed before one runs.
     *
     * @return true if at least one entity was ticked.
     */
    public static boolean drainMainSyncTicks() {
        return drainMainSyncTicks(DrainMode.COMPLETE);
    }

    /**
     * Non-blocking variant for Main's barrier pump: islands still running a
     * unit keep their tasks queued (head, same order) for a later iteration,
     * so Main services what is idle now instead of parking behind a unit that
     * will end anyway before the barrier completes. Raises no interest itself;
     * an island stopped by a standing service request (see
     * {@link #drainOverdueMainSyncTicks}) is idle and is served here.
     */
    public static boolean drainReadyMainSyncTicks() {
        return drainMainSyncTicks(DrainMode.READY);
    }

    /**
     * Level-tick tail catch-up — NON-BLOCKING. It used to wait here for every
     * busy island with overdue work, i.e. for the rest of that island's
     * running unit: 18 ms/tick of Main in production (2026-10-03, Wl7) and
     * 42 ms/tick on the perf stand, where Main's tick phase-locked to the
     * longest island unit. Now: the ready pass, then a standing service
     * request ({@code PIsland.mainSyncWanted}, {@link MainSyncService}) for each
     * still-busy island whose work is overdue (oldest task older than
     * {@link IslandBuckets#STALE_NANOS}, or a queued player tick — every later
     * island tick of that player falls back to Main until it runs). A requested
     * island stops at its next unit boundary and wakes Main; Main serves it at
     * its next safe point (barrier pump, level tail, level head, post-tick
     * boundary, idle wait) instead of spinning on the running unit. The work
     * still runs between the island's units, under its claim, in queue order.
     */
    public static boolean drainOverdueMainSyncTicks() {
        return drainMainSyncTicks(DrainMode.OVERDUE);
    }

    /**
     * Safe point outside an entity phase (async level tick head, post-tickServer
     * boundary, idle-wait wake): serves the island buckets whose island is idle
     * now — typically an island stopped by a service request. Unclaimed and
     * fenced tasks wait for the next entity-phase drain (a fenced body takes the
     * global fence). Each bucket runs with {@link #mainCurrentLevel} set to its
     * island's level, so a Main cross-dimension stage of those bodies lands in a
     * level whose next entity-batch end seals it; rerouted main-safe work is
     * drained as a batch end would. Main-ticked players' parked advancement
     * batch applies at the next entity-batch end. Skipped (the next safe point
     * serves) inside an accepted body, a fence window or a held island claim.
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

    /** Wait for global work before reading a late rider's footprint. This is not an
     * all-island claim: an ordinary Main-only golem acquires just its actual owners. */
    private static MainSyncTask joinLateCopperTree(MainSyncTask task) {
        if (task.joinLevel() == null && task.entity().level() instanceof ServerLevel level
                && ParallelProcessor.containsCopperGolemTree(task.entity())) {
            return new MainSyncTask(task.entity(), task.vehicle(), task.permit(), task.admission(),
                    task.completion(), task.vanillaGuarded(), task.allIslandsFenced(), level, task.publishedNanos());
        }
        return task;
    }

    /**
     * Decided on Main when the task is polled: a tree whose player still points into
     * another island ({@link PlayerRemoteState}) is served as a fenced task, in queue
     * order and by entity-phase drains only, like every other cross-owner body. A
     * bucket would claim only the player's island. The decision is kept in the
     * requeued record; {@link #runPlayerTickWithMainClaim} covers state that appears
     * after the poll.
     */
    private static MainSyncTask fenceRemotePlayerState(MainSyncTask queued) {
        if (queued.allIslandsFenced()
                || !PlayerRemoteState.treeReachesOutsideIsland(queued.entity())) {
            return queued;
        }
        return queued.withAllIslandsFenced();
    }

    /** Main-confined nesting depth of MAIN_SYNC drains (a body may drain again). */
    private static int mainSyncDrainDepth;
    // A fenced head is detached while earlier island buckets are serviced.
    // A nested pump must not see the suffix without its FIFO barrier.
    private static boolean flushingBeforeMainSyncFence;

    private static boolean drainMainSyncTicks(DrainMode mode) {
        if (flushingBeforeMainSyncFence) return false;
        if (MAIN_SYNC.isEmpty()) {
            // Nothing queued and no outer drain holding detached tasks: no
            // standing service request may outlive the work it was raised for
            // (a complete drain or a re-keyed task may have served it).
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
            // The entity-phase pump runs beside global-lane work: a Main-sync
            // function pass that may need the global fence waits for a later
            // drain (tail, out-of-phase, complete), its bucket order kept.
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
                    // Serve only the islands queued before it; the fenced body
                    // and everything after it wait for an entity-phase drain.
                    // A nested drain must not overtake the detached copper barrier.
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
                        // The ready and tail drains never wait. A busy earlier
                        // island keeps the fenced task behind it until a later
                        // drain; at the tail that island gets a service request.
                        ran |= mode == DrainMode.OVERDUE
                                ? buckets.flushReadyRequestingService(true)
                                : buckets.flushReady();
                        blocked = !buckets.isEmpty();
                    }
                    blocked |= queued.awaitsGlobalJoin();
                } catch (Throwable thrown) {
                    // The fenced task is already out of the queue: cancel its
                    // permit here, or the fail-stop sweep never sees it.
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
                    // A nested prefix drain completed the join. Preserve normal source
                    // bucket admission rather than blocking READY on unrelated claims.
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
        // This drain saw the whole queue: a standing request whose island has
        // no task left (served, re-keyed, retired) ends here.
        if (mainSyncDrainDepth == 1) {
            MainSyncService.INSTANCE.reconcile(buckets.registeredOwners(), System.nanoTime());
        }
        // Busy islands: back to the head, bucket order = queue order.
        requeueMainSync(buckets.drainRemaining());
        return ran;
    }

    private static Throwable cancelQueuedMainSync(MainSyncTask task, Throwable failure) {
        RegionWorkerPool current = pool;
        return current == null ? failure : current.cancelQueuedPermit(task.permit(), failure);
    }

    /** Puts detached tasks back at the queue head in their order. */
    private static void requeueMainSync(java.util.ArrayList<MainSyncTask> tasks) {
        for (int i = tasks.size() - 1; i >= 0; i--) MAIN_SYNC.addFirst(tasks.get(i));
    }

    /**
     * Standing MAIN_SYNC service requests ({@code PIsland.mainSyncWanted}):
     * the level-tail drain raises one for a busy island with overdue Main
     * work instead of waiting for its running unit. Unit admission, chaining
     * and the pacer read it through {@code PIsland.mainInterest()}, so the
     * island stops at its next unit boundary; after releasing its claim it
     * wakes Main ({@link #requestMainSyncService}). A request ends when Main
     * has run the island's bucket and that bucket's completion tails (the A5
     * listener ingress may claim the same island: the stopped island lets it
     * through at once), or when the island holds no queued work anymore.
     *
     * <p>Like {@code statusClaimWanted}, the flag is a hint, never ownership —
     * exclusion stays the unit claim — and it is reconciled on every complete
     * view of the queue, so it cannot outlive its work. A request standing
     * for {@link #STUCK_NANOS} is reported with claim forensics (the island
     * never reached a boundary Main could claim). Main-confined except for the
     * fail-stop sweep, hence the monitor.
     */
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

    /**
     * Standing service requests of the Main tracking tail
     * ({@code PIsland.mainTrackingWanted}), same contract as {@link MainSyncService}:
     * an island with overdue Main-owned tracker publications stops at its next
     * unit boundary and Main publishes at its next safe point, instead of Main
     * spinning on the running unit at the level-tick tail.
     */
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
        private final java.util.ArrayList<IslandRegistry.PIsland> requested = new java.util.ArrayList<>();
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

        /** Ends every request whose island has no queued work (or retired); reports stuck ones. */
        synchronized void reconcile(java.util.Set<IslandRegistry.PIsland> withWork, long now) {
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

    private static final java.util.concurrent.atomic.AtomicBoolean MAIN_SYNC_WAKE_POSTED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Any thread: an island stopped by a service request has released its
     * claim (or yielded before taking it). Post one idle-wait wake so an idle
     * Main serves it at once; a busy Main serves it at its next safe point and
     * vanilla delays the task anyway ({@code shouldRun}: +3 ticks without spare
     * time), so one outstanding wake is enough.
     */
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

    /**
     * The wake task. Server tasks also run from nested {@code managedBlock}
     * loops (chunk loads, Nether preparation, mods): serve only from the exact
     * monitor-free top-level wait drain, between complete tick phases, with no
     * accepted body, fence or island claim held. Otherwise the next safe point
     * serves the island.
     */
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
            // A tracking-tail request stops its island the same way: publish
            // for every island that is idle now (the drain task's ready pass).
            if (!IslandCommands.mainHoldsAnyClaim()) drainReadyMainTracking();
        } catch (Throwable thrown) {
            // MinecraftServer.doRunTask would swallow it: fail-stop instead.
            FailStops.<RuntimeException>rethrow(publishFatalAndSelectWinner(thrown));
        }
    }

    /**
     * Main-confined island-keyed work list. {@link #flush} runs every body under
     * one Main claim per island: a non-blocking pass first (try-claim; bodies
     * whose island is idle run immediately), then, for islands still busy, one
     * claim-waiter announcement to all of them at once and a blocking claim per
     * island (Main waits for the longest running unit, not the sum).
     * {@link #flushReady} is the non-blocking pass alone; {@link #flushReadyRequestingService}
     * never waits and leaves a standing service request with each busy island
     * whose work is overdue. A waiter's interest is announced only while Main is
     * actually waiting; a standing request is owned and reconciled by its
     * {@link IslandServiceRequests}. Bodies whose island is already Main-owned
     * (all-claims window, nested drain under a held claim, no fence required)
     * run inline. A failure cancels every not-yet-started body through
     * {@code cancel} and rethrows.
     */
    static final class IslandBuckets<T> {
        /** An island whose oldest queued task is this old is overdue. */
        static final long STALE_NANOS = 50_000_000L;
        /** {@link #waitForRemaining} starts its liveness sweep once a wait is this old. */
        static final long HEAL_AFTER_WAIT_NANOS = 50_000_000L;
        private final java.util.function.Consumer<T> body;
        private final java.util.function.BiFunction<T, Throwable, Throwable> cancel;
        private final java.util.function.ToLongFunction<T> publishedNanos;
        private final java.util.function.Predicate<T> urgent;
        private final IslandServiceRequests requests;
        private final java.util.LinkedHashMap<IslandRegistry.PIsland, java.util.ArrayDeque<T>> buckets =
                new java.util.LinkedHashMap<>();
        private final java.util.ArrayDeque<T> unclaimed = new java.util.ArrayDeque<>();
        /** Nullable: a matching task (and the rest of its bucket) waits for a later drain. */
        private java.util.function.Predicate<T> postpone;

        /**
         * {@code publishedNanos} (nullable) makes a task overdue once older than
         * {@link #STALE_NANOS}; {@code urgent} (nullable) makes a task overdue at
         * once. Both only matter to the overdue passes. {@code requests}
         * (nullable) owns standing service requests: required by
         * {@link #flushReadyRequestingService}, told after each served bucket.
         */
        IslandBuckets(java.util.function.Consumer<T> body,
                      java.util.function.BiFunction<T, Throwable, Throwable> cancel,
                      java.util.function.ToLongFunction<T> publishedNanos,
                      java.util.function.Predicate<T> urgent,
                      IslandServiceRequests requests) {
            this.body = body;
            this.cancel = cancel;
            this.publishedNanos = publishedNanos;
            this.urgent = urgent;
            this.requests = requests;
        }

        /**
         * Tasks matching {@code test} are not run by this drain: the bucket
         * stops at the first one and stays registered in order, so
         * {@link #drainRemaining} hands it back to the queue head.
         */
        void postponeWhile(java.util.function.Predicate<T> test) {
            this.postpone = test;
        }

        void add(IslandRegistry.PIsland owner, T item) {
            if (owner == null) unclaimed.add(item);
            else buckets.computeIfAbsent(owner, ignored -> new java.util.ArrayDeque<>()).add(item);
        }

        boolean isEmpty() {
            return unclaimed.isEmpty() && buckets.isEmpty();
        }

        /** Islands that still hold registered work (identity keys). */
        java.util.Set<IslandRegistry.PIsland> registeredOwners() {
            return buckets.keySet();
        }

        /** Pass 1 only: run what is idle now; busy islands stay registered. @return ran anything */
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

        /**
         * Island buckets whose island is idle now; unclaimed work stays
         * registered. {@code ownLevel}: each bucket runs with
         * {@link #mainCurrentLevel} set to its island's level (a drain outside
         * an entity phase). @return ran anything
         */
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

        /**
         * Non-blocking tail pass: pass 1, then a standing service request for
         * every still-busy island whose work is overdue (every busy island when
         * {@code requestAll}); one more pass 1 then serves an island whose unit
         * ended between the first pass and the request (it chose its successor
         * without seeing it). The rest stays registered. @return ran anything
         */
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
        java.util.ArrayList<T> drainRemaining() {
            java.util.ArrayList<T> out = new java.util.ArrayList<>();
            for (java.util.ArrayDeque<T> queue : buckets.values()) out.addAll(queue);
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
                // Registered until it completed: an abort cancels the rest; a
                // postponed remainder stays registered in order.
                if (complete) it.remove();
            }
            return ran;
        }

        /**
         * One island's bucket, under the claim just taken (or inherited). The
         * island's standing service request ends only after the bucket's
         * completion tails ran, so they find the island still stopped.
         */
        private boolean runBucket(IslandRegistry.PIsland owner, java.util.ArrayDeque<T> queue,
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

        private boolean overdue(java.util.ArrayDeque<T> queue, long now) {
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
            for (java.util.ArrayDeque<T> queue : buckets.values()) {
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
                // Pass 1: whatever is idle right now, no waiting.
                runIdle(false);
                if (!buckets.isEmpty()) waitForRemaining(false);
            } catch (Throwable thrown) {
                failure = publishFatalAndSelectWinner(thrown);
            }
            if (failure != null) abort(failure);
        }

        /**
         * Pass 2: announce a claim waiter on every registered island at once so
         * their units yield concurrently, then keep polling all of them: each is
         * claimed the moment its unit ends, whichever ends first, and its waiter
         * is withdrawn before its bodies run so its next unit is not held back
         * by the islands Main still waits for. Between rounds Main performs the
         * same services as the blocking mainClaim spin (routed batches an island
         * coordinator may be waiting on, chunk executors, forensics) and, when
         * {@code heal}, the region liveness sweep: at full cadence once the wait
         * has outlasted {@link #HEAL_AFTER_WAIT_NANOS}, before that at most one
         * sweep per {@link #HEAL_AFTER_WAIT_NANOS}.
         *
         * <p>Why: an island coordinator waiting on its own entity barrier heals
         * its domain ({@code healIslandBarrier}), so an ordinary wait here ends
         * when the running unit does. Sweeping every region of every level each
         * 2 ms of that wait cost Main 10-15 ms/tick of pure scanning on the
         * 2026-10-03 production profiles (40 players, ~24k chunks). The sweep
         * stays the backstop for a strand that the coordinator's own heal
         * missed (it heals once per pending value; EntityBarrierWatchdog fails
         * the unit after 3 s).
         *
         * <p>Used by the complete drains (exact turn, sprint, shutdown)
         * and the tracking tail; the MAIN_SYNC tail never blocks here.
         */
        private void waitForRemaining(boolean heal) {
            java.util.Set<IslandRegistry.PIsland> announced =
                    java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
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
                        // Waiting ends here for this island.
                        long now = System.nanoTime();
                        waited += now - waitedSince;
                        waitedSince = now;
                        if (announced.remove(owner)) owner.withdrawClaimInterest();
                        runBucket(owner, entry.getValue(), inherited, false);
                        // Registered until it completed: an abort cancels the rest.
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
                            // FIX11 c4: an island parked for the player order waits for
                            // observers that have not routed their commands yet; the interest
                            // announced here can keep them from starting. Withdraw it until the
                            // park ended (PlayerTickOrder.awaitParkForMain), then announce again.
                            java.util.List<IslandRegistry.PIsland> again = new java.util.ArrayList<>(announced);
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
                        java.util.concurrent.locks.LockSupport.parkNanos(20_000L);
                    }
                }
            } finally {
                // Islands never claimed (abort) withdraw their waiter here.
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

        private boolean runClaimed(IslandRegistry.PIsland owner, java.util.ArrayDeque<T> queue) {
            Throwable failure = null;
            boolean complete = false;
            java.util.ArrayList<MainSyncTask> outer = DEFERRED_TAILS.get();
            java.util.ArrayList<MainSyncTask> tails = new java.util.ArrayList<>();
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
                        // A peer W selected during release still forbids a normal return.
                        commitSuccessIfHealthy(() -> {});
                    } catch (Throwable releaseFailure) {
                        failure = FailStops.mergeFailureCapped(failure, releaseFailure);
                        failure = publishFatalAndSelectWinner(failure);
                    }
                }
            } finally {
                // Completion edges run claim-free (they may claim this same
                // island). Nested under another claimed bucket they wait for
                // the outermost release; every started permit is finished.
                if (outer != null) outer.addAll(tails);
                else failure = runDeferredTails(tails, failure);
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
            return complete;
        }

        /** @return false when a postponed task stopped the queue (it stays queued) */
        private boolean runQueue(java.util.ArrayDeque<T> queue) {
            T item;
            while ((item = queue.peek()) != null) {
                if (postpone != null && postpone.test(item)) return false;
                queue.poll();
                body.accept(item);
            }
            return true;
        }
    }

    // ---------------------------------------------------------------------
    // Main-owned tracker publications (IslandEntityTracking.MainTrackingTask), and chunks
    // that wait for the code of mods (VanillaChunkSends).
    // One TickTask per publication took the island claim per entity; here the
    // publications accumulate and one TickTask drains them island-bucketed.
    // ---------------------------------------------------------------------

    private static final java.util.concurrent.ConcurrentLinkedDeque<MainTrackingPublication> MAIN_TRACKING =
            new java.util.concurrent.ConcurrentLinkedDeque<>();
    private static final java.util.concurrent.atomic.AtomicBoolean MAIN_TRACKING_DRAIN_SCHEDULED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** A Main publication body with its abort path. */
    public interface MainTrackingPublication extends Runnable {
        /** The island the body needs, asked again at each drain; null = no island claim needed. */
        IslandRegistry.PIsland claimOwner();
        /** Called instead of {@link #run} when a Main drain aborts before this body. */
        void cancelUnrun();
        /** Wall nanos at publication; a stale publication asks its island to yield. */
        long publishedNanos();
    }

    /**
     * Queue a Main-owned tracker publication for the next drain of this tick
     * (or the next tick when Main is past its deadline - the same carry-over a
     * TickTask had). Never executes inline: the caller may still be unwinding a
     * tracker scope, and island claims are taken by the drain.
     */
    public static void publishMainTracking(MinecraftServer server, MainTrackingPublication publication) {
        MAIN_TRACKING.add(publication);
        if (MAIN_TRACKING_DRAIN_SCHEDULED.compareAndSet(false, true)) {
            server.schedule(new TickTask(server.getTickCount(), RegionScheduler::drainMainTracking));
        }
    }

    /** Main thread only: the scheduled drain body (non-blocking; busy islands stay queued). */
    private static void drainMainTracking() {
        // Cleared first: publications arriving after this poll get a new drain.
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

    /** Main-confined nesting depth of tracking drains (a publication may pump again). */
    private static int mainTrackingDrainDepth;

    /**
     * Main thread only. Publishes for every island that is idle now; publications
     * of busy islands stay queued (head, same order) for the next call - the
     * barrier pump, the next drain task, the post-tick boundary or the
     * level-tick tail ({@link #drainOverdueMainTracking}).
     * @return true if anything was published.
     */
    public static boolean drainReadyMainTracking() {
        return drainMainTracking(false);
    }

    /**
     * Level-tick tail catch-up — NON-BLOCKING, like {@link #drainOverdueMainSyncTicks}:
     * the ready pass, then a standing service request
     * ({@code PIsland.mainTrackingWanted}, {@link MainTrackingService}) for each
     * still-busy island whose oldest publication is older than
     * {@link IslandBuckets#STALE_NANOS}. That island stops at its next unit
     * boundary and wakes Main, which publishes at its next safe point (barrier
     * pump, drain task, post-tick boundary, idle wait) instead of spinning on the
     * running unit here. Publications keep their per-island queue order.
     */
    public static boolean drainOverdueMainTracking() {
        return drainMainTracking(true);
    }

    private static boolean drainMainTracking(boolean overdue) {
        if (MAIN_TRACKING.isEmpty()) {
            // No standing request may outlive the publications it was raised for.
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
            // This drain saw the whole queue: a request whose island has no
            // publication left (served, re-keyed, retired) ends here.
            if (mainTrackingDrainDepth == 1) {
                MainTrackingService.INSTANCE.reconcile(buckets.registeredOwners(), System.nanoTime());
            }
        } finally {
            mainTrackingDrainDepth--;
            java.util.ArrayList<MainTrackingPublication> busy = buckets.drainRemaining();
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
        // An idle eviction can retire the Region after lookup but before the pool's
        // in-lock ownsRuntime check. A fresh replacement starts with idleStreak=0, so one
        // retry is sufficient and cannot duplicate: enqueueRegionTask returns true only
        // after the task has escaped into the old queue; partial publication throws.
        for (int attempt = 0; attempt < 2; attempt++) {
            Region r = rs.regionFor(pos);
            if (exactRoot) {
                runRegionRootInlineIfHealthy(r, task);
                return;
            }
            // An already-held region/unit/Main claim is also execution authority.
            // Enqueueing behind that same claim would deadlock callers awaiting
            // their synchronous owner callback. The claim remains held through
            // the ordinary generation/failure body admission and callback.
            if (ownsCurrentContext(level, pos.getWorldPosition())) {
                runRootInlineIfHealthy(task);
                return;
            }
            // The pool chooses region-claim versus claim-free main-safe routing
            // while holding this exact region's admissionLock.  A direct check
            // here would let a domain-rebase cut publish between the check and
            // the body receipt/publication.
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
        // A2: evaluated in the REGION's timeline — an island region compared
        // against the global epoch would read as a permanent orphan and route
        // its queued work main-safe WHILE its unit phase runs (racing the
        // claim holder). "Done for its domain's current epoch" means no worker
        // will claim it again before the next unit dispatch, which cannot
        // start until the current drive completes — main-inline is safe.
        EpochDomain d = r.domain;
        // A2 ownership fix (2026-07-13 production log): an island-owned
        // region's queue must NEVER run on the claim-free main-safe lane while
        // async is live. The old "done for epoch + no unit in flight" reroute
        // was check-then-act: the island's next unit dispatches while the
        // rerouted task sits in the shared lane, and the task then executes
        // claim-free against the unit's phases — and on the EXECUTING thread's
        // timeline (a pumping coordinator of another island → detector
        // cross-domain trip on ordinary vanilla random ticks: SpreadingSnowy/
        // GrowingPlantHead/BuddingAmethyst storm at 05:01:08; main's stealOne →
        // the same race, silent). gate==1 arms are due at the island's next
        // unit: dispatchEntityPhase drains member queues under region claims,
        // in order, on the island's clock. Let them wait there.
        IslandRegistry.PIsland unitOwner = d.owner;
        if (unitOwner != null) {
            if (rs.asyncActive) {
                return false;
            }
            // Async collapsing/off with a unit still in flight: keep the old
            // conservative guard for the transition window.
            if (unitOwner.unitClaim.get()) {
                return false;
            }
        }
        long epoch = d.epoch;
        if (r.doneEpoch >= epoch) {
            return true;
        }
        // Dispatch has already stamped every region allowed to claim this epoch.
        // A region whose groupedEpoch is still old is an orphan: usually born by
        // indexMove or executeAt into empty territory after the snapshot. It may
        // be completed by healColorGate when empty, but queued work must not
        // claim it because lower-color orphans can appear after higher neighbors
        // have already passed eligible().
        return d.dispatchedEpoch == epoch && r.groupedEpoch != epoch;
    }

    public static void executeForEntity(Entity entity, Runnable task) {
        java.util.Objects.requireNonNull(entity, "entity");
        net.minecraft.world.level.Level level;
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

    /** R5 targeted wake: unpark up to {@code k} parked workers (see RegionWorkerPool.wake).
     *  Use at high-frequency submit sites; the no-arg wakeAll stays for bulk fan-outs. */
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

    /**
     * Run disjoint parts of a pure calculation on this same pool. False means
     * nothing was published or executed. If accepted, all entered parts have
     * physically returned before success or failure escapes to the caller.
     * Bodies must use captured inputs and disjoint outputs, never world state.
     */
    public static boolean tryRunEntityCalculation(int size, int minimumBatch, IntRangeTask body) {
        if (size < 0 || minimumBatch <= 0) throw new IllegalArgumentException("invalid calculation size");
        java.util.Objects.requireNonNull(body);
        RegionWorkerPool current = pool;
        return active && current != null && current.tryRunEntityCalculation(size, minimumBatch, body);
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

    /**
     * Ready publication for a region that may be retired concurrently (a peeked
     * neighbour). Returns false when the region is no longer ACTIVE and owned by
     * this runtime; the pool re-checks that under the region's admissionLock, so
     * the caller needs no monitor of the neighbour across root admission (only
     * the evictor re-arms while holding its own retiring region's monitor:
     * region -> neighbour -> pool, Main only). Region state and map identity
     * are monotonic, so a refusal re-read as still owned is a real lifecycle
     * rejection and stays loud.
     */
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

    /** Atomically publish a dense-region helper and its ready-lane signal. */
    public static boolean enqueueHelpTask(Region region, Runnable task) {
        if (ownsExactRootExecution(task)) {
            runRegionRootInlineIfHealthy(region, task);
            return true;
        }
        RegionizedServer owner = PER_LEVEL.get(region.level);
        if (owner == null || !owner.ownsRegion(region)) return false;
        RegionWorkerPool p = pool;
        if (p == null || !p.enqueueHelpTask(region, task)) return false;
        p.wake(1);
        return true;
    }

    /**
     * Attach an explicit failure terminal to a root without putting recovery logic in its
     * simulation body. Failed-generation sweep calls only the cancellation hook; normal
     * execution calls only {@code body.run()}. The local state is defensive -- pool queue
     * wrappers provide the generation-wide linearization edge, while this one guarantees
     * that an enqueue rejection and a detached queue entry cannot notify twice.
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
                // A peer W selected while this body was running must become the
                // observed terminal result before this wrapper exposes TERMINAL.
                throwWorkerFailureIfAny();
            } catch (Throwable thrown) {
                // This wrapper owns a terminal marker which failed-generation sweep
                // can observe independently of the outer queue wrapper.  Select the
                // exact W before publishing that marker; otherwise TERMINAL could be
                // visible during the unwind while the generation still looked healthy.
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

    /**
     * The exact player turn globally fences workers, but region topology still
     * needs an explicit lifetime witness: future topology callers must not be
     * able to mistake a claim-free inline body for a quiescent rebase point.
     * Open under region admission and close only after the inline root's W/body
     * terminal, exactly like an ExternalTask moved to mainSafeTasks.
     */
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

    /**
     * Submit an unaddressed callback for a later exclusive physical-Main turn.
     * Publication is not execution: even the Main owner of an in-progress operation
     * must return before this callback enters. Use {@link #executeAt} for spatial work.
     */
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

    /** Submit a pool-level task that the barrier pump may also steal (no claim-spins). */
    public static void enqueueGlobalMainSafe(Runnable task) {
        if (ownsExactRootExecution(task)) {
            runRootInlineIfHealthy(task);
            return;
        }
        RegionWorkerPool p = pool;
        if (p != null && p.enqueueGlobalMainSafe(task)) return;
        Throwable fatal = p == null ? workerFailureOrNull() : p.fatalFailureOrNull();
        if (fatal != null) {
            FailStops.<RuntimeException>rethrow(
                    cancelRejectedRoot(p, task, fatal));
        }
        MinecraftServer current = server;
        if (!active || p == null || p.isTerminated()) {
            if (current != null && !current.isSameThread()) {
                Throwable rejection = new IllegalStateException(
                        "main-safe task submitted off-main after scheduler termination");
                FailStops.<RuntimeException>rethrow(
                        cancelRejectedRoot(p, task, rejection));
            }
            runRootInlineIfHealthy(task);
            return;
        }
        Throwable rejection = new IllegalStateException(
                "main-safe task rejected at worker-pool drain boundary");
        FailStops.<RuntimeException>rethrow(
                cancelRejectedRoot(p, task, rejection));
    }

    /**
     * Submit a vanilla-single-writer body which may execute only on physical Main.
     *
     * <p>This queue deliberately does not use {@link #ownsExactRootExecution(Runnable)}:
     * only physical Main may drain it. The separately authenticated exact-player
     * actor ticket path executes synchronously under its exact-turn fence; it does
     * not enqueue here or authorize workers to consume this lane. Re-entry on the
     * real server thread runs inline through the same atomic success/failure gate
     * as every other root; all other live callers publish to the dedicated lane.
     */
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

    /**
     * Publish a physical-Main body to the main-only lane even from Main itself:
     * unlike {@link #enqueueGlobalMainOnly} it never runs inline, for a caller
     * that holds a partial claim set and needs the body to run outside it.
     */
    public static void enqueueMainOnlyLater(Runnable task) {
        RegionWorkerPool p = pool;
        if (p != null && p.enqueueGlobalMainOnly(task)) return;
        Throwable fatal = p == null ? workerFailureOrNull() : p.fatalFailureOrNull();
        Throwable rejection = fatal != null ? fatal
                : new IllegalStateException("main-only task rejected: no live worker pool");
        FailStops.<RuntimeException>rethrow(cancelRejectedRoot(p, task, rejection));
    }

    /** A2: submit an island tick-unit coordinator (dedicated lane — only the
     *  top-level worker loop starts units; coordinators never nest). */
    public static boolean enqueueUnit(Runnable task) {
        if (ownsExactRootExecution(task)) {
            runRootInlineIfHealthy(task);
            return true;
        }
        RegionWorkerPool p = pool;
        if (p != null && p.enqueueUnit(task)) return true;
        Throwable fatal = p == null ? workerFailureOrNull() : p.fatalFailureOrNull();
        if (fatal != null) {
            FailStops.<RuntimeException>rethrow(
                    cancelRejectedRoot(p, task, fatal));
        }
        return false;
    }

    /**
     * Generation-bound island-unit publication.
     *
     * <p>A {@code false} result is possible only before the task becomes visible,
     * when {@code expected} has already left unit admission.  A rejection by the
     * still-current running pool is an invariant failure and therefore selects W;
     * it is never converted into a skipped tick or a later retry.
     */
    static boolean enqueueUnit(RegionizedServer expected, Runnable task) {
        if (task == null) throw new NullPointerException("task");

        if (ownsExactExecutionTurn()) {
            synchronized (LIFECYCLE_LOCK) {
                if (!acceptsUnitForLocked(expected)) return false;
            }
            // Exact-turn ownership excludes a concurrent legal lifecycle
            // transition; do not hold LIFECYCLE_LOCK across a simulation body.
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

    /** A8 clock rebase: which async level owns this LevelTicks instance?
     *  (LevelTicks carries no level reference; the async slot registers both
     *  lanes on the RegionizedServer each tick.) Null = not an async lane. */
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

    /**
     * Pure global desire consumed by both the wall-phase snapshot and every
     * per-level mode latch. Keeping one predicate prevents a configured ON from
     * opening the synchronous player venue and autonomous island venues in the
     * same wall tick. Live-runtime and wall-phase state are separate cuts.
     */
    static boolean asyncModeWantedAtLevelHead() {
        return !FabroliaConfig.asyncFailClosedTripped
                && FabroliaConfig.regionEventScheduler
                && FabroliaConfig.useRegionColorGate()
                && FabroliaConfig.enableRegionThreading
                && !FabroliaConfig.disabled;
    }

    /** Hot-path async liveness flag (detector gate): maintained by the
     *  per-level mode latch; one static volatile read per setBlock. */
    private static volatile boolean asyncLive;

    public static boolean asyncLive() {
        return asyncLive;
    }

    static void updateAsyncLive() {
        asyncLive = anyAsyncActive();
    }

    /** Audit: async levels only (entity-save owner routing etc.). */
    public static java.util.List<RegionizedServer> allAsync() {
        if (!active) return java.util.Collections.emptyList();
        java.util.ArrayList<RegionizedServer> out = new java.util.ArrayList<>(2);
        for (RegionizedServer rs : PER_LEVEL.values()) {
            if (rs.asyncActive) out.add(rs);
        }
        return out;
    }

    /** A8: does ANY level currently run async islands? The main-context
     *  command fence keys on this (cheap: volatile reads over a tiny map). */
    public static boolean anyAsyncActive() {
        if (!active) return false;
        for (RegionizedServer rs : PER_LEVEL.values()) {
            if (rs.asyncActive) return true;
        }
        return false;
    }


    /** A2: is the worker pool alive? Coordinators bound their barrier pump on
     *  this so a unit stranded across shutdown exits instead of spinning. */
    public static boolean poolRunning() {
        RegionWorkerPool p = pool;
        return p != null && p.isRunning();
    }

    /** The live region generation still admits ordinary roots (false once its
     *  normal stop has begun or it failed); false without a region generation. */
    public static boolean admitsRoots() {
        RegionWorkerPool p = pool;
        return p != null && p.admitsRoots();
    }

    /** True when the calling thread is the coordinator currently running
     *  {@code owner}'s unit (sender redesign 2026-07-14: the unit's own
     *  packet-snapshot builds need no claim — they ARE the claim). */
    public static boolean isOwningCoordinator(IslandRegistry.PIsland owner) {
        return Thread.currentThread() instanceof RegionWorkerThread w
                && w.currentDomain != null && w.currentDomain.owner == owner;
    }

    /**
     * Cold-path ownership proof for a direct worker-to-Main blocking-wait guard.
     * A non-worker helper can legitimately hold an autonomous island claim, so
     * worker fields and the pool's causal token are not a complete witness.
     */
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

    /** Pump global/Main-safe dependencies without taking unrelated ready work
     * while the coordinator retains its own island claim. */
    static boolean workerHelpBarrierDependenciesOnce() {
        RegionWorkerPool p = pool;
        return p != null
                && Thread.currentThread() instanceof RegionWorkerThread me
                && p.workBarrierDependenciesOnce(me);
    }

    /**
     * Owner-first entity-barrier step.  This does not publish a new simulation
     * root: dispatch already published the exact region obligation and this
     * coordinator is executing inside its existing causal step.  The pool's
     * ordinary ready-entry transaction supplies claim exclusion, fatal-cut
     * admission, entity completion and the one barrier contribution.
     */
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

    /** Barrier-pump step. Physical Main consumes only explicit Main lanes;
     *  non-Main callers may additionally help the autonomous ready lane. */
    public static boolean stealOneRegionTask() {
        RegionWorkerPool p = pool;
        MinecraftServer current = server;
        boolean physicalMain = RegionalPlayerEntityTicksV2
                .isPhysicalServerThread(current);
        return p != null && p.stealOne(physicalMain);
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

    /** The level whose island tick failed first; null when nothing failed, or the failure came from elsewhere. */
    static ServerLevel failedLevelOrNull() {
        RegionWorkerPool p = pool;
        if (p == null) p = transitionPool;
        return p == null ? null : p.failedLevelOrNull();
    }

    /**
     * Accept a prepared success publication only if no generation-wide fatal
     * winner has linearized first. Unowned pool-backed commits use the exact
     * monitor used by {@link RegionWorkerPool#publishFatalFailure(Throwable)};
     * already-pinned causal commits use the generation's volatile W slot. The
     * orphan path uses the scheduler lifecycle monitor which owns orphanFatalFailure.
     */
    public static void commitSuccessIfHealthy(Runnable commit) {
        if (commit == null) throw new NullPointerException("commit");
        RegionWorkerPool causalOwner =
                RegionWorkerPool.currentThreadCausalOwnerOrNull();
        if (causalOwner != null) {
            // Its step/permit pins the generation, so both admission and terminal
            // W observations can stay lock-free. The callback consequently holds
            // neither lifecycle monitor and cannot create their former convoy.
            causalOwner.commitSuccessIfHealthy(commit);
            return;
        }
        // Unowned callers retain the canonical scheduler -> pool monitor order and
        // the cold atomic commit cut: no external lifetime pins this generation.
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
     * logical entry directly. A null return is an admitted direct body, not an
     * unchecked pool snapshot. It normally means no pool exists. The one other
     * case is the exact lifecycle owner finishing post-join persistence while a
     * healthy, terminated generation remains published as the failure authority.
     * The caller must finish either case through
     * {@link #finishNoPoolSuccessBody(Throwable)}.
     */
    private static RegionWorkerPool beginSuccessBodyIfHealthy() {
        synchronized (LIFECYCLE_LOCK) {
            RegionWorkerPool current = failureGateLocked();
            if (current != null) {
                if (lifecycleState == LifecycleState.STOPPING
                        && lifecycleOwner == Thread.currentThread()
                        && current.isTerminated()) {
                    // Worker join is the exclusive execution edge for the final
                    // clock/portal/arrival drain. The generation must stay published
                    // so a failure in one of those vanilla bodies still becomes its
                    // exact W. This empty commit is the atomic W-vs-entry cut; the
                    // matching terminal cut remains in finishNoPoolSuccessBody.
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
     * Terminal edge for a directly admitted body. Runtime activation may have
     * installed a pool from inside a no-pool body (the regions-on command is the
     * intentional case), while post-join teardown deliberately retains its
     * terminated pool as the failure authority. A clean return must therefore
     * commit against the gate which is current now, not merely reread the orphan
     * slot.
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

    /**
     * Run one fallible success-only stage only if it atomically wins body entry
     * before the current pool generation's first fatal Throwable.  Unlike
     * {@link #commitSuccessIfHealthy(Runnable)}, this method never invokes the
     * supplied body while holding the pool lifecycle monitor.
     */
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

    /** Allocation-free boolean form of {@link #runSuccessBodyIfHealthy(Runnable)}. */
    public static boolean callSuccessBooleanIfHealthy(
            java.util.function.BooleanSupplier body) {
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
     * Publish a failure caught by a Fabrolia physical-Main task. Vanilla's
     * BlockableEventLoop may log ordinary task exceptions and continue, so the
     * shared first-wins slot is the crash authority checked by tick boundaries.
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

    /** F2b: registration-time cell stamp for the persistent BE index. Deliberately
     *  NOT gated on {@code active} — the index must stay fresh across scheduler
     *  toggles; a level that never built a RegionizedServer has nothing to maintain
     *  (its first partitioned pass bulk-builds). Called under LevelMixin's
     *  addBlockEntityTicker lock, so stash order matches the vanilla list order. */
    public static void onBlockEntityTickerAdded(net.minecraft.world.level.Level level,
                                                TickingBlockEntity ticker) {
        if (!(level instanceof ServerLevel sl)) return;
        // Deliberately BEFORE the PER_LEVEL lookup and independent of `active`:
        // LevelChunk registers the wrapper while it still delegates to the real
        // BoundTickingBlockEntity. Lithium may replace that delegate with its
        // posless SLEEPING_BLOCK_ENTITY_TICKER before regions are enabled or
        // before this level has built a RegionizedServer.
        BlockPos pos = ticker.getPos();
        if (pos != null) {
            BLOCK_ENTITY_TICKER_POSITIONS.remember(ticker, pos.immutable());
        }
        RegionizedServer rs = PER_LEVEL.get(sl);
        if (rs != null) rs.stashPendingBeAdd(ticker);
    }

    /**
     * Resolve a wrapper's current position, falling back to the position seen
     * at registration. Routing only: ticking still consults the live
     * {@code getPos()} so a sleeping delegate remains a no-op.
     */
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

    /** See {@link RegionWorkerPool#drainMainOnlyBefore}. */
    static void drainMainOnlyBefore(long tick, IslandRegistry.PIsland island) {
        RegionWorkerPool p = pool;
        if (p != null) p.drainMainOnlyBefore(tick, island);
    }

    /**
     * R4 liveness backstop, called by the barrier pump while main idles.
     * Regions born MID-tick (an entity crossing into a fresh grid cell via
     * indexMove, an executeAt into empty territory) have no drain epilogue
     * and sit in no group — nobody else ever completes them, and ONE stale
     * lower-color orphan wedges every dependent transitively (live wedge
     * 2026-06-12: Server thread 203s at the entity barrier, one worker
     * spinning continuations, 29 parked). tryMarkDone carries every refusal
     * guard, so a blind pass is safe from any state; the orphan's entities
     * tick in their OLD region this tick (the grouped-where-it-was rule), so
     * completing it publishes no concurrent claim.
     *
     * <p>DIRTY SET (2026-10-03 profiles: a full O(regions) scan every 2 ms
     * cost Main 10-15 ms/tick at 40 players): only a domain with a pending
     * entity barrier can be wedged, and only its dispatch members
     * ({@link EpochDomain#healScope}) and their same-domain neighbours
     * (post-cut orphans) can hold it. The frequent pass visits exactly those;
     * an island domain only once its barrier is older than
     * {@link #ISLAND_HEAL_BACKSTOP_NANOS} (its coordinator heals its own
     * barrier first, {@code RegionizedServer.healIslandBarrier}). The full
     * scan over every region (stranded queues outside any scope, retained
     * claims, stall forensics) runs every {@link #FULL_HEAL_INTERVAL_NANOS},
     * or every {@link #LATE_BARRIER_NANOS} while some pending barrier is
     * older than that.
     */
    private static long lastHealNanos;
    /** Adaptive heal cadence: 2 ms after a pass with a real rescue (or a new
     *  global dispatch), doubling to a 16 ms ceiling while passes rescue
     *  nothing. Routine completions never reset it. */
    private static long healIntervalNanos = 2_000_000L;
    private static long lastFullHealNanos;
    /** Full-scan cadence of the backstop. */
    static final long FULL_HEAL_INTERVAL_NANOS = 1_000_000_000L;
    /** Two stranded-queue sightings count as consecutive only this close together. */
    static final long STRANDED_SIGHTING_WINDOW_NANOS = 100_000_000L;
    /** The full sweep's own pair window: consecutive full sweeps are up to 1 s apart. */
    static final long FULL_SWEEP_SIGHTING_WINDOW_NANOS = 2 * FULL_HEAL_INTERVAL_NANOS;
    /** A claim is reported as retained only after one acquisition stayed
     *  outside any claim body this long. Its CAS-to-stamp and stamp-to-release
     *  windows are microseconds; a holder that is merely descheduled or
     *  paused with Main for a GC moves on within a few heal passes. */
    static final long STALE_CLAIM_MIN_AGE_NANOS = 1_000_000_000L;

    /** Called at a global-domain entity dispatch on Main: a new Main-awaited
     *  epoch is exactly when new orphans can appear, so heal at full cadence
     *  again. Island dispatches (workers) leave Main's cadence alone. */
    static void resetHealBackoff() {
        MinecraftServer current = server;
        if (current != null && current.isSameThread()) healIntervalNanos = 2_000_000L;
    }

    /** Main thread: how long since the last admitted heal sweep began. */
    static long healSweepIdleFor(long now) {
        return now - lastHealNanos;
    }

    public static void healColorGate() {
        if (!active || !FabroliaConfig.useRegionColorGate()) return;
        runSuccessBodyIfHealthy(RegionScheduler::healColorGateEntered);
    }

    /** One admitted liveness-maintenance pass; nested executable roots keep their cuts. */
    private static void healColorGateEntered() {
        if (!active || !FabroliaConfig.useRegionColorGate()) return;
        throwWorkerFailureIfAny();
        // Main-thread caller only (the barrier pump) — plain fields suffice.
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

    /**
     * Frequent heal pass over one domain: its current dispatch members, then
     * the not-yet-done same-domain regions around them (a region born after
     * the cut holds a member's color gate exactly like the phantom blockers
     * {@code healIslandBarrier} sweeps, and a global one may hold queue work
     * that must drain before it can complete). The walk follows not-done
     * regions outward, so an orphan chain blocking a member transitively is
     * covered; it stops at completed regions. Only global-domain queue-only
     * dispatches run here; island coordinators own their own barrier healing.
     */
    private static boolean healDomainScope(RegionizedServer rs, EpochDomain d, long now) {
        if (d == null) return false;
        long epoch = d.epoch;
        if (d.dispatchedEpoch != epoch) return false;
        if (d.owner != null) return false;
        java.util.List<Region> scope = d.healScope;
        boolean effect = false;
        java.util.Set<Region> visited =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        java.util.ArrayDeque<Region> frontier = new java.util.ArrayDeque<>();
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
                    // Still not done (queue work, a claim): whatever blocks it
                    // may lie one cell further out.
                    if (!nb.hasSealedDone(epoch) && nb.doneEpoch < epoch) frontier.add(nb);
                }
            }
        }
        return effect;
    }

    /**
     * One region of a heal pass, in the region's own timeline. Returns true
     * only for a real rescue (orphan sealed, stranded queue work re-armed,
     * dead-holder recovery): routine seals racing the participant's own
     * completion keep the backoff.
     * {@code sightingWindowNanos}: how far apart two stranded-queue sightings
     * may be and still count as consecutive — the cadence of the calling pass.
     */
    private static boolean healRegion(RegionizedServer rs, Region r, long now,
                                      long sightingWindowNanos) {
        boolean effect = false;
        if (r.state() != RegionState.ACTIVE) return false;
        // A2: every check runs in the REGION's own timeline — with async
        // islands live, one heal pass covers the global lane and every
        // in-flight island barrier alike (a wedged island region gets
        // re-armed even after the global barrier finished, and never
        // against the wrong epoch).
        EpochDomain d = r.domain;
        long epoch = d.epoch;
        if (d.dispatchedEpoch != epoch) return false; // pre-dispatch: undecidable
        boolean wasSealedDone = r.hasSealedDone(epoch);
        ColorGate.tryMarkDone(r, rs);
        // Only an UNGROUPED seal is a rescue (an orphan nobody else completes);
        // a grouped participant sealed here merely raced its own completion.
        if (!wasSealedDone && r.hasSealedDone(epoch) && r.groupedEpoch != epoch) effect = true;
        // PRODUCTION WEDGE FIX (xaprosmp thread dump 2026-07-13): a
        // region with QUEUE-ONLY pending work (spawn/block-tick tasks
        // whose future main is pumping) has no re-arm path when it is
        // not owed an entity phase — a ready entry consumed-and-
        // dropped in the claim race stranded the pump with all 30
        // workers idle-parked. Re-arm only eligible, unwitnessed work:
        // blocked colors and next-epoch queues cannot be consumed yet.
        if (r.currentWorker() == null
                && (!r.queue().isEmpty() || !r.helpQueue.isEmpty())
                && ColorGate.inUnitWindow(r, rs)) {
            // Two consecutive sightings with no retained notification. A
            // scoped pass may skip a region for a while: an old sighting
            // does not count as the first of a consecutive pair.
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
        // Leaked-claim forensic: a claim nobody works blocks tryMarkDone and
        // neighbor eligibility forever — the other wedge shape this dump
        // could not distinguish. The holder's published currentRegion alone
        // cannot show that: workOnce and the halo belt publish the region
        // they hold, but stealOne never does and the island entity phase
        // publishes only one of the regions it holds (the 3.1.13 function
        // test reported a stealOne holder draining this region's queue as a
        // REAL retention). The claim ledger decides instead: a stamped
        // acquisition without its release stamp is inside its body, working
        // or stalled there. Only ONE acquisition (same claimSeq, so a holder
        // that re-claimed in between cannot pose as the old claim) seen
        // outside any body over three sightings and STALE_CLAIM_MIN_AGE_NANOS
        // is reported, with the values of the validated snapshot.
        Region.ClaimSnapshot claim = r.snapshotClaim();
        Thread holder = claim == null ? null : claim.holder();
        Region published = holder instanceof RegionWorkerThread w0 ? w0.currentRegion : r;
        if (claim == null || holder != r.currentWorker() || claim.seq() != r.claimSeq) {
            // Transition in flight: the publication read must belong to the
            // same acquisition as the ledger snapshot.
            r.staleClaimSightings = 0;
            r.staleClaimSeqSeen = -1L;
            r.staleClaimGenSeen = -1L;
        } else if (holder instanceof RegionWorkerThread hw && published != r) {
            // DEAD-HOLDER RECOVERY (2026-07-13): a claim held by a thread
            // that no longer exists can NEVER be released by its owner and
            // provably cannot be used by it either — force-release is the
            // one case where recovery cannot double-run the region. Live
            // holders are only ever REPORTED: releasing under a live
            // holder could put two threads in the same region.
            if (!holder.isAlive()) {
                LOGGER.error("[event-sched] DEAD WORKER CLAIM on region {} ({}): holder {} terminated "
                        + "without releasing (queue={} help={}) — force-releasing and re-arming",
                        Long.toHexString(r.gridKey), r.level.dimension().identifier(),
                        holder.getName(), r.queue().size(), r.helpQueue.size());
                r.staleClaimSightings = 0;
                r.staleClaimSeqSeen = -1L;
                r.staleClaimGenSeen = -1L;
                ((RegionWorkerThread) holder).currentRegion = null;
                r.stampRelease("heal-dead");
                r.release(holder);
                try {
                    if (!r.queue().isEmpty() || !r.helpQueue.isEmpty()) {
                        enqueueReady(r);
                        wakeWorkers(1);
                    }
                    ColorGate.tryMarkDone(r, rs);
                } finally {
                    // The dead holder opened this receipt at tryClaim.
                    // Recovery owns its exact synthetic completion tail.
                    r.finishClaimTransaction();
                }
                effect = true;
            } else if (claim.inBody()) {
                // Working (or stalled) inside its claim body: not retained.
                r.staleClaimSightings = 0;
                r.staleClaimSeqSeen = -1L;
                r.staleClaimGenSeen = -1L;
            } else if (r.staleClaimSeqSeen != claim.seq() || r.staleClaimGenSeen != claim.gen()) {
                // First sighting of THIS acquisition outside a body. The
                // generation is part of the key: a stamp in between means the
                // holder entered or left its body since.
                r.staleClaimSeqSeen = claim.seq();
                r.staleClaimGenSeen = claim.gen();
                r.staleClaimFirstSeenNanos = now;
                r.staleClaimSightings = 1;
            } else if (++r.staleClaimSightings >= 3
                    && now - r.staleClaimFirstSeenNanos >= STALE_CLAIM_MIN_AGE_NANOS
                    && now - lastStaleClaimLogNanos > 10_000_000_000L) {
                StackTraceElement[] hs = holder.getStackTrace();
                // Sampled after the snapshot: the stack shows this
                // acquisition only while the holder still has it.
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
                            + "(holderRegion={} holderDomain={} queue={} help={}). "
                            + "Holder stack, sampled after the last sighting:{}",
                            Long.toHexString(r.gridKey), r.level.dimension().identifier(),
                            holder.getName(), claim.seq(),
                            (now - r.staleClaimFirstSeenNanos) / 1_000_000L,
                            r.staleClaimSightings, ledger,
                            published == null ? "-" : Long.toHexString(published.gridKey),
                            hw.currentDomain == null || hw.currentDomain.owner == null
                                    ? "-" : ("island#" + hw.currentDomain.owner.id),
                            r.queue().size(), r.helpQueue.size(),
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

    /** Used by ParallelProcessor.isServerExecutionThread — region workers count as MC threads. */
    public static boolean isRegionWorker(Thread t) {
        return t instanceof RegionWorkerThread;
    }
}
