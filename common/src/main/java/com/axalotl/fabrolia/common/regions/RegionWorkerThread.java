package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import net.minecraft.world.entity.player.Player;

import java.util.function.IntConsumer;

/**
 * Marker thread subclass for region workers. Detected by
 * {@link com.axalotl.fabrolia.common.ParallelProcessor#isServerExecutionThread} so
 * vanilla code that checks "am I on the server tick thread" passes for region
 * workers too — region workers DO drive server-side entity ticks while they hold
 * a region claim, same semantic as Fabrolia-Tick-Pool workers.
 *
 * <p>{@code currentRegion} is set by {@link RegionWorkerPool#workerLoop} before
 * drain and cleared after. {@link FabroliaLocks#tickLockOr(Object)} reads it on
 * the hot path to pick a per-region monitor instead of a global static one —
 * plain field access (one volatile load), no ThreadLocal map lookup (per
 * memory: ThreadLocal.set/remove is expensive on the hot path).
 */
public final class RegionWorkerThread extends Thread {
    public volatile Region currentRegion;

    /** A2: the island timeline this worker is coordinating a tick unit for
     *  (set around IslandTickUnit execution, null otherwise). Secondary input
     *  to {@link RegionizedServer#domainForCreation} — a claimed region's own
     *  domain wins when present — and, later, the anchor for the island-local
     *  getGameTime redirect. */
    volatile EpochDomain currentDomain;

    /** Carrier-local level lookup only. Never grants a spatial or session claim. */
    RegionizedServer unitRuntime;

    /** Thread-confined memo of this worker's last {@code VisibleChunkReadSnapshot.get}: the snapshot, the key and
     *  the holder it answered. A snapshot never changes, so the memo answers exactly as the snapshot does. */
    public Object visibleMemoSnapshot;
    public long visibleMemoKey;
    public Object visibleMemoValue;

    /** Thread-confined memo of this worker's last {@link CompletedChunkLevels#get} page lookup (snapshot, page key,
     *  page or null); published snapshots never change. */
    CompletedChunkLevels levelsMemoSnapshot;
    long levelsMemoPageKey;
    byte[] levelsMemoPage;

    /** Thread-confined: the player whose turn this worker runs ({@link AsyncIslandPlayerTicks}); null outside. */
    Player turnPlayer;

    /** Thread-confined: the distant players at whose items this step looked ({@link DistantItems}). */
    final it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<Player> seenPlayers =
            new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>();

    /** Thread-confined: the running code looks at players and changes nothing ({@link DistantItems#onlyGlance}). */
    boolean onlyGlances;

    /** End of a worker step: an idle worker keeps no chunk map, and so no chunk and no closed level, in memory. */
    void clearReadMemos() {
        seenPlayers.clear();
        onlyGlances = false;
        visibleMemoSnapshot = null;
        visibleMemoValue = null;
        levelsMemoSnapshot = null;
        levelsMemoPage = null;
    }

    /** Thread-confined: this worker's {@code RegionWorkerPool} causal step token (the pool's ThreadLocal on other
     *  threads). */
    Object causalStep;

    /** Thread-confined: this worker's order-id execution state, created on first use by its owner (a ThreadLocal
     *  there on other threads). Opaque here. */
    Object orderExecution;

    /** Thread-confined: this worker's tracker publication and pairing-commit markers (a ThreadLocal in
     *  {@link IslandEntityTracking} on other threads). */
    final IslandEntityTracking.TrackingScope trackingScope = new IslandEntityTracking.TrackingScope();

    /** Coordinator-confined: a member group can execute from dispatch until the exact join.
     * Queue-only groups do not contribute to EpochDomain.entityPending. */
    boolean islandDispatchInFlight;

    /** This worker alone sets/clears its ACK. Main must match this very worker as
     * claim holder, its coordinating domain, and the exact active fence intent. */
    volatile Object parkedCommandFence;

    /** As {@link #parkedCommandFence}, for a unit parked at a phase boundary (the player order,
     *  before its entity phase): it lends its claim to every global fence, not only to the
     *  routed batch's own. */
    volatile Object parkedUnitFence;

    /** Exact post-queue, serial island entity phase; thread-confined and stacked. */
    IslandEntityPhaseScope exclusiveEntityPhase;

