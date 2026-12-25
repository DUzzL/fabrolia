package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A1 — persistent island identity + shadow clocks (async-islands stage 1).
 *
 * <p>The BFS islands produced by {@link RegionizedServer#rebuildIslandsIfDirty}
 * are EPHEMERAL: ids permute on every rebuild, so nothing about an island can
 * persist — no per-island logical clock, no merge/split transaction, no
 * ownership handoff. This registry gives islands STABLE identities across
 * rebuilds by diffing the new BFS result against the previous cell→island
 * assignment:
 *
 * <ul>
 *   <li>a new island whose cells all belonged to one prior island keeps that
 *       identity;</li>
 *   <li>cells from several prior islands in one new island = a MERGE — the
 *       prior island contributing the most cells survives (ties: lowest id),
 *       the others retire into it;</li>
 *   <li>a prior island whose cells land in several new islands = a SPLIT —
 *       the largest fragment keeps the identity, the rest are born fresh;</li>
 *   <li>cells never seen before join their island or found a new one.</li>
 * </ul>
 *
 * <p>SHADOW CLOCKS: every island carries the logical tick counter and
 * deadline accounting it WOULD have if it ticked independently at its own
 * measured cost (Σ member-region entity-phase EWMAs vs the 50 ms budget).
 * Stage 1 changes NOTHING observable — all islands still execute inside the
 * global tick — but the shadow data validates the deadline scheduler model
 * against real workloads and feeds {@code /fabrolia islands}. Later stages
 * (see docs/ASYNC-ISLANDS.md) swap the shadow advance for real per-island
 * drive; the merge/split events recorded here are exactly the transaction
 * boundaries that will need quiesce/transfer.
 *
 * <p>Threading: mutated only on the server thread at level-tick HEAD
 * (rebuild diff + shadow advance); read by the command on the same thread.
 * Self-checking: after every rebuild the registry's cell→id view must map
 * 1:1 onto the BFS result — a mismatch logs and rebuilds the registry from
 * scratch (identities reset, observable behavior unaffected).
 */
public final class IslandRegistry {

    static final java.util.concurrent.atomic.AtomicLong GEN_COUNTER =
            new java.util.concurrent.atomic.AtomicLong();

    /** Dimension tag for flight-recorder records — island ids are per-level
     *  and collide across dimensions (user report 2026-07-13: "island#1" was
     *  ambiguous). Set once by the owning RegionizedServer. */
    volatile String dim = "?";

    private static final long TICK_BUDGET_NANOS = 50_000_000L;
    /** Shared empty snapshot for {@link PIsland#servercoreRandomTickChunks}. */
    public static final it.unimi.dsi.fastutil.longs.LongArrayList NO_CHUNKS =
            new it.unimi.dsi.fastutil.longs.LongArrayList(0);

    /** Persistent island state. */
    public static final class PIsland {
        public final long id;
        public final LongOpenHashSet cells = new LongOpenHashSet(8);
        /** Logical tick — shadow in sync mode, REAL once async is live (unit
         *  bookkeeping is the single writer then; volatile for command/API
         *  readers on other threads). */
        public volatile long logicalTick;
        /** Accumulated lag (nanos of deadline debt at its own cost). */
        public volatile long lagNanos;
        /** Last cost (shadow: Σ member EWMAs; async: measured unit wall time). */
        public volatile long costNanos;
        /** The shorter of the last two unit wall times (async only): Main's clock waits for an
         *  island that keeps its pace ({@link MainClock#keepsPace}), and one unit stretched by a
         *  stall (a routed body Main served late, a GC pause) does not exempt the island. */
        public volatile long paceCostNanos;
        /** The L at which this island's last unit attempt held on an open halo frontier until
         *  Main's pending topology rebuild, and the level's rebuild count then
         *  ({@code RegionizedServer.topologyRebuilds}); {@link MainClock#heldForRebuild}.
         *  Written in the attempt's HOLD commit, count first. */
        public volatile long frontierHeldTick = Long.MIN_VALUE;
        public volatile long frontierHeldRebuild;
        /** This island's clock left Main's tick for good ({@link MainClock#restarts}): the next topology
         *  rebuild gives its cells a new identity on Main's clock. Set by the pacer and by the switch
         *  to async mode, never cleared (the identity retires). */
        public volatile boolean clockRestartWanted;
        /** nanoTime of the last clock restart that skipped a backlog here (0 = never). */
        volatile long backlogSkippedNanos;
        /** Main-only sort scratch: {@link #costNanos} frozen at the head of
         *  the deadline drive. Sorting directly on the volatile crashed the
         *  server (TimSort "Comparison method violates its general contract",
         *  2026-07-17): completing units rewrite costNanos concurrently with
         *  main's sort, so the comparator saw a key move mid-sort. */
        public long driveSortCost;
        public final long bornGameTime;
        /** Raw game time when the island retired (0 while live): a timer basis
         *  that names a retired island reads its final L plus the wall time
         *  since ({@link TimerClocks}). */
        public volatile long retiredWallTime;

        // ---- A2 real scheduler state (consumed by IslandTickUnit) ----
        /** This island's scheduling timeline — its epoch advances once per tick
         *  unit. Follows the persistent identity through merges/splits (survivor
         *  keeps its domain; fresh fragments start a fresh one); member regions
         *  are re-pointed by RegionizedServer's rebuild assignment pass. */
        final EpochDomain domain = new EpochDomain();
        /** BEs registered from THIS island's own unit execution (worker
         *  context, under LevelMixin's registration lock) — ticked by the
         *  unit's BE pass the same tick, exactly like vanilla's direct-list
         *  add during the entity phase. Guarded by its own monitor (cold). */
        final ArrayList<net.minecraft.world.level.block.entity.TickingBlockEntity> pendingUnitBes =
                new ArrayList<>(4);

        public record StampedEvent(net.minecraft.world.level.BlockEventData ev, long gen) {}

        private final ArrayList<StampedEvent> pendingStampedEvents = new ArrayList<>(8);
        final ArrayList<net.minecraft.world.level.BlockEventData> nextUnitEvents = new ArrayList<>(4);
        /** The current unit's live ordered queue. All queue mutations share
         * pendingBlockEvents; execution removes ONE event before its callback,
         * preserving dedup and clearBlockEvents for the unconsumed suffix. */
        private final it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet<net.minecraft.world.level.BlockEventData>
                unitBlockEvents = new it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet<>();
        // The prefix present at the start of a FIFO wave runs before any of its callbacks'
        // new posts. Keep one live set: cancellation and dedup still see the entire suffix.
        private int waveRemaining;
        private int eventWave;
        /** Dedup for the drive+lane duplicate race: a queued-but-not-started
         *  unit must not be enqueued again. The flag stays set through the
         *  task's claim attempt so opportunistic c2me incremental saves yield
         *  to pending simulation work. {@link IslandUnitAdmission} covers the
         *  second window — a task that started while its predecessor held the
         *  claim but reaches the claim only after that predecessor rolled L. */
        public int[] eventStashDepths() { // [stamped, nextUnit] — diagnostics
            synchronized (pendingBlockEvents) {
                return new int[]{pendingStampedEvents.size(), nextUnitEvents.size()};
            }
        }
        public final java.util.concurrent.atomic.AtomicBoolean submitQueued =
                new java.util.concurrent.atomic.AtomicBoolean();
        /**
         * Exact publication cut between the autonomous pacer and one global
         * {@code /tick sprint} frame. Every writer of {@link #submitQueued}
         * in {@link IslandTickUnit} holds this monitor. Main installs the
         * per-island sprint fence through this monitor; the server-wide fence
         * crosses this monitor once per island before trusting submitQueued.
         * Thus an old pacer observation lands wholly before the handshake (and
         * is drained) or wholly after it (and is refused).
         */
        final Object unitAdmissionLock = new Object();
        volatile boolean globalSprintFenced;
        volatile IslandTickUnit.GlobalSprintRequest globalSprintRequest;
        private final ArrayList<net.minecraft.world.level.BlockEventData> pendingBlockEvents =
                new ArrayList<>(4);

        void stashBlockEvent(net.minecraft.world.level.BlockEventData ev, long gen) {
            synchronized (pendingBlockEvents) {
                pendingStampedEvents.add(new StampedEvent(ev, gen));
            }
        }

        void captureUnitBlockEvent(net.minecraft.world.level.BlockEventData ev) {
            synchronized (pendingBlockEvents) {
                unitBlockEvents.add(ev);
            }
        }

        /** Preserve the previous eligibility order without detaching the
         * queued suffix from its dedup/cancellation owner. The level's block
         * event lock covers this transfer and every admission/dequeue. */
        void prepareUnitBlockEvents() {
            synchronized (pendingBlockEvents) {
                waveRemaining = 0;
                eventWave = -1;
                if (pendingStampedEvents.isEmpty() && nextUnitEvents.isEmpty()) return;
                var merged = new it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet<net.minecraft.world.level.BlockEventData>();
                for (StampedEvent event : pendingStampedEvents) merged.add(event.ev());
                merged.addAll(nextUnitEvents);
                merged.addAll(unitBlockEvents);
                pendingStampedEvents.clear();
                nextUnitEvents.clear();
                unitBlockEvents.clear();
                unitBlockEvents.addAll(merged);
            }
        }

        net.minecraft.world.level.BlockEventData pollUnitBlockEvent() {
            synchronized (pendingBlockEvents) {
                if (unitBlockEvents.isEmpty()) {
                    eventWave = 0;
                    return null;
                }
                if (waveRemaining == 0) {
                    waveRemaining = unitBlockEvents.size();
                    eventWave++;
                }
                waveRemaining--;
                return unitBlockEvents.removeFirst();
            }
        }

        /** Only the serial event drain reads this during a callback; producers never write it. */
        int eventWave() {
            return eventWave;
        }

        ArrayList<net.minecraft.world.level.BlockEventData> takeCapturedBlockEvents() {
            synchronized (pendingBlockEvents) {
                waveRemaining = 0;
                eventWave = 0;
                if (unitBlockEvents.isEmpty()) return null;
                var out = new ArrayList<>(unitBlockEvents);
                unitBlockEvents.clear();
                return out;
            }
        }

        boolean clearBlockEvents(java.util.function.Predicate<net.minecraft.world.level.BlockEventData> filter) {
            synchronized (pendingBlockEvents) {
                boolean changed = pendingStampedEvents.removeIf(event -> filter.test(event.ev()));
                changed |= nextUnitEvents.removeIf(filter);
                int prefix = waveRemaining;
                var it = unitBlockEvents.iterator();
                while (it.hasNext()) {
                    boolean inWave = prefix-- > 0;
                    if (filter.test(it.next())) {
                        it.remove();
                        if (inWave) waveRemaining--;
                        changed = true;
                    }
                }
                return changed;
            }
        }

        /** Retry stamp (informational only under the drain-all model). */
        long genForNextUnit(long unitL) {
            return unitL + 1;
        }

        void restashBlockEvent(net.minecraft.world.level.BlockEventData ev, long gen) {
            synchronized (pendingBlockEvents) {
                pendingStampedEvents.add(new StampedEvent(ev, gen));
            }
        }

        void stashNextUnitEvent(net.minecraft.world.level.BlockEventData ev) {
            synchronized (pendingBlockEvents) {
                nextUnitEvents.add(ev);
            }
        }

        ArrayList<StampedEvent> takeAllStampedEvents(long nowGen) {
            synchronized (pendingBlockEvents) {
                ArrayList<StampedEvent> out = null;
                if (!pendingStampedEvents.isEmpty()) {
                    out = new ArrayList<>(pendingStampedEvents);
                    pendingStampedEvents.clear();
                }
                if (!nextUnitEvents.isEmpty()) {
                    if (out == null) out = new ArrayList<>();
                    for (net.minecraft.world.level.BlockEventData ev : nextUnitEvents) {
                        out.add(new StampedEvent(ev, nowGen));
                    }
                    nextUnitEvents.clear();
                }
                return out;
            }
        }

        void stashStamped(StampedEvent se) {
            synchronized (pendingBlockEvents) {
                pendingStampedEvents.add(se);
            }
        }

        /** Coordinator-only: fresh BEs still waiting for MAIN's beCells fold
         *  (pendingBeAdds drains at MAIN cadence). An island running faster
         *  than main (per-island rate, sprint, /tick rate ramps) must keep
         *  ticking them island-side or their lifecycle stretches to main's
         *  pace — caravan at island rate 40 paced at 20; stricter engines
         *  broke one stroke in (2026-07-17). */
        final ArrayList<net.minecraft.world.level.block.entity.TickingBlockEntity> carryBes =
                new ArrayList<>(4);

        /**
         * FIX11 26.4 (owner question 8): NeoForge's fresh block entities of this island's chunks,
         * loaded ({@code onLoad}) by its unit at the head of its block-entity phase
         * ({@link FreshBlockEntities}).
         */
        final java.util.concurrent.ConcurrentLinkedQueue<net.minecraft.world.level.block.entity.BlockEntity>
                freshBlockEntities = FreshBlockEntities.newQueue();

        /** What the light engine hears of at the end of this island's tick. */
        final OwedLight light = new OwedLight();

        /** Coordinator, once per unit: swap out mid-unit registrations. */
        ArrayList<net.minecraft.world.level.block.entity.TickingBlockEntity> drainPendingUnitBes() {
            synchronized (pendingUnitBes) {
                if (pendingUnitBes.isEmpty()) return null;
                ArrayList<net.minecraft.world.level.block.entity.TickingBlockEntity> out =
                        new ArrayList<>(pendingUnitBes);
                pendingUnitBes.clear();
                return out;
            }
        }

        /** Chunk-packet snapshot requests (2026-07-14 sender redesign): keys of
         *  chunks whose full packet the sender wants. The unit drains these at
         *  end-of-unit — everything is coherent under the unit claim, so packet
         *  construction needs NO per-packet claim acquisition (the old design
         *  parked MAIN behind island units per send: a flying real client left
         *  main at ~30ms until disconnect). Deduped via the companion set. */
        final java.util.concurrent.ConcurrentLinkedQueue<Long> pendingChunkSnapshots =
                new java.util.concurrent.ConcurrentLinkedQueue<>();
        final java.util.Set<Long> pendingSnapshotKeys =
                java.util.concurrent.ConcurrentHashMap.newKeySet();

        /** Main-side claim waiters (mainClaim spins, the global fence, island
         *  bucket waits, topology/save quiesce intents) announce interest here
         *  so rate/sprint chaining yields (2026-07-14 fence-starvation fix).
         *  A COUNT, not a saved/restored flag: every waiter announces once on
         *  entry and withdraws exactly once on exit, so an interleaved scope
         *  (nested or failed) can neither drop a
         *  live waiter's interest nor restore a stale one that would stop the
         *  island forever. Yield decisions read {@link #mainInterest()}. */
        private final java.util.concurrent.atomic.AtomicInteger claimWaiters =
                new java.util.concurrent.atomic.AtomicInteger();

        public void announceClaimInterest() {
            claimWaiters.incrementAndGet();
        }

        public void withdrawClaimInterest() {
            if (claimWaiters.decrementAndGet() < 0) {
                claimWaiters.incrementAndGet();
                throw new IllegalStateException("island#" + id + "/gen" + gen
                        + " claim interest withdrawn more often than announced");
            }
        }

        /** True while at least one Main-side claim waiter is announced. */
        public boolean claimInterestAnnounced() {
            return claimWaiters.get() > 0;
        }
        /** Second, independent interest flag raised and lowered ONLY by the
         *  entity-status tick-head drain (escalation after repeated deferrals,
         *  see PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions).
         *  Never saved/restored by anyone, so no mainClaim scope can strand
         *  it; read through {@link #mainInterest()}. */
        public volatile boolean statusClaimWanted;
        /** Third, independent interest flag: a standing MAIN_SYNC service
         *  request. Raised and lowered ONLY by Main's MAIN_SYNC drain
         *  ({@code RegionScheduler.MainSyncService}) when this island holds
         *  overdue Main-owned entity work while a unit runs: the island stops
         *  at its next unit boundary and Main runs the work at its next safe
         *  point instead of spinning on the running unit. Never saved/restored. */
        public volatile boolean mainSyncWanted;
        /** Main-confined: when {@link #mainSyncWanted} was raised (stuck forensics). */
        long mainSyncWantedSinceNanos;
        /** Fourth interest flag, same contract as {@link #mainSyncWanted}: a
         *  standing request of the Main tracking tail
         *  ({@code RegionScheduler.MainTrackingService}) for overdue Main-owned
         *  tracker publications. Never saved/restored. */
        public volatile boolean mainTrackingWanted;
        // Main writes under the player claim; only ordinary pacer admission
        // observes the hint. It is not a waiter, a claim, or an ordering permit.
        volatile long rideListenerUntil;
        /** Main-confined: when {@link #mainTrackingWanted} was raised (stuck forensics). */
        long mainTrackingWantedSinceNanos;
        /** True while a standing Main service request stops this island at its
         *  next unit boundary; whoever sees it free wakes Main. */
        public boolean mainServiceWanted() {
            return mainSyncWanted || mainTrackingWanted;
        }
        /** True while Main has announced interest in this island's claim:
         *  unit admission, chaining and the pacer yield. */
        public boolean mainInterest() {
            return claimInterestAnnounced() || statusClaimWanted || mainSyncWanted || mainTrackingWanted;
        }
        /** Maps of other mods that this island has for itself ({@link IslandModState}), by field. */
        final Map<String, Map<Object, Object>> modState = new java.util.concurrent.ConcurrentHashMap<>(4);
        /** Diagnostics: units launched by chaining/pacer since creation. */
        public volatile long chainedUnits;

        /** Monotonic creation generation — ids are reused, gen never is. */
        public final long gen = GEN_COUNTER.incrementAndGet();
        /** Operator alias (optional; survives with this identity through
         *  rebuilds; on split it stays with the identity-keeping fragment). */
        public volatile String alias;
        public volatile String labelCache;
        public volatile long labelCacheNanos;
        /** Set when a rebuild removes this identity (merged away, split-replaced,
         *  or emptied). A retired object must never be dispatched again: the
         *  pacer, chaining, and submitUnit all check it — its cells belong to
         *  OTHER islands now and dispatching would double-drive them. */
        public volatile boolean retired;
        /** Unit-claim ledger: who took unitClaim and when (retained-claim
         *  forensics — the 2026-07-14 silent fence freezes; extended for the
         *  2026-07-23 all-workers-idle production wedges, task #25). Set on
         *  every successful acquire via {@link #noteClaim}, cleared on release
         *  via {@link #clearClaim}. An island unit may remain logically claimed
         *  between physical slices; then only claimHolder is null and the original
         *  site and acquisition time remain intact. No worker can lend the claim
         *  to Main while detached. */
        public volatile String claimSite;
        public volatile long claimSiteNanos;
        public volatile Thread claimHolder;
        public volatile long claimWallMillis;

        /** Record the successful acquisition of {@link #unitClaim} by the
         *  CURRENT thread. Must be the first statement after every winning
         *  CAS; pure field writes — cannot throw. */
        public void noteClaim(String site) {
            claimSite = site;
            claimSiteNanos = System.nanoTime();
            claimWallMillis = System.currentTimeMillis();
            claimHolder = Thread.currentThread();
        }

        void suspendClaimHolder() {
            claimHolder = null;
        }

        void resumeClaimHolder() {
            claimHolder = Thread.currentThread();
        }

        /** Clear the ledger; call immediately BEFORE {@code unitClaim.set(false)}
         *  so no reader ever sees a released flag with stale holder data. */
        public void clearClaim() {
            claimSite = null;
            claimHolder = null;
            claimSiteNanos = 0;
        }

        /** One-line human report of the current ledger for the stuck logs and
         *  {@code regions debug claims}: site, holder identity + liveness +
         *  thread state, age, wall acquisition time. Reads are racy by design
         *  (forensics of a possibly-corrupt state must not synchronize). */
        public String claimReport() {
            String site = claimSite;
            Thread h = claimHolder;
            long acqN = claimSiteNanos;
            long wall = claimWallMillis;
            StringBuilder sb = new StringBuilder(96);
            sb.append("flag=").append(unitClaim.get())
              .append(" site='").append(site).append('\'');
            if (h == null) {
                sb.append(site == null ? " holder=<none-recorded>" : " holder=<detached>");
            } else {
                sb.append(" holder='").append(h.getName())
                  .append("' alive=").append(h.isAlive())
                  .append(" state=").append(h.getState());
            }
            sb.append(" ageMs=").append(acqN == 0 ? -1 : (System.nanoTime() - acqN) / 1_000_000L)
              .append(" acquiredAt=").append(wall == 0 ? "-" : java.time.Instant.ofEpochMilli(wall).toString());
            return sb.toString();
        }

        /** Holder's LIVE stack (what it is doing NOW — an idle worker here is
         *  the proof of a leaked release), bounded frames. Empty when no
         *  holder is recorded or the thread is gone. */
        public String holderLiveStack(int maxFrames) {
            Thread h = claimHolder;
            if (h == null || !h.isAlive()) {
                return "<no live holder thread>";
            }
            StackTraceElement[] st = h.getStackTrace();
            StringBuilder sb = new StringBuilder(256);
            for (int i = 0; i < st.length && i < maxFrames; i++) {
                sb.append("\n      at ").append(st[i]);
            }
            return sb.length() == 0 ? "<no frames>" : sb.toString();
        }
        /** Pacing generation: bumped by every temporal-session change affecting
         *  this island. complete() publishes appliedPacingGen so commands can
         *  confirm the running unit observed the new pacing at a unit boundary. */
        public volatile long pacingGen;
        public volatile long appliedPacingGen;
        /** Task #43 — cross-dimension cadence coupling (CrossDimLinks): when
         *  set, {@code IslandTickUnit.complete()} rolls the deadline at the
         *  coupling's shared rate instead of this island's own target, so
         *  linked Overworld↔Nether members advance in drift-free lockstep.
         *  Written on main only (link manager); null = uncoupled. */
        public volatile CrossDimLinks.Coupling crossDimCoupling;
        /** Frontier halo cells owned by this island for WRITE-DOMAIN purposes
         *  (1-cell closure around the populated core). Regions here carry the
         *  island's domain so vanilla edge mutations (fluid spread, fire, piston
         *  heads) stay inside one timeline. Empty halo cells contribute no tick
         *  work; a newly FULL halo supplies scheduled work only with its own
         *  complete owned write halo, or after rebuild adopts it as core.
         *  Rebuilt every topology pass on main. */
        public final LongOpenHashSet haloCells = new LongOpenHashSet();
        /** Spawn-pass geometry memo, used only while holding this island's
         *  unit claim; live ownership is rechecked at every pass entry. */
        public final NaturalSpawnChunks.Memo naturalSpawnChunks = new NaturalSpawnChunks.Memo();
        /** Cross-dimension arrival cohorts routed to this island; published
         *  whole at the unit head (monitor-guarded, rebuild-carried). */
        public final java.util.ArrayList<CrossDimArrivals.StagedOp> pendingArrivals =
                new java.util.ArrayList<>(4);

        // Profiler metrics (single-writer: the unit coordinator).
        public volatile long emaUnitNanos;
        public volatile long maxUnitNanos;
        public volatile long unitsCompleted;
        // Reader-side TPS window state (main-thread command/HUD readers only).
        // Cached so one reader never consumes/reset the sample for another;
        // NaN until the first complete window (shown as "measuring"); the
        // value spans the last five seconds, refreshed every second.
        final TpsWindow tpsWindow = new TpsWindow(TpsWindow.ONE_SECOND_NANOS, Double.NaN, 5);

        /** Next tick deadline (nanos, System.nanoTime domain); 0 = unscheduled. */
        public volatile long nextDeadlineNanos;
        /** Unit claim: true across all slices of one tick, including the detached
         *  barrier wait, or while Main holds the island quiesced. */
        public final java.util.concurrent.atomic.AtomicBoolean unitClaim =
                new java.util.concurrent.atomic.AtomicBoolean();
        /**
         * A unit is queued or runs, or somebody else holds the claim. The queue flag comes first: a unit that starts
         * takes the claim before it gives that flag back, so a look at the claim first can miss it in both places.
         */
        boolean unitInFlight() {
            return submitQueued.get() || unitClaim.get();
        }
        final IslandWorkContext executionContext = new IslandWorkContext();
        final AfterIslandTick afterTick = new AfterIslandTick();
        /** Non-Main claim admission for one autonomous unit/body. */
        public boolean tryClaimAutonomousWork() {
            synchronized (unitAdmissionLock) {
                return !NetherPortalTransfers.blocksAutonomousUnit(this)
                        && unitClaim.compareAndSet(false, true);
            }
        }
        /** {@link #tryClaimAutonomousWork} for a save, which also reads storage that a mod shares
         *  with islands linked to this one ({@link RemoteLinks}). */
        public boolean tryClaimToSave() {
            if (!tryClaimAutonomousWork()) return false;
            boolean admitted = false;
            try {
                admitted = RemoteLinks.admits(this, false, own -> false);
            } finally {
                if (!admitted) unitClaim.set(false);
            }
            return admitted;
        }
        /** Real missed-deadline count once async is live (diagnostics). */
        public volatile long missedDeadlines;
        /** Ticket-purge progress memo (main-only; TicketStorageMixin): the
         *  island's L at the last purge pass and the island ticks since then —
         *  expiry decrements once per island tick, so timeouts count the SAME
         *  clock the renewing machine runs on. */
        public long purgeSeenL;
        public long purgeSeenWall;
        public long purgeSteps = 1L;
        /** Wall time of the last purge pass that saw this island advance. */
        public long purgeLastAdvanceWall;
        /**
         * This island's last published global-cap census ({@link SpawnCapLanes}
         * slot layout). Written once per unit by the island's own chunk pass,
         * read by every lane's cap check. Null until the first pass.
         */
        public volatile int[] spawnCapSlot;
        /**
         * ServerCore random-tick mode only: Main's last per-tick snapshot of
         * this island's random-tick chunk positions from ServerCore's chunk
         * source (ChunkTickManager is Main-mutated; never walked off-main).
         * Null outside that mode → the unit walks the completed simulation
         * view. Replaced whole, never mutated after publication.
         */
        public volatile it.unimi.dsi.fastutil.longs.LongArrayList servercoreRandomTickChunks;
        /** Island-dispatched work (tick-tag functions and navigation updates),
         *  serviced only at this island's cadence under its coordinator claim. */
        public final java.util.ArrayList<Runnable> pendingIslandTasks = new java.util.ArrayList<>(2);
        /** Candidate island-L whose cadence-bound unit-head tasks were last
         *  applied. A fail-closed scheduled-tick HOLD retries the same L; the
         *  stamp prevents wall-dispatched tick functions from running twice
         *  in that one logical tick while preserving command-before-scheduled
         *  semantics on the first attempt. Coordinator-only under unitClaim. */
        public long unitHeadAppliedL = Long.MIN_VALUE;
        /** Candidate island-L whose armed per-tick datapack roots were last run
         *  at the function head (after cross-dimension arrivals). Same
         *  discipline as {@link #unitHeadAppliedL}: stamped before execution,
         *  inherited across splits, so a same-L retry never runs a second
         *  pass. Coordinator-only under unitClaim. */
        public long functionHeadAppliedL = Long.MIN_VALUE;
        /** Candidate island-L of the current fail-closed scheduled-tick HOLD
         *  streak and how many consecutive unit attempts held at it. Detection
         *  only ({@link IslandScheduledTicks#SCHEDULED_HOLD_STUCK_STREAK}): a
         *  readiness hole that never heals (2026-09-27: deferred entity status
         *  kept areEntitiesLoaded false for minutes) is reported loudly with
         *  its refused leg, while the unit keeps holding until the cause is
         *  fixed. Coordinator-only under unitClaim. */
        public long scheduledHoldL = Long.MIN_VALUE;
        public int scheduledHoldStreak;
        /** What the waits for chunks that are not ready may still take. Coordinator-only under unitClaim. */
        final ScheduledTickIslandAdmission.HoldBudget readinessHolds = new ScheduledTickIslandAdmission.HoldBudget();
        /** Coalescing keys for pendingIslandTasks (per-function dedup): a
         *  slow island runs a tick function once per ITS tick — missed
         *  server-tick dispatches drop, they never queue up into bursts
         *  (same semantics as the chunk-work arm gate). Same monitor. */
        public final java.util.HashSet<Object> pendingIslandTaskKeys = new java.util.HashSet<>(2);

        /** Raids assigned to this island by the main-side Raids.tick dispatch
         *  (RaidIslandDispatch): ticked ONCE PER UNIT at the vanilla raid
         *  slot — 1:1 with this island's scheduled ticks, independent of
         *  main's rate (sprint/catch-up safe). Concurrent identity set:
         *  main adds, the coordinator reads/removes at the slot. */
        public final java.util.Set<net.minecraft.world.entity.raid.Raid> assignedRaids =
                java.util.concurrent.ConcurrentHashMap.newKeySet();

        /** A5 persistent player owners currently mapped to this island. */
        final java.util.Set<AsyncIslandPlayerTicks.PlayerState> playerStates =
                java.util.concurrent.ConcurrentHashMap.newKeySet();
        /** Real-player early halves awaiting their listener/tickPlayer tail. */
        final java.util.concurrent.ConcurrentLinkedQueue<AsyncIslandPlayerTicks.PendingLate>
                pendingPlayerLate = new java.util.concurrent.ConcurrentLinkedQueue<>();

        /**
         * Chunk holders dirtied by this island since its previous publication
         * slot, plus holders Main's global drain handed over because this island
         * was busy ({@link GlobalBlockUpdateDrain}). The same holder also remains
         * in ServerChunkCache's global set; the two drains arbitrate with
         * remove-under-holder-lock, so exactly one publisher wins and a
         * concurrent change is never erased by clear().
         */
        public final java.util.Set<net.minecraft.server.level.ChunkHolder>
                pendingBlockUpdates = java.util.concurrent.ConcurrentHashMap.newKeySet();

        /**
         * {@code System.nanoTime()} of this island's last own publication slot (a unit's chunk
         * slot), 0 before the first. While it is recent the island is publishing on its own
         * clock and Main's global drain only hands holders over.
         */
        public volatile long blockUpdateSlotNanos;

        /** Persistent entity trackers whose sendChanges clock is this island's L. */
        public final java.util.Set<IslandTrackedEntityAccess> pendingEntityUpdates =
                new com.axalotl.fabrolia.common.parallelised.utils.ConcurrentIdentitySet<>();

        /**
         * Serial lane for ItemEntity ticks in this island. Item merging takes
         * stable identity monitors {@code self -> candidate}; without one
         * outer lane two item ticks could acquire {@code A -> B} and
         * {@code B -> A}. Distinct live islands are separated beyond vanilla
         * item merge reach, so they retain independent lanes.
         */
        public final Object itemTickLane = new Object();

        /** The coordinator's {@link FabroliaLocks#tickLockOr} monitor while it holds no region. */
        final Object tickLock = new Object();

        /** A8: this island's coordinator is PARKED waiting for a routed
         *  command result (IslandCommands). While true the island is exactly
         *  as quiescent as a fence-claimed one — command fences treat it as
         *  safe without taking the claim; topology/save spins instead drain
         *  the routed batch so the waiter can resume and finish its unit. */
        public volatile boolean waitingOnRoutedCommand;
        /** {@code nanoTime} at the end of the last call of another mod that Main ran for this island
         *  ({@link IslandCommands#routeModCall}). Only the unit's coordinator uses it. */
        long modCallEnd;
        /** FIX11 d12: this island's unit capture is open ({@link IslandBlockEvents#beginUnitCapture}
         *  to {@link IslandBlockEvents#endUnitCapture}), the window in which its own block events
         *  join the unit's drain. Written by the coordinator, read by Main for a routed body of
         *  this island while the coordinator is parked for it. */
        public volatile boolean unitCaptureOpen;
        /** FIX11 item 4: the lend state ({@code IslandCommands.Invocation.lend}) of the routed
         *  ridden-tree receipt whose body Main runs under this island's claim, lent by the parked
         *  coordinator ({@code IslandCommands.runUnderLentClaim}); null when no lend is open (one
         *  at a time). Written by Main only: set before the claim ledger names Main, cleared after
         *  it names the coordinator again. */
        public volatile Object riddenLend;
        /**
         * FIX11 c4: the unit is parked before its entity phase for the player order
         * ({@link PlayerTickOrder#beforeEntityPhase}); it waits for other islands' routed
         * commands, so a Main claim spin on it runs a queued routed batch.
         */
        public volatile boolean playerOrderParked;

        /** A different unit can reserve this idle island for a native container interaction.
         * Publication lends no authority on its own; callers must verify the actual claim. */
        volatile PIsland containerClaimSource;

        /** {@link RemoteLinks}: the islands that cannot start a unit while this island's current one
         *  runs. Written by the thread that just took the claim for that unit. */
        volatile PIsland[] linkedPartners = RemoteLinks.NO_ISLANDS;
        /** {@link RemoteLinks}: {@code nanoTime} of the first refusal since the last unit (0: none)
         *  and of the latest one. */
        volatile long linkWaitSince;
        volatile long linkWaitSeen;

        boolean hasRoutedWaiter() {
            PIsland source = containerClaimSource;
            return waitingOnRoutedCommand || source != null && source.waitingOnRoutedCommand;
        }

        /**
         * The island whose player-order park ({@link #playerOrderParked}) holds this island's
         * claim: the island itself, or the unit that reserved it for a copper container window
         * (as {@link #hasRoutedWaiter} follows the window for a routed park). Null when none.
         */
        PIsland playerOrderPark() {
            if (playerOrderParked) return this;
            PIsland source = containerClaimSource;
            return source != null && source.playerOrderParked ? source : null;
        }
        /** Owning level (set by RegionizedServer at domain assignment; the
         *  detector resolves rs from a coordinator context through it). */
        volatile net.minecraft.server.level.ServerLevel level;

        public net.minecraft.server.level.ServerLevel domainLevel() {
            return level;
        }

        /** Design 12: {@link CouplingGroups#holdsAllCommandCells} cache, confined to the island's units. */
        long commandCellsVersion = -1L;
        boolean commandCellsComplete;
        /** FIX11: nanoTime of this island's last inline command-state command (0 = never). */
        volatile long commandStateInlineNanos;
        /** FIX11 level order: unit tick L of this island's last inline command-state command. */
        volatile long commandStateLastL = Long.MIN_VALUE;
        /** FIX11 level order: inline commands in unit {@link #commandStateLastL}; confined to the units. */
        int commandStateUnitCount;
        /** FIX11 level order: no order wait before this unit tick after a timeout (degraded). */
        long commandStateOrderDegradedUntil = Long.MIN_VALUE;
        /** FIX11 c3 (A): nanoTime since this island's next unit waits for Main's tick (0 = not waiting). */
        volatile long mainClockWaitSince;
        /**
         * FIX11 c3 (C): the unit tick whose command phases (unit head, scheduled ticks, block events)
         * have run, published before the entity phase of that tick (PlayerTickOrder).
         */
        volatile long commandsDoneL = Long.MIN_VALUE;
        /** FIX11 c3 (C): nanoTime of this island's last command-block run or escalated function pass (0 = never). */
        volatile long commandRunNanos;
        /**
         * FIX11 c4 (C): nanoTime of this island's last run or routed body that can move or kill a
         * player (tp, kill, a dimension change; 0 = never). Main's connection tick waits for such
         * an island's commands of the tick ({@link PlayerTickOrder#beforeConnections}).
         */
        volatile long playerMoveRunNanos;
        /**
         * FIX11 c3: the last of Main's ticks at whose publish a player between island owners stood in
         * this island's chunks ({@link PlayerTickOrder#markArrivals}); its unit of that tick may attach it.
         */
        volatile long playerArrivalL = Long.MIN_VALUE;
        /**
         * FIX11 c4 (C): the unit tick whose player late turns ({@code doTick}) have run, published
         * right after them at the unit tail (PlayerTickOrder: a routed command of the next tick that
         * can observe a player waits for it).
         */
        volatile long playersDoneL = Long.MIN_VALUE;

        PIsland(long id, long bornGameTime) {
            this.id = id;
            this.bornGameTime = bornGameTime;
            // L anchored to game time at birth: absolute L-lane values already
            // in memory or re-anchored from disk (vanilla saves scheduled ticks
            // and cooldowns RELATIVE) stay coherent when the island's timeline
            // takes over getGameTime for its members. A healthy island keeps
            // L == gameTime; only real overruns open a gap (per-island TPS).
            this.logicalTick = bornGameTime;
            this.domain.owner = this;
        }

        /** Shadow effective TPS at current cost (20 when under budget). */
        public double shadowTps() {
            long c = Math.max(1L, costNanos);
            return c <= TICK_BUDGET_NANOS ? 20.0 : Math.min(20.0, 1.0e9 / c);
        }
    }

    /** Two LongIterators in sequence (unit member collection: core + halo). */
    public static final class DualLongIterator implements it.unimi.dsi.fastutil.longs.LongIterator {
        private final it.unimi.dsi.fastutil.longs.LongIterator a;
        private final it.unimi.dsi.fastutil.longs.LongIterator b;

        public DualLongIterator(it.unimi.dsi.fastutil.longs.LongIterator a,
                                it.unimi.dsi.fastutil.longs.LongIterator b) {
            this.a = a;
            this.b = b;
        }

        @Override
        public boolean hasNext() {
            return a.hasNext() || b.hasNext();
        }

        @Override
        public long nextLong() {
            return a.hasNext() ? a.nextLong() : b.nextLong();
        }
    }

    /** Merge/split/born/retire event for diagnostics + (later) transactions. */
    public record IslandEvent(long gameTime, String type, long survivorId,
                              long[] otherIds, int cells, String reason) {}

    private long nextId = 1;
    private final Long2LongOpenHashMap cellToIsland = new Long2LongOpenHashMap(256);
    /** FIX11 26.4 (owner question 8): fresh block entities of retired islands, drained by Main. */
    final java.util.concurrent.ConcurrentLinkedQueue<net.minecraft.world.level.block.entity.BlockEntity>
            orphanFreshBlockEntities = FreshBlockEntities.newQueue();
    /** Main only, within one rebuild: what the islands that end in it still owed the light engine. */
    final OwedLight lightOfEndedIslands = new OwedLight();
    /** For a light engine that listens on the server thread only: what waits for that thread. */
    final OwedLight lightForMain = new OwedLight();
    { cellToIsland.defaultReturnValue(-1L); }
    private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<PIsland> islands =
            new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    private final ArrayDeque<IslandEvent> events = new ArrayDeque<>(128);
    private long lastAdvanceGameTime = Long.MIN_VALUE;

    public java.util.Collection<PIsland> islands() { return islands.values(); }

    /** Structurally immutable identities for foreign ownership probes. Published
     * only after a rebuild commits; claim fields remain live on each identity. */
    private volatile List<PIsland> identitySnapshot = List.of();

    public List<PIsland> identitySnapshot() { return identitySnapshot; }

    public List<IslandEvent> recentEvents() { return new ArrayList<>(events); }

    /** A2 thread-safety: immutable cell→island snapshot, republished after
     *  every rebuild (transition ticks only, a few hundred entries). byCell is
     *  on the mod-facing API surface (FabroliaIslandApi) and the deferral/save
     *  routing paths, all of which may run off-main — reading the live maps
     *  mid-rebuild would tear. Null until the first rebuild (main-only boot
     *  window: fall back to the live view). */
    private volatile it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<PIsland> cellSnapshot;

    public PIsland byCell(long cellKey) {
        var snap = cellSnapshot;
        if (snap != null) {
            return snap.get(cellKey);
        }
        long id = cellToIsland.get(cellKey);
        return id < 0 ? null : islands.get(id);
    }

    private void logEvent(long gameTime, String type, long survivor, long[] others, int cells, String reason) {
        // Topology changed: force label recompute on next display (rebuild-time
        // only — never the unit hot path).
        PIsland sv = islands.get(survivor);
        if (sv != null) sv.labelCache = null;
        for (long o : others) {
            PIsland po = islands.get(o);
            if (po != null) po.labelCache = null;
        }
        if (events.size() >= 128) events.pollFirst();
        events.addLast(new IslandEvent(gameTime, type, survivor, others, cells, reason));
    }

    /**
     * Main thread, called from rebuildIslandsIfDirty with the fresh BFS result.
     * Diffs against the previous assignment, emits merge/split/born/retire
     * events, keeps identities stable, then verifies 1:1 coverage.
     */
    /** Lead of the rebuild in progress (Main only, see {@link #applyRebuild(List, long, long, long)}). */
    private long birthLead;
    /** First deadline of an island born in the rebuild in progress (0: its first unit anchors its grid). */
    private long birthDeadline;

    /**
     * {@code birthLead}: Design 12 (P3) ticks added to the clock of an island born in this rebuild
     * ({@link BirthClock}); 0 keeps {@code L = gameTime}.
     * FIX11 c2 (A): {@code birthDeadline}, the deadline of a newborn island's first unit on Main's tick
     * grid ({@link BirthClock#firstDeadline}), so units L of all islands share Main tick L's slot.
     */
    public void applyRebuild(List<RegionizedServer.Island> bfsIslands, long gameTime, long birthLead,
                             long birthDeadline) {
        this.birthLead = birthLead;
        this.birthDeadline = birthDeadline;
        ArrayList<LongArrayList> cellSets = new ArrayList<>(bfsIslands.size());
        for (RegionizedServer.Island b : bfsIslands) {
            LongArrayList cells = new LongArrayList(b.members().size());
            for (int m = 0; m < b.members().size(); m++) cells.add(b.members().get(m).gridKey);
            cellSets.add(cells);
        }
        try {
            applyRebuildCells(cellSets, gameTime);
        } finally {
            this.birthLead = 0L;
            this.birthDeadline = 0L;
        }
    }

    /** Pure core (no MC types): unit/fuzz-testable transaction spine. */
    public void applyRebuildCells(List<LongArrayList> bfsIslands, long gameTime) {
        // --- pass 1: for each BFS island, count prior identities among its cells
        it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<LongOpenHashSet> newCellsById =
                new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        long[] chosen = new long[bfsIslands.size()];
        it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap fragmentsPerPrior = new Long2LongOpenHashMap();
        for (int i = 0; i < bfsIslands.size(); i++) {
            LongArrayList bfs = bfsIslands.get(i);
            Long2LongOpenHashMap votes = new Long2LongOpenHashMap();
            votes.defaultReturnValue(0);
            LongOpenHashSet cells = new LongOpenHashSet(bfs.size());
            for (int m = 0; m < bfs.size(); m++) {
                long cell = bfs.getLong(m);
                cells.add(cell);
                long prior = cellToIsland.get(cell);
                if (prior >= 0) votes.addTo(prior, 1);
            }
            long best = -1, bestCount = -1;
            // Prior islands whose clock restarts: they can be absorbed, but none keeps its identity.
            long restarted = -1, restartedCount = -1;
            LongArrayList contributors = new LongArrayList(2);
            for (var e : votes.long2LongEntrySet()) {
                contributors.add(e.getLongKey());
                PIsland prior = islands.get(e.getLongKey());
                if (prior != null && prior.clockRestartWanted) {
                    if (e.getLongValue() > restartedCount
                            || (e.getLongValue() == restartedCount && e.getLongKey() < restarted)) {
                        restarted = e.getLongKey(); restartedCount = e.getLongValue();
                    }
                    continue;
                }
                if (e.getLongValue() > bestCount
                        || (e.getLongValue() == bestCount && e.getLongKey() < best)) {
                    best = e.getLongKey(); bestCount = e.getLongValue();
                }
            }
            if (best < 0) {
                best = nextId++;
                PIsland born = new PIsland(best, gameTime + birthLead);
                born.nextDeadlineNanos = birthDeadline;
                islands.put(best, born);
                BirthClock.noteBirth(birthLead);
                if (ClockTrace.ENABLED) ClockTrace.birth(String.valueOf(dim), best, gameTime, birthLead);
                if (restarted < 0) {
                    logEvent(gameTime, "BORN", best, new long[0], cells.size(), "new populated area");
                } else {
                    // The same area on a new clock. The new identity makes every timer of the area
                    // move to the new clock the way an absorbed island's do, delays preserved.
                    PIsland from = islands.get(restarted);
                    born.level = from.level;
                    born.alias = from.alias;
                    born.backlogSkippedNanos = from.backlogSkippedNanos;
                    born.domain.adoptTickIdentityFrom(from.domain);
                    logEvent(gameTime, "RESTART", best, contributors.toLongArray(), cells.size(),
                            "clock back on the server's tick");
                }
            } else if (contributors.size() > 1) {
                contributors.rem(best);
                long[] merged = contributors.toLongArray();
                PIsland survivor = islands.get(best);
                for (long o : merged) {
                    PIsland gone = islands.get(o);
                    if (gone != null && survivor != null) {
                        // MERGE-CLOCK FIX (2026-07-13 field incident): the
                        // survivor KEEPS ITS OWN logical clock. The old rule
                        // (max(survivor, gone)) teleported a lagged survivor's
                        // clock forward WITHOUT any domain change for its own
                        // regions — assignDomain's trigger rebase never ran, so
                        // every pending scheduled tick on the surviving island
                        // became (jump) ticks overdue and fired in ONE phase:
                        // every loaded machine on the island broke at once.
                        // Incident shape: generation load lags the machine
                        // island; the player's loaded corridor into fresh
                        // terrain (new islands are BORN at raw game time)
                        // merges into it; the survivor jumped by the lag.
                        // Time-reversal for the ABSORBED side is handled by
                        // assignDomain, which translates its pending triggers
                        // onto the survivor's clock exactly (newTrigger =
                        // trigger + Lsurvivor − Lgone) — negative deltas are
                        // fine: relative delays are preserved either way.
                        if (CouplingGroups.ENABLED) {
                            CouplingGroups.noteMergeClock(survivor.logicalTick - gone.logicalTick);
                        }
                    }
                }
                logEvent(gameTime, "MERGE", best, merged, cells.size(), "cell adjacency (≤2-cell gap closed)");
            }
            chosen[i] = best;
            newCellsById.put(best, cells);
            fragmentsPerPrior.addTo(best, 0); // touch
            for (var e : votes.long2LongEntrySet()) fragmentsPerPrior.addTo(e.getLongKey(), 0);
        }
        // --- duplicate winners = a prior identity claimed by several BFS islands (split)
        Long2LongOpenHashMap claimCount = new Long2LongOpenHashMap();
        claimCount.defaultReturnValue(0);
        for (long c : chosen) claimCount.addTo(c, 1);
        for (int i = 0; i < chosen.length; i++) {
            if (claimCount.get(chosen[i]) > 1) {
                // keep the identity on the LARGEST fragment (ties: first index)
                int keeper = -1, keeperSize = -1;
                for (int j = 0; j < chosen.length; j++) {
                    if (chosen[j] == chosen[i]) {
                        int size = bfsIslands.get(j).size();
                        if (size > keeperSize) { keeper = j; keeperSize = size; }
                    }
                }
                long prior = chosen[i];
                LongArrayList fresh = new LongArrayList(2);
                for (int j = 0; j < chosen.length; j++) {
                    if (chosen[j] == prior && j != keeper) {
                        long id = nextId++;
                        PIsland p = new PIsland(id, gameTime);
                        PIsland src = islands.get(prior);
                        if (src != null) { // fragments inherit the source clock
                            p.logicalTick = src.logicalTick;
                            p.lagNanos = src.lagNanos;
                            // FIX11 c2 (A): and its deadline grid (the clock's phase), so a fragment's
                            // units stay in the slots of the source's (Main's tick grid).
                            p.nextDeadlineNanos = src.nextDeadlineNanos;
                            // A split can land between a fail-closed HOLD and
                            // its same-L retry. Carry the unit-head stamp with
                            // the inherited clock so the fresh fragment cannot
                            // replay a cadence task already applied at this L.
                            p.unitHeadAppliedL = src.unitHeadAppliedL;
                            p.functionHeadAppliedL = src.functionHeadAppliedL;
                            // audit10: and its tick identity, so entities migrated into
                            // this fresh fragment keep their already-ticked state for the
                            // current epoch instead of ticking a second time.
                            p.domain.adoptTickIdentityFrom(src.domain);
                        }
                        islands.put(id, p);
                        LongOpenHashSet cells = newCellsById.remove(prior);
                        // re-associate: recompute cells for this fragment
                        LongOpenHashSet frag = new LongOpenHashSet();
                        for (int m = 0; m < bfsIslands.get(j).size(); m++) {
                            frag.add(bfsIslands.get(j).getLong(m));
                        }
                        newCellsById.put(id, frag);
                        if (cells != null) newCellsById.put(prior, cells);
                        chosen[j] = id;
                        fresh.add(id);
                    }
                }
                if (!fresh.isEmpty()) {
                    logEvent(gameTime, "SPLIT", prior, fresh.toLongArray(),
                            keeperSize, "connectivity lost (gap ≥3 cells)");
                }
            }
        }
        // --- commit: rebuild cell map, update member sets, retire vanished ids
        cellToIsland.clear();
        LongOpenHashSet live = new LongOpenHashSet(chosen.length);
        for (int i = 0; i < chosen.length; i++) {
            long id = chosen[i];
            live.add(id);
            PIsland p = islands.get(id);
            if (p == null) { // defensive — should not happen
                p = new PIsland(id, gameTime);
                islands.put(id, p);
            }
            p.cells.clear();
            for (int m = 0; m < bfsIslands.get(i).size(); m++) {
                long cell = bfsIslands.get(i).getLong(m);
                p.cells.add(cell);
                cellToIsland.put(cell, id);
            }
        }
        var it = islands.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            var e = it.next();
            if (!live.contains(e.getLongKey())) {
                logEvent(gameTime, "RETIRE", e.getLongKey(), new long[0],
                        e.getValue().cells.size(), "no populated cells left");
                synchronized (e.getValue().pendingIslandTasks) {
                    e.getValue().retiredWallTime = gameTime;
                    e.getValue().retired = true;
                }
                FreshBlockEntities.retire(e.getValue(), orphanFreshBlockEntities);
                e.getValue().light.leaveTo(lightOfEndedIslands);
                it.remove();
            }
        }
        // --- self-check: 1:1 coverage vs BFS
        int bfsCells = 0;
        for (LongArrayList b : bfsIslands) bfsCells += b.size();
        if (cellToIsland.size() != bfsCells || islands.size() != bfsIslands.size()) {
            IllegalStateException failure = new IllegalStateException(
                    "island registry coverage drift: cells " + cellToIsland.size()
                            + " != " + bfsCells + " or islands " + islands.size()
                            + " != " + bfsIslands.size());
            IslandCommands.publishAndPropagate(failure);
        }
        // --- publish the immutable off-main view (see byCell)
        var snap = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<PIsland>(
                cellToIsland.size() * 2);
        for (var e : cellToIsland.long2LongEntrySet()) {
            PIsland p = islands.get(e.getLongValue());
            if (p != null) snap.put(e.getLongKey(), p);
        }
        cellSnapshot = snap;
        identitySnapshot = List.copyOf(islands.values());
    }

    /**
     * Main thread, level tick head: advance shadow clocks one global tick.
     * Cost estimate = Σ member-region entity-phase EWMAs (the measured
     * long-pole feed). Under budget → the island keeps pace (logical tick
     * tracks global); over budget → it accrues lag exactly as an independent
     * deadline scheduler would, and its shadow TPS drops below 20.
     */
    public void advanceShadow(RegionizedServer rs, long gameTime) {
        if (gameTime == lastAdvanceGameTime) return;
        lastAdvanceGameTime = gameTime;
        for (PIsland p : islands.values()) {
            long cost = 0;
            var itc = p.cells.iterator();
            while (itc.hasNext()) {
                Region r = rs.regionizer().peekByGridKey(itc.nextLong());
                if (r != null) cost += r.emaPhaseNanos;
            }
            p.costNanos = cost;
            if (cost <= TICK_BUDGET_NANOS) {
                // catches up at most one tick per global tick (no time travel)
                p.logicalTick++;
                p.lagNanos = Math.max(0, p.lagNanos - (TICK_BUDGET_NANOS - cost));
            } else {
                p.lagNanos += cost - TICK_BUDGET_NANOS;
                if (p.lagNanos >= cost) {
                    p.lagNanos -= cost; // deadline slipped: this global tick, no logical advance
                } else {
                    p.logicalTick++;
                }
            }
        }
    }
}
