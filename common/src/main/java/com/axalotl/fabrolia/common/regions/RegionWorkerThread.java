package com.axalotl.fabrolia.common.regions;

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

    /** The one reusable serial entity cut; detached while in use on this worker. */
    RegionizedServer.IslandVisits idleIslandVisits;

    /** Ownership partition of the owner-local function body this thread is
     *  executing ({@link IslandFunctionScope}); thread-confined, null outside. */
    FunctionPartition functionScope;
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

    /** Thread-confined level-RNG stripes ({@code FabroliaRandomStriping.Stripes}). */
    public Object randomStripes;

    /** Listener-free sends/flushes this worker's current step holds back until the step
     *  ends ({@link ConnectionOutbox}); thread-confined, open only inside a step. */
    final ConnectionOutbox.WorkerScope outbound = new ConnectionOutbox.WorkerScope();

    RegionWorkerThread(Runnable target, String name) {
        super(target, name);
    }
}
