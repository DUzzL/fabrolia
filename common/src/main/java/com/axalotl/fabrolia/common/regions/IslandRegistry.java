package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.fastutil.Long2ObjectConcurrentHashMap;
import com.axalotl.fabrolia.common.parallelised.utils.ConcurrentIdentitySet;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.PotentialCalculator;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * Persistent island identity across topology rebuilds. Diffs each BFS result against the prior
 * cell-to-island map: a merge keeps the largest contributor (ties: lowest id) and retires the rest;
 * a split keeps the largest fragment and births fresh identities for the others.
 *
 * <p>Mutated only on Main at level-tick head; off-main readers use {@link #byCell} and
 * {@link #identitySnapshot}.
 */
public final class IslandRegistry {

    static final AtomicLong GEN_COUNTER = new AtomicLong();

    /** Dimension tag for flight-recorder records (island ids are per-level). Set once by RegionizedServer. */
    volatile String dim = "?";

    private static final long TICK_BUDGET_NANOS = 50_000_000L;
    /** Shared empty snapshot for {@link PIsland#servercoreRandomTickChunks}. */
    public static final LongArrayList NO_CHUNKS = new LongArrayList(0);

    public static final class PIsland {
        public final long id;
        /** Main replaces the core membership; unclaimed readers may finish using the previous set. */
        public volatile LongOpenHashSet cells = new LongOpenHashSet(8);
        private long[] publishedBfsOrder;

        private void publishCells(LongArrayList bfs) {
            long[] previous = publishedBfsOrder;
            if (previous != null && Arrays.equals(previous, 0, previous.length, bfs.elements(), 0, bfs.size())) {
                return;
            }
            // Chunk passes consume hash encounter order, including the survivor's prior capacity.
            LongOpenHashSet next = cells.clone();
            next.clear();
            for (int i = 0; i < bfs.size(); i++) next.add(bfs.getLong(i));
            // Growth may rehash collisions in a different order from the next refill at full capacity.
            publishedBfsOrder = bfs.size() > cells.size() ? null : bfs.toLongArray();
            domain.chunks = null;
            cells = next;
        }
        /** Logical tick (shadow in sync mode, real in async mode; single writer, volatile for readers). */
        public volatile long logicalTick;
        public volatile long lagNanos;
        /** Last cost (shadow: sum of member EWMAs; async: measured unit wall time). */
        public volatile long costNanos;
        /** Shorter of the last two unit wall times (async): a single stalled unit does not exempt from MainClock. */
        public volatile long paceCostNanos;
        /** Tick and level rebuild count when the last unit attempt held on an open halo frontier (count first). */
        public volatile long frontierHeldTick = Long.MIN_VALUE;
        public volatile long frontierHeldRebuild;
        /** Clock left Main's tick; next rebuild births a new identity on Main's clock. Never cleared. */
        public volatile boolean clockRestartWanted;
        /** nanoTime of the last clock restart that skipped a backlog here (0 = never). */
        volatile long backlogSkippedNanos;
        /** Main-only sort key copied from {@link #costNanos}: units rewrite that mid-sort, which TimSort rejects. */
        public long driveSortCost;
        public final long bornGameTime;
        /** Raw game time when retired (0 while live); used by {@link TimerClocks}. */
        public volatile long retiredWallTime;

        /** Scheduling timeline following this identity through merges/splits. */
        final EpochDomain domain = new EpochDomain();
        /** BEs registered mid-unit (under LevelMixin's registration lock), ticked same tick. Guarded by itself. */
        final ArrayList<RegionizedServer.PendingBeAdd> pendingUnitBes = new ArrayList<>(4);

        public record StampedEvent(BlockEventData ev, long gen) {}

        private final ArrayList<StampedEvent> pendingStampedEvents = new ArrayList<>(8);
        final ArrayList<BlockEventData> nextUnitEvents = new ArrayList<>(4);
        /** Live ordered queue for the current unit; guarded by {@link #pendingBlockEvents}. */
        private final ObjectLinkedOpenHashSet<BlockEventData> unitBlockEvents = new ObjectLinkedOpenHashSet<>();
        // Prefix at wave start runs before callbacks' new posts; one live set preserves dedup and cancellation.
        private int waveRemaining;
        private int eventWave;

        public int[] eventStashDepths() {
            synchronized (pendingBlockEvents) {
                return new int[]{pendingStampedEvents.size(), nextUnitEvents.size()};
            }
        }

        /** Dedup for queued-but-not-started units; stays set through claim attempt so incremental saves yield. */
        public final AtomicBoolean submitQueued = new AtomicBoolean();
        /**
         * Publication cut between autonomous pacer and global {@code /tick sprint} fence; guards all
         * {@link #submitQueued} writers in {@link IslandTickUnit} and sprint-fence handshakes.
         */
        final Object unitAdmissionLock = new Object();
        volatile boolean globalSprintFenced;
        volatile IslandTickUnit.GlobalSprintRequest globalSprintRequest;
        private final ArrayList<BlockEventData> pendingBlockEvents = new ArrayList<>(4);

        void stashBlockEvent(BlockEventData ev, long gen) {
            synchronized (pendingBlockEvents) {
                pendingStampedEvents.add(new StampedEvent(ev, gen));
            }
        }

        void captureUnitBlockEvent(BlockEventData ev) {
            synchronized (pendingBlockEvents) {
                unitBlockEvents.add(ev);
            }
        }

        /** Merges stashed events ahead of the live suffix while keeping one dedup/cancellation owner.
         *  The level's block event lock covers this transfer and every admission/dequeue. */
        void prepareUnitBlockEvents() {
            synchronized (pendingBlockEvents) {
                waveRemaining = 0;
                eventWave = -1;
                if (pendingStampedEvents.isEmpty() && nextUnitEvents.isEmpty()) return;
                var merged = new ObjectLinkedOpenHashSet<BlockEventData>();
                for (StampedEvent event : pendingStampedEvents) merged.add(event.ev());
                merged.addAll(nextUnitEvents);
                merged.addAll(unitBlockEvents);
                pendingStampedEvents.clear();
                nextUnitEvents.clear();
                unitBlockEvents.clear();
                unitBlockEvents.addAll(merged);
            }
        }

        BlockEventData pollUnitBlockEvent() {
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

        /** Read only by the serial event drain during a callback. */
        int eventWave() {
            return eventWave;
        }

        ArrayList<StampedEvent> takeHeldBlockEvents() {
            synchronized (pendingBlockEvents) {
                waveRemaining = 0;
                eventWave = 0;
                if (unitBlockEvents.isEmpty()) return null;
                nextUnitEvents.addAll(unitBlockEvents);
                unitBlockEvents.clear();
                return takeAllStampedEvents(logicalTick + 1);
            }
        }

        boolean clearBlockEvents(Predicate<BlockEventData> filter) {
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

        long genForNextUnit(long unitL) {
            return unitL + 1;
        }

        void restashBlockEvent(BlockEventData ev, long gen) {
            synchronized (pendingBlockEvents) {
                pendingStampedEvents.add(new StampedEvent(ev, gen));
            }
        }

        void stashNextUnitEvent(BlockEventData ev) {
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
                    for (BlockEventData ev : nextUnitEvents) {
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

        /** Coordinator-only: fresh BEs waiting for Main's {@code beCells} fold so fast islands still tick them. */
        final ArrayList<RegionizedServer.PendingBeAdd> carryBes = new ArrayList<>(4);

        /** NeoForge fresh block entities loaded ({@code onLoad}) at the head of this island's BE phase. */
        final ConcurrentLinkedQueue<BlockEntity> freshBlockEntities = FreshBlockEntities.newQueue();

        /** Light updates queued for the end of this island's tick. */
        final OwedLight light = new OwedLight();

        void foldPendingUnitBes() {
            synchronized (pendingUnitBes) {
                if (pendingUnitBes.isEmpty()) return;
                carryBes.addAll(pendingUnitBes);
                pendingUnitBes.clear();
            }
        }

        /**
         * At a rebuild, with this island quiescent: every fresh BE that no cell pass has seen yet, in registration order.
         * Left behind, a moving piston in a retired or split island would miss a tick until Main folds it.
         */
        void takeFreshBes(List<RegionizedServer.PendingBeAdd> out) {
            out.addAll(carryBes);
            carryBes.clear();
            synchronized (pendingUnitBes) {
                out.addAll(pendingUnitBes);
                pendingUnitBes.clear();
            }
        }

        /** Chunk keys whose packet snapshot the unit builds at its end, under its claim: Main waits for no packet. */
        final ConcurrentLinkedQueue<Long> pendingChunkSnapshots = new ConcurrentLinkedQueue<>();
        final Set<Long> pendingSnapshotKeys = ConcurrentHashMap.newKeySet();

        /** Main-side claim waiters (announce on entry, withdraw once on exit) so chaining yields. A count, not a
         *  flag: a nested or failed scope can neither drop a live waiter nor leave a stale one behind. */
        private final AtomicInteger claimWaiters = new AtomicInteger();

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

        public boolean claimInterestAnnounced() {
            return claimWaiters.get() > 0;
        }

        /** Raised/lowered only by the entity-status tick-head drain on repeated deferrals. */
        public volatile boolean statusClaimWanted;
        /** Set by the unit's entity pass and consumed before releasing its claim. */
        volatile boolean queuedMainSync;
        /** Standing MAIN_SYNC service request raised/lowered only by Main's MAIN_SYNC drain. */
        public volatile boolean mainSyncWanted;
        /** Main-confined timestamp when {@link #mainSyncWanted} was raised. */
        long mainSyncWantedSinceNanos;
        /** Standing Main tracking request raised/lowered only by Main's tracking drain. */
        public volatile boolean mainTrackingWanted;
        // Main writes under player claim; only ordinary pacer admission observes this hint.
        volatile long rideListenerUntil;
        /** Main-confined timestamp when {@link #mainTrackingWanted} was raised. */
        long mainTrackingWantedSinceNanos;

        /** True while a standing Main service request stops this island at its next unit boundary. */
        public boolean mainServiceWanted() {
            return mainSyncWanted || mainTrackingWanted;
        }

        /** True while Main wants this island's claim; unit admission, chaining and the pacer yield. */
        public boolean mainInterest() {
            return claimInterestAnnounced() || statusClaimWanted || mainSyncWanted || mainTrackingWanted;
        }

        /** Fabric factory maps by destination level, plus the NeoForge factory's single map. */
        final Map<Object, Map<Object, Object>> modState = new ConcurrentHashMap<>(4);
        public volatile long chainedUnits;

        /** Monotonic creation generation (ids can be reused, gen never is). */
        public final long gen = GEN_COUNTER.incrementAndGet();
        /** Optional operator alias; stays with the identity-keeping fragment on split. */
        public volatile String alias;
        public volatile String labelCache;
        public volatile long labelCacheNanos;
        /** Set on retirement during rebuild; prevents further dispatch to cells now owned elsewhere. */
        public volatile boolean retired;
        /** Unit-claim forensics ledger; {@code claimHolder} is null while logically held between slices, and no
         *  worker can lend the claim to Main while it is detached. */
        public volatile String claimSite;
        public volatile long claimSiteNanos;
        public volatile Thread claimHolder;
        public volatile long claimWallMillis;

        /** First statement after every winning {@link #unitClaim} CAS; pure field writes, cannot throw. */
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

        /** Call immediately before {@link #releaseClaim()} so no reader sees stale holder data. */
        public void clearClaim() {
            claimSite = null;
            claimHolder = null;
            claimSiteNanos = 0;
        }

        /** Racy one-line ledger summary for stuck logs and debug commands (must not synchronize). */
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
              .append(" acquiredAt=").append(wall == 0 ? "-" : Instant.ofEpochMilli(wall).toString());
            return sb.toString();
        }

        /** The holder's current stack; an idle worker here proves a leaked release. */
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

        /** Bumped on temporal-session changes; unit completion publishes {@link #appliedPacingGen}. */
        public volatile long pacingGen;
        public volatile long appliedPacingGen;
        /** Cross-dimension coupling: units roll their deadline at its shared rate (Main-written; null: uncoupled). */
        public volatile CrossDimLinks.Coupling crossDimCoupling;
        /** 1-cell halo around the populated core; rebuilt every topology pass on Main. Its regions carry the
         *  island's domain so vanilla edge writes (fluids, fire, piston heads) stay in one timeline. A halo cell that
         *  turns FULL runs scheduled ticks only with its own write halo complete, or once a rebuild adopts it. */
        public final LongOpenHashSet haloCells = new LongOpenHashSet();
        /** Spawn-pass geometry memo, used only under this island's unit claim. */
        public final NaturalSpawnChunks.Memo naturalSpawnChunks = new NaturalSpawnChunks.Memo();
        /** Cross-dimension arrival cohorts published at unit head (monitor-guarded, rebuild-carried). */
        public final ArrayList<CrossDimArrivals.StagedOp> pendingArrivals = new ArrayList<>(4);

        // Single-writer profiler metrics (unit coordinator).
        public volatile long emaUnitNanos;
        public volatile long maxUnitNanos;
        public volatile long unitsCompleted;
        // Main-thread TPS window: NaN until first 1 s sample, 5 s rolling average.
        final TpsWindow tpsWindow = new TpsWindow(TpsWindow.ONE_SECOND_NANOS, Double.NaN, 5);

        /** Next tick deadline (System.nanoTime); 0 = unscheduled. */
        public volatile long nextDeadlineNanos;
        /** Held across all slices of a tick (including detached barrier waits) or while Main quiesces. */
        public final AtomicBoolean unitClaim = new AtomicBoolean();

        /**
         * True when a unit is queued or claimed. Must check {@code submitQueued} first because a starting
         * unit claims before clearing {@code submitQueued}.
         */
        boolean unitInFlight() {
            return submitQueued.get() || unitClaim.get();
        }

        final IslandWorkContext executionContext = new IslandWorkContext();
        final AfterIslandTick afterTick = new AfterIslandTick();

        public void releaseClaim() {
            afterTick.end(unitClaim);
        }

        /** Non-Main claim admission for one autonomous unit/body. */
        public boolean tryClaimAutonomousWork() {
            synchronized (unitAdmissionLock) {
                return !NetherPortalTransfers.blocksAutonomousUnit(this)
                        && unitClaim.compareAndSet(false, true);
            }
        }

        /** {@link #tryClaimAutonomousWork} for a save, checking {@link RemoteLinks} shared storage. */
        public boolean tryClaimToSave() {
            if (!tryClaimAutonomousWork()) return false;
            boolean admitted = false;
            try {
                admitted = RemoteLinks.admits(this, false, own -> false);
            } finally {
                if (!admitted) releaseClaim();
            }
            return admitted;
        }

        public volatile long missedDeadlines;
        /** Main-only ticket-purge progress memo (expiry counts island ticks). */
        public long purgeSeenL;
        public long purgeSeenWall;
        public long purgeSteps = 1L;
        public long purgeLastAdvanceWall;
        /** Last published global-cap census ({@link SpawnCapLanes}), written once per unit. */
        public volatile int[] spawnCapSlot;
        /** Mob spawn charges of the same census; immutable after publication. */
        public volatile List<PotentialCalculator.PointCharge> spawnCharges = List.of();
        /** Per-player local mob counts from the last chunk pass; immutable after publication. */
        public volatile Map<ServerPlayer, LocalMobCapCalculator.MobCounts> spawnLocalMobCounts;
        /** ServerCore random-tick chunks, replaced whole by Main because its ChunkTickManager is Main-mutated.
         *  Null outside ServerCore mode: the unit then walks the completed simulation view. */
        public volatile LongArrayList servercoreRandomTickChunks;
        /** Island-dispatched work (tick functions, nav updates), serviced at island cadence under claim. */
        public final ArrayList<Runnable> pendingIslandTasks = new ArrayList<>(2);
        /** Coordinator-only under claim: last L whose cadence-bound unit-head tasks ran (prevents retry dupes). */
        public long unitHeadAppliedL = Long.MIN_VALUE;
        /** Coordinator-only under claim: last L whose armed datapack functions ran (inherited on split). */
        public long functionHeadAppliedL = Long.MIN_VALUE;
        /** Coordinator-only under claim: fail-closed scheduled-tick HOLD streak diagnostics. */
        public long scheduledHoldL = Long.MIN_VALUE;
        public int scheduledHoldStreak;
        /** Coordinator-only under claim: remaining budget for readiness holds. */
        final ScheduledTickIslandAdmission.HoldBudget readinessHolds = new ScheduledTickIslandAdmission.HoldBudget();
        /** Coalescing keys for {@link #pendingIslandTasks} (same monitor); drops missed server dispatches. */
        public final HashSet<Object> pendingIslandTaskKeys = new HashSet<>(2);

        /** Raids assigned by Main's Raids.tick dispatch; coordinator ticks and removes once per unit. */
        public final Set<Raid> assignedRaids = ConcurrentHashMap.newKeySet();

        /** Persistent player owners currently mapped to this island. */
        final Set<AsyncIslandPlayerTicks.PlayerState> playerStates = ConcurrentHashMap.newKeySet();
        /** Real-player early halves awaiting their listener/tickPlayer tail. */
        final ConcurrentLinkedQueue<AsyncIslandPlayerTicks.PendingLate> pendingPlayerLate =
                new ConcurrentLinkedQueue<>();

        /**
         * Chunk holders dirtied by this island or handed over by Main's global drain
         * ({@link GlobalBlockUpdateDrain}). They also stay in ServerChunkCache's set: both drains remove under the
         * holder lock, so one publisher wins and no concurrent change is lost to a clear().
         */
        public final Set<ChunkHolder> pendingBlockUpdates = ConcurrentHashMap.newKeySet();

        /** {@code System.nanoTime()} of this island's last own block-update slot (0 before first). While recent, the
         *  island publishes on its own clock and Main's global drain only hands holders over. */
        public volatile long blockUpdateSlotNanos;

        /** Persistent entity trackers whose sendChanges clock is this island's L. */
        public final Set<IslandTrackedEntityAccess> pendingEntityUpdates = new ConcurrentIdentitySet<>();
        MainTrackerSkip.Basis mainTrackerBasis;

        /** Serial lane for ItemEntity ticks here; avoids A->B / B->A monitor deadlock during item merges.
         *  Islands are farther apart than merge reach, so each may have its own lane. */
        public final Object itemTickLane = new Object();

        /** Coordinator's {@link FabroliaLocks#tickLockOr} monitor while it holds no region. */
        final Object tickLock = new Object();

        /** Coordinator is parked waiting on a routed command. Command fences treat the island as quiescent;
         *  topology/save spins must drain the routed batch so that the unit can finish. */
        public volatile boolean waitingOnRoutedCommand;
        /** {@code nanoTime} at the end of the last routed mod call (coordinator-only). */
        long modCallEnd;
        /** True while unit block-event capture is open; read by Main while coordinator is parked for a routed body. */
        public volatile boolean unitCaptureOpen;
        /** Ridden-tree lend state while Main runs a routed body under this island's lent claim. Main only: set before
         *  the claim ledger names Main, cleared after it names the coordinator again. */
        public volatile Object riddenLend;
        /** Unit is parked before its entity phase for player order ({@link PlayerTickOrder#beforeEntityPhase}). It
         *  waits for other islands' routed commands, so a Main claim spin on it must run a queued routed batch. */
        public volatile boolean playerOrderParked;

        /** Another unit reserved this idle island for a container window; callers must still verify the claim. */
        volatile PIsland containerClaimSource;

        /** Last admission predicts the next player venue; only a live unit can use the grant. */
        volatile PIsland[] linkedPartners = RemoteLinks.NO_ISLANDS;
        volatile boolean linkedUnit;
        /** {@link RemoteLinks}: {@code nanoTime} of first refusal since last unit (0: none) and latest refusal. */
        volatile long linkWaitSince;
        volatile long linkWaitSeen;

        boolean hasRoutedWaiter() {
            PIsland source = containerClaimSource;
            return waitingOnRoutedCommand || source != null && source.waitingOnRoutedCommand;
        }

        /** Island whose player-order park holds this claim (this island or reserving container source), or null. */
        PIsland playerOrderPark() {
            if (playerOrderParked) return this;
            PIsland source = containerClaimSource;
            return source != null && source.playerOrderParked ? source : null;
        }

        /** Owning level (set by RegionizedServer at domain assignment). */
        volatile ServerLevel level;
        private boolean publishedTickDomain;

        void bindTickDomain(ServerLevel level) {
            this.level = level;
            publishedTickDomain = true;
        }

        public ServerLevel domainLevel() {
            return level;
        }

        /** {@link CouplingGroups#holdsAllCommandCells} cache, confined to the island's units. */
        long commandCellsVersion = -1L;
        boolean commandCellsComplete;
        /** nanoTime of this island's last inline command-state command (0 = never). */
        volatile long commandStateInlineNanos;
        /** Unit tick L of this island's last inline command-state command. */
        volatile long commandStateLastL = Long.MIN_VALUE;
        /** Inline commands in unit {@link #commandStateLastL}; confined to the units. */
        int commandStateUnitCount;
        /** No order wait before this unit tick after a timeout (degraded). */
        long commandStateOrderDegradedUntil = Long.MIN_VALUE;
        /** nanoTime since this island's next unit waits for Main's tick (0 = not waiting). */
        volatile long mainClockWaitSince;
        /** Unit tick whose command phases finished, published before the entity phase (PlayerTickOrder). */
        volatile long commandsDoneL = Long.MIN_VALUE;
        /** nanoTime of this island's last command-block run or escalated function pass (0 = never). */
        volatile long commandRunNanos;
        /** nanoTime of last run/routed body that can move or kill a player; read by
         *  {@link PlayerTickOrder#beforeConnections}. */
        volatile long playerMoveRunNanos;
        /** Last Main tick when an unowned player was in this island's chunks ({@link PlayerTickOrder#markArrivals}) */
        volatile long playerArrivalL = Long.MIN_VALUE;
        /** Unit tick whose player late turns finished, published right after them at unit tail: a routed command of
         *  the next tick that can observe a player waits for it (PlayerTickOrder). */
        volatile long playersDoneL = Long.MIN_VALUE;

        PIsland(long id, long bornGameTime) {
            this.id = id;
            this.bornGameTime = bornGameTime;
            // Anchor L to game time at birth so absolute timers/cooldowns stay coherent under island getGameTime.
            this.logicalTick = bornGameTime;
            this.domain.owner = this;
        }

        /** Shadow effective TPS at current cost (20 when under budget). */
        public double shadowTps() {
            long c = Math.max(1L, costNanos);
            return c <= TICK_BUDGET_NANOS ? 20.0 : Math.min(20.0, 1.0e9 / c);
        }
    }

    /** Two LongIterators in sequence (core + halo). */
    public static final class DualLongIterator implements LongIterator {
        private final LongIterator a;
        private final LongIterator b;

        public DualLongIterator(LongIterator a, LongIterator b) {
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

    public record IslandEvent(long gameTime, String type, long survivorId,
                              long[] otherIds, int cells, String reason) {}

    private long nextId = 1;
    private final Long2LongOpenHashMap cellToIsland = new Long2LongOpenHashMap(256);
    /** Fresh block entities of retired islands, drained by Main. */
    final ConcurrentLinkedQueue<BlockEntity> orphanFreshBlockEntities = FreshBlockEntities.newQueue();
    /** Main-only within one rebuild: light owed by ended islands. */
    final OwedLight lightOfEndedIslands = new OwedLight();
    /** Light updates queued for a server-thread-only light engine. */
    final OwedLight lightForMain = new OwedLight();
    final Long2ObjectConcurrentHashMap<AfterIslandTick.Teardown> teardownLights = new Long2ObjectConcurrentHashMap<>();
    /** Final clocks for tags that outlive their owner; guarded by this map's monitor. */
    final Long2LongOpenHashMap retiredClocks = new Long2LongOpenHashMap();
    {
        cellToIsland.defaultReturnValue(-1L);
        retiredClocks.defaultReturnValue(Long.MIN_VALUE);
    }
    private final Long2ObjectOpenHashMap<PIsland> islands = new Long2ObjectOpenHashMap<>();
    private final ArrayDeque<IslandEvent> events = new ArrayDeque<>(128);
    private long lastAdvanceGameTime = Long.MIN_VALUE;

    public Collection<PIsland> islands() { return islands.values(); }

    /** Immutable identity list published after each rebuild commit for off-main ownership probes. */
    private volatile List<PIsland> identitySnapshot = List.of();

    public List<PIsland> identitySnapshot() { return identitySnapshot; }

    public List<IslandEvent> recentEvents() { return new ArrayList<>(events); }

    /** Immutable cell-to-island snapshot republished after every rebuild for off-main {@link #byCell} readers. */
    private volatile Long2ObjectOpenHashMap<PIsland> cellSnapshot;

    public PIsland byCell(long cellKey) {
        var snap = cellSnapshot;
        if (snap != null) return snap.get(cellKey);
        long id = cellToIsland.get(cellKey);
        return id < 0 ? null : islands.get(id);
    }

    private void logEvent(long gameTime, String type, long survivor, long[] others, int cells, String reason) {
        PIsland sv = islands.get(survivor);
        if (sv != null) sv.labelCache = null;
        for (long o : others) {
            PIsland po = islands.get(o);
            if (po != null) po.labelCache = null;
        }
        if (events.size() >= 128) events.pollFirst();
        events.addLast(new IslandEvent(gameTime, type, survivor, others, cells, reason));
    }

    /** Lead of the rebuild in progress (Main only). */
    private long birthLead;
    /** First deadline of an island born in the rebuild in progress (0: first unit anchors its grid). On Main's
     *  tick grid, so units L of all islands share the slot of Main's tick L. */
    private long birthDeadline;

    /**
     * Diffs {@code bfsIslands} against prior identities on Main, adding {@code birthLead} ticks and
     * {@code birthDeadline} to newly born islands ({@link BirthClock}).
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

    /** Pure core (no MC types) of the rebuild identity diff and commit. */
    public void applyRebuildCells(List<LongArrayList> bfsIslands, long gameTime) {
        long[] chosen = new long[bfsIslands.size()];
        for (int i = 0; i < bfsIslands.size(); i++) {
            LongArrayList bfs = bfsIslands.get(i);
            Long2LongOpenHashMap votes = new Long2LongOpenHashMap();
            votes.defaultReturnValue(0);
            for (int m = 0; m < bfs.size(); m++) {
                long cell = bfs.getLong(m);
                long prior = cellToIsland.get(cell);
                if (prior >= 0) votes.addTo(prior, 1);
            }
            long best = -1, bestCount = -1;
            // Restarting islands can be absorbed, but none keeps its identity.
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
                    logEvent(gameTime, "BORN", best, new long[0], bfs.size(), "new populated area");
                } else {
                    // New identity moves timers onto the new clock via assignDomain, preserving delays.
                    PIsland from = islands.get(restarted);
                    born.level = from.level;
                    born.alias = from.alias;
                    born.backlogSkippedNanos = from.backlogSkippedNanos;
                    born.domain.adoptTickIdentityFrom(from.domain);
                    logEvent(gameTime, "RESTART", best, contributors.toLongArray(), bfs.size(),
                            "clock back on the server's tick");
                }
            } else if (contributors.size() > 1) {
                contributors.rem(best);
                long[] merged = contributors.toLongArray();
                PIsland survivor = islands.get(best);
                for (long o : merged) {
                    PIsland gone = islands.get(o);
                    if (gone != null && survivor != null && CouplingGroups.ENABLED) {
                        // Survivor keeps its own clock: moving it forward would make its pending ticks overdue at once,
                        // since its own regions change no domain. assignDomain rebases the absorbed triggers onto it.
                        CouplingGroups.noteMergeClock(survivor.logicalTick - gone.logicalTick);
                    }
                }
                logEvent(gameTime, "MERGE", best, merged, bfs.size(), "cell adjacency (≤2-cell gap closed)");
            }
            chosen[i] = best;
        }
        // Splits: a prior identity claimed by several BFS islands stays on the largest fragment (ties: first).
        Long2LongOpenHashMap claimCount = new Long2LongOpenHashMap();
        claimCount.defaultReturnValue(0);
        for (long c : chosen) claimCount.addTo(c, 1);
        for (int i = 0; i < chosen.length; i++) {
            if (claimCount.get(chosen[i]) > 1) {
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
                        if (src != null) {
                            // Inherit clock, deadline grid, unit-head stamps and tick identity, so that a HOLD retry
                            // repeats no head work and migrated entities do not tick twice at this L.
                            p.logicalTick = src.logicalTick;
                            p.lagNanos = src.lagNanos;
                            p.nextDeadlineNanos = src.nextDeadlineNanos;
                            p.unitHeadAppliedL = src.unitHeadAppliedL;
                            p.functionHeadAppliedL = src.functionHeadAppliedL;
                            p.domain.adoptTickIdentityFrom(src.domain);
                        }
                        islands.put(id, p);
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
        // Commit cell map, member sets, and retire vanished ids.
        cellToIsland.clear();
        LongOpenHashSet live = new LongOpenHashSet(chosen.length);
        for (int i = 0; i < chosen.length; i++) {
            long id = chosen[i];
            live.add(id);
            PIsland p = islands.get(id);
            if (p == null) {
                p = new PIsland(id, gameTime);
                islands.put(id, p);
            }
            LongArrayList bfs = bfsIslands.get(i);
            p.publishCells(bfs);
            for (int m = 0; m < bfs.size(); m++) cellToIsland.put(bfs.getLong(m), id);
        }
        var it = islands.long2ObjectEntrySet().fastIterator();
        while (it.hasNext()) {
            var e = it.next();
            if (!live.contains(e.getLongKey())) {
                PIsland retired = e.getValue();
                if (retired.publishedTickDomain) {
                    synchronized (retiredClocks) {
                        retiredClocks.put(retired.id, retired.logicalTick);
                    }
                }
                logEvent(gameTime, "RETIRE", retired.id, new long[0],
                        retired.cells.size(), "no populated cells left");
                synchronized (retired.pendingIslandTasks) {
                    retired.retiredWallTime = gameTime;
                    retired.domain.chunks = null;
                    retired.retired = true;
                }
                FreshBlockEntities.retire(retired, orphanFreshBlockEntities);
                retired.light.leaveTo(lightOfEndedIslands);
                it.remove();
            }
        }
        // Self-check: 1:1 coverage vs BFS.
        int bfsCells = 0;
        for (LongArrayList b : bfsIslands) bfsCells += b.size();
        if (cellToIsland.size() != bfsCells || islands.size() != bfsIslands.size()) {
            IllegalStateException failure = new IllegalStateException(
                    "island registry coverage drift: cells " + cellToIsland.size()
                            + " != " + bfsCells + " or islands " + islands.size()
                            + " != " + bfsIslands.size());
            IslandCommands.publishAndPropagate(failure);
        }
        var snap = new Long2ObjectOpenHashMap<PIsland>(cellToIsland.size() * 2);
        for (var e : cellToIsland.long2LongEntrySet()) {
            PIsland p = islands.get(e.getLongValue());
            if (p != null) snap.put(e.getLongKey(), p);
        }
        cellSnapshot = snap;
        identitySnapshot = List.copyOf(islands.values());
    }

    /** Main thread, level tick head: advance shadow clocks one global tick from member EWMAs. */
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
                p.logicalTick++;
                p.lagNanos = Math.max(0, p.lagNanos - (TICK_BUDGET_NANOS - cost));
            } else {
                p.lagNanos += cost - TICK_BUDGET_NANOS;
                if (p.lagNanos >= cost) {
                    p.lagNanos -= cost;
                } else {
                    p.logicalTick++;
                }
            }
        }
    }
}
