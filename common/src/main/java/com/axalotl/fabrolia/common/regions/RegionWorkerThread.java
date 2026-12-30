package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.compat.mobs.MobAdmission;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.world.entity.player.Player;

import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Marker thread for region workers, recognized by
 * {@link com.axalotl.fabrolia.common.ParallelProcessor#isServerExecutionThread} so vanilla
 * server-thread checks pass while a worker holds a region claim.
 * {@link #currentRegion} is set around drain in {@link RegionWorkerPool#workerLoop} and read
 * by {@link FabroliaLocks#tickLockOr(Object)} as a plain volatile load instead of a ThreadLocal.
 */
public final class RegionWorkerThread extends Thread {
    public volatile Region currentRegion;

    /** Island timeline this worker coordinates a tick unit for; secondary input to
     *  {@link RegionizedServer#domainForCreation} (claimed region wins) and anchor for island {@code getGameTime}. */
    volatile EpochDomain currentDomain;

    /** Carrier-local level lookup only; never grants a spatial or session claim. */
    RegionizedServer unitRuntime;

    /** Thread-confined memo of the last immutable {@code VisibleChunkReadSnapshot.get}. */
    public Object visibleMemoSnapshot;
    public long visibleMemoKey;
    public Object visibleMemoValue;

    /** Thread-confined memo of the last immutable {@link CompletedChunkLevels#get} page lookup. */
    CompletedChunkLevels levelsMemoSnapshot;
    long levelsMemoPageKey;
    byte[] levelsMemoPage;

    /** Thread-confined player whose turn this worker runs ({@link AsyncIslandPlayerTicks}). */
    Player turnPlayer;

    /** Thread-confined distant players inspected by this step ({@link DistantItems}). */
    final ReferenceOpenHashSet<Player> seenPlayers = new ReferenceOpenHashSet<>();

    /** Thread-confined read-only player inspection flag ({@link DistantItems#onlyGlance}). */
    boolean onlyGlances;

    /** Cleared at step end so an idle worker retains no chunk map or closed level. */
    void clearReadMemos() {
        seenPlayers.clear();
        onlyGlances = false;
        visibleMemoSnapshot = null;
        visibleMemoValue = null;
        levelsMemoSnapshot = null;
        levelsMemoPage = null;
    }

    /** Thread-confined {@code RegionWorkerPool} causal step token (ThreadLocal on other threads). */
    Object causalStep;

    /** Thread-confined opaque order-id execution state (ThreadLocal on other threads). */
    Object orderExecution;

    /** Thread-confined tracker publication/commit markers ({@link IslandEntityTracking}). */
    final IslandEntityTracking.TrackingScope trackingScope = new IslandEntityTracking.TrackingScope();

    /** Coordinator-confined: member group in flight until join (queue-only groups skip entityPending). */
    boolean islandDispatchInFlight;

    /** Worker-written ACK; Main matches this worker as claim holder, its domain, and the active fence intent. */
    volatile Object parkedCommandFence;

    /**
     * Like {@link #parkedCommandFence}, for a unit parked at a phase boundary lending its claim to any global fence.
     */
    volatile Object parkedUnitFence;

    /** Post-queue serial island entity phase; thread-confined and stacked. */
    IslandEntityPhaseScope exclusiveEntityPhase;

    /** Thread-confined: handling a packet or tick function at unit head ({@link IslandClock#beforeTick}). */
    boolean beforeLevelTick;

    /** Reusable serial entity cut, detached while in use on this worker. */
    RegionizedServer.IslandVisits idleIslandVisits;

    /** Only set while running the parallel prefix of a mob turn. */
    MobTurn mobTurn;
    volatile MobAdmission.Work modMob;
    final ModMobTurn.Park turnPark = new ModMobTurn.Park();
    CrowdRandom crowdRandom;

    CrowdRandom enterVisit(CrowdRandom.Phase phase, int rank) {
        if (crowdRandom == null) crowdRandom = new CrowdRandom();
        crowdRandom.enter(phase, rank);
        return crowdRandom;
    }

    boolean isPoolWorker() { return readyOwner != null; }

    void runMobTurns(int count, MobBatch.Turns turns) {
        readyOwner.runMobTurns(count, turns);
    }

    /** Carrier-confined preparation buffer and scoped hint for native table lookup. */
    RegionalHolderLookup idleHolderLookup;
    RegionalHolderLookup activeHolderLookup;

    /** Joined island entity passes keep the pre-join setting; other preparations read the live config. */
    public boolean allowsParallelCalculations() {
        if (readyOwner == null || Thread.currentThread() != this || mobTurn != null
                || FabroliaConfig.disabled || !FabroliaConfig.enableRegionThreading) return false;
        var scope = exclusiveEntityPhase;
        return scope == null ? FabroliaConfig.islandEntityParallel : scope.parallelCalculations;
    }

    /** Probe opaque table entries under non-blocking reads on this worker's pool generation; grants no world access. */
    boolean tryPrepareHolderRanges(int ranges, RegionScheduler.IntRangeTask probes) {
        return allowsParallelCalculations() && readyOwner.tryRunEntityCalculation(ranges, 1, probes);
    }

    /** Shares a read-only pass of this unit's step in small parts. All see its clock; none may lend its claim meanwhile. */
    boolean tryReadInParts(int size, int part, RegionScheduler.IntRangeTask body) {
        if (!allowsParallelCalculations()) return false;
        EpochDomain domain = currentDomain;
        var next = new AtomicInteger();
        return readyOwner.tryRunEntityCalculation(size, 2 * part, (ignoredFrom, ignoredTo) -> {
            RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
            boolean outer = worker.islandDispatchInFlight;
            worker.islandDispatchInFlight = true;
            worker.currentDomain = domain;
            try {
                for (int from; (from = next.getAndAdd(part)) < size; ) body.run(from, Math.min(from + part, size));
            } finally {
                worker.currentDomain = null;
                worker.islandDispatchInFlight = outer;
            }
        });
    }

    /** Prepare opaque tracker pages without blocking on stripe writers; declined work falls back to the reader. */
    public static void prepareTrackerPages(int entries, int stripes, IntConsumer prepare) {
        // Below 32k dirty entries the join cost outweighs a cold stripe copy.
        if (entries < 32_768 || !(Thread.currentThread() instanceof RegionWorkerThread owner)
                || !owner.allowsParallelCalculations()) return;
        int runs = Math.min(4, stripes);
        owner.readyOwner.tryRunEntityCalculation(runs, 1, (from, to) -> {
            for (int i = from * stripes / runs; i < to * stripes / runs; i++) prepare.accept(i);
            RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
            if (worker != owner) worker.remoteTrackerRuns += to - from;
        });
    }

    /** Same-generation calculation only; helpers never touch a live entity. */
    public boolean tryRankSensor(int runs, RegionScheduler.IntRangeTask ranking) {
        if (!allowsParallelCalculations()) return false;
        boolean ranked = readyOwner.tryRunEntityCalculation(runs, 1, (from, to) -> {
            ranking.run(from, to);
            RegionWorkerThread executor = (RegionWorkerThread) Thread.currentThread();
            if (executor != this) executor.remoteSensorRuns += to - from;
        });
        if (ranked) sensorSorts++;
        return ranked;
    }

    /** Thread-confined ownership partition of the active owner-local function ({@link IslandFunctionScope}). */
    FunctionPartition functionScope;
    /** Thread-confined command-block text proven for this island ({@link IslandCommands#routeCommandBlock}). */
    String provenCommand;
    /** Command-state command runs inline on this worker ({@link CommandState}). */
    public boolean commandStateInline;
    /** Depth of the island command-block run on this worker ({@link CommandState#islandRun}). */
    int commandStateRunDepth;
    /** Whether the run holds the command-state write side (acquired on first inline command) and since when. */
    boolean commandStateRunHeld;
    long commandStateRunHeldSince;

    /** Thread-confined FULL-chunk lookup cache ({@link WorkerChunkCache}), cleared after each step. */
    final WorkerChunkCache chunkCache = new WorkerChunkCache();

    /** Dekker wake flag: set before the final lane re-check prior to park, cleared after;
     *  submitters publish work first, then unpark only as many parked workers as needed. */
    volatile boolean parked;
    WorkerCores.Group cacheGroup;

    /** Single-writer counters for operator summary; never synchronization inputs. */
    volatile long unitResumes;
    volatile long remoteCalculations;
    volatile long sensorSorts;
    volatile long remoteSensorRuns;
    volatile long remoteTrackerRuns;

    /** Exclusive entropy stripes of the attached worker step or island unit. */
    public Object randomStripes;

    /** Thread-confined {@code Level.randValue} ({@link com.axalotl.fabrolia.common.utils.RandomTickSequence}). */
    public int randomTickValue = ThreadLocalRandom.current().nextInt();
    /** 0: normal, 1: screening a quiet chunk, 2: found a reaction. */
    int randomTickProbe;

    /** Swapped only by the carrier so held sends stay with a suspended unit. */
    ConnectionOutbox.WorkerScope outbound = new ConnectionOutbox.WorkerScope();

    private Consumer<Throwable> islandHeadExit;

    /** Only the top-level worker step can register one island handoff, invoked after physical cleanup. */
    void afterIslandHeadStep(Consumer<Throwable> handoff) {
        if (Thread.currentThread() != this || islandHeadExit != null) {
            throw new IllegalStateException("island handoff already occupied or not on carrier");
        }
        islandHeadExit = Objects.requireNonNull(handoff);
    }

    /** Read only by the carrier after its physical step scopes are closed. */
    boolean hasIslandHeadStep() {
        return islandHeadExit != null;
    }

    void finishIslandHeadStep(Throwable failure) {
        var handoff = islandHeadExit;
        if (handoff != null) {
            islandHeadExit = null;
            handoff.accept(failure);
        }
    }

    private final RegionWorkerPool readyOwner;
    private final int readyIndex;
    /** Ordinary ready/unit selections since the last bounded lower-lane probe. */
    int regularSelections;
    boolean preferDependencyProbe;

    int readyIndex(RegionWorkerPool pool) {
        return readyOwner == pool ? readyIndex : -1;
    }

    RegionWorkerThread(Runnable target, String name) {
        this(target, name, null, -1);
    }

    RegionWorkerThread(Runnable target, String name, RegionWorkerPool owner, int index) {
        super(target, name);
        readyOwner = owner;
        readyIndex = index;
    }
}