    /** Thread-confined: this worker handles a packet or a tick function at the head of its unit
     *  ({@link IslandClock#beforeTick}). */
    boolean beforeLevelTick;

    /** The one reusable serial entity cut; detached while in use on this worker. */
    RegionizedServer.IslandVisits idleIslandVisits;

    /** Carrier-confined preparation buffer and the scoped hint for a native table lookup. */
    RegionalHolderLookup idleHolderLookup;
    RegionalHolderLookup activeHolderLookup;

    /** A joined island entity pass keeps the setting sampled before its queue join.
     * Other preparations, including shared-clock sorts and chunk work, use the live setting. */
    public boolean allowsParallelCalculations() {
        if (readyOwner == null || Thread.currentThread() != this
                || FabroliaConfig.disabled || !FabroliaConfig.enableRegionThreading) return false;
        var scope = exclusiveEntityPhase;
        return scope == null ? FabroliaConfig.islandEntityParallel : scope.parallelCalculations;
    }

    /** Probe opaque table entries under the backend's non-blocking read protocol. This grants
     * no world access. Admission and physical join are tied to this worker's own pool generation. */
    boolean tryPrepareHolderRanges(int ranges, RegionScheduler.IntRangeTask probes) {
        return allowsParallelCalculations() && readyOwner.tryRunEntityCalculation(ranges, 1, probes);
    }

    /** A tracker page contains opaque references. Workers never call into the
     * level, the tracker, or a viewer, and cannot block on a stripe writer. A
     * declined preparation leaves the snapshot reader to capture its pages. */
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

    /** Same-generation calculation only. Helpers never encounter a live entity. */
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

    /** Ownership partition of the owner-local function body this thread is
     *  executing ({@link IslandFunctionScope}); thread-confined, null outside. */
    FunctionPartition functionScope;
    /** Thread-confined: the command of the command block that this worker runs, until its dispatch. It is proven
     *  for this island ({@link IslandCommands#routeCommandBlock}), unlike a command that a mod runs meanwhile. */
    String provenCommand;
    /** Design 12: a command-state command runs inline on this worker (CommandState). */
    public boolean commandStateInline;
    /** FIX11 c2 (B1): depth of the island command-block run on this worker ({@link CommandState#islandRun}). */
    int commandStateRunDepth;
    /** The run holds the command-state write side (taken at its first inline command), since when. */
    boolean commandStateRunHeld;
    long commandStateRunHeldSince;

    /** Thread-confined FULL-chunk lookup cache ({@link WorkerChunkCache});
     *  cleared after every worker step. */
    final WorkerChunkCache chunkCache = new WorkerChunkCache();

    /** R5 targeted wake: set (volatile) BEFORE the final lane re-check preceding park,
     *  cleared after park returns. Submitters publish work first, then scan these flags
     *  and unpark only as many workers as there are new units — Dekker-style: either the
     *  worker's re-check sees the task, or the submitter's scan sees the flag. Replaces
     *  the unpark-ALL storm (1.1s of Unsafe.unpark self-time, 2026-07-01 profile). */
    volatile boolean parked;

    /** Single-writer counters for this generation's operator summary; never synchronization inputs. */
    volatile long unitResumes;
    volatile long remoteCalculations;
    volatile long sensorSorts;
    volatile long remoteSensorRuns;
    volatile long remoteTrackerRuns;

    /** Exclusive entropy stripes of the currently attached worker step or island unit. */
    public Object randomStripes;

    /** Thread-confined: this worker's {@code Level.randValue}, see {@link com.axalotl.fabrolia.common.utils.RandomTickSequence}. */
    public int randomTickValue = java.util.concurrent.ThreadLocalRandom.current().nextInt();

    /** Swapped only by the carrier: held sends belong to the unit even while it is suspended. */
    ConnectionOutbox.WorkerScope outbound = new ConnectionOutbox.WorkerScope();

    private java.util.function.Consumer<Throwable> islandHeadExit;

    /** Only the top-level worker step can hand an island off, once and after physical cleanup. */
    void afterIslandHeadStep(java.util.function.Consumer<Throwable> handoff) {
        if (Thread.currentThread() != this || islandHeadExit != null) {
            throw new IllegalStateException("island handoff already occupied or not on carrier");
        }
        islandHeadExit = java.util.Objects.requireNonNull(handoff);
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
