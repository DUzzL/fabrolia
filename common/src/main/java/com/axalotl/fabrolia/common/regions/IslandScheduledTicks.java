package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.fastutil.Long2LongConcurrentHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenCustomHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.LongPredicate;
import java.util.function.Supplier;

/**
 * Owner-local scheduled block/fluid ticks with vanilla collect/run ordering and slice-local
 * visibility receipts. Island units collect at their own logical time; physical Main collects the
 * global-domain complement. Collected work stays registered until completion or failure restoration.
 */
public final class IslandScheduledTicks {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-IslandTicks");
    private static final long HOLD_LOG_INTERVAL_NANOS = 10_000_000_000L;
    private static final LongAdder SCHEDULED_HOLDS = new LongAdder();
    private static final AtomicLong HOLDS_REPORTED = new AtomicLong();
    private static final AtomicLong HOLD_LAST_LOG_NANOS = new AtomicLong();
    /** Consecutive same-L HOLDs before emitting SCHEDULED-HOLD-STUCK (and every multiple thereafter). */
    static final int SCHEDULED_HOLD_STUCK_STREAK = 200;
    /** Active slice on this thread so {@code willTickThisTick} stays phase-local. */
    private static final ThreadLocal<SliceExecution<?>> CURRENT_SLICE = new ThreadLocal<>();

    private IslandScheduledTicks() {}

    /** Read-only block-frontier decision retained until structural commit. */
    private static final class PreparedChunk<T> {
        final long chunkPos;
        final LevelChunkTicks<T> container;
        final ScheduledTick<T> head;
        final boolean admitted;

        PreparedChunk(long chunkPos, LevelChunkTicks<T> container,
                      ScheduledTick<T> head, boolean admitted) {
            this.chunkPos = chunkPos;
            this.container = container;
            this.head = head;
            this.admitted = admitted;
        }
    }

    /** One island lane after due-key discovery and read-only eligibility preparation. */
    private static final class PreparedIslandLane<T> {
        final LevelTicksIslandAccess<T> access;
        final BiConsumer<BlockPos, T> ticker;
        final AtomicInteger budget;
        final boolean blockLane;
        /** False for forced ticks (sprint/step), which use vanilla per-container refusal instead of holding. */
        final boolean mayHold;
        final LongArrayList dueChunks;
        final ArrayList<PreparedChunk<T>> prepared;
        boolean hold;
        long holdChunk = Long.MIN_VALUE;
        ScheduledTick<?> holdHead;
        String holdReason;

        PreparedIslandLane(LevelTicksIslandAccess<T> access, BiConsumer<BlockPos, T> ticker,
                           AtomicInteger budget, boolean blockLane, boolean mayHold,
                           LongArrayList dueChunks) {
            this.access = access;
            this.ticker = ticker;
            this.budget = budget;
            this.blockLane = blockLane;
            this.mayHold = mayHold;
            this.dueChunks = dueChunks;
            this.prepared = dueChunks == null ? new ArrayList<>(0) : new ArrayList<>(dueChunks.size());
        }
    }

    private static void markHold(PreparedIslandLane<?> lane, long chunkPos,
                                 ScheduledTick<?> head, String reason) {
        lane.hold = true;
        if (lane.holdChunk == Long.MIN_VALUE) {
            lane.holdChunk = chunkPos;
            lane.holdHead = head;
            lane.holdReason = reason;
        }
    }

    /** Counts one HOLD attempt at {@code unitTime} (resets streak when L advances). Coordinator-only. */
    static int recordHold(IslandRegistry.PIsland owner, long unitTime) {
        if (owner.scheduledHoldL != unitTime) {
            owner.scheduledHoldL = unitTime;
            owner.scheduledHoldStreak = 0;
        }
        return ++owner.scheduledHoldStreak;
    }

    static void clearHoldStreak(IslandRegistry.PIsland owner) {
        owner.scheduledHoldL = Long.MIN_VALUE;
        owner.scheduledHoldStreak = 0;
    }

    static boolean holdStreakStuck(int streak) {
        return streak > 0 && streak % SCHEDULED_HOLD_STUCK_STREAK == 0;
    }

    private static void noteHold(RegionizedServer rs, IslandRegistry.PIsland owner,
                                 long unitTime, PreparedIslandLane<?> lane) {
        long islandId = owner != null ? owner.id : -1;
        int streak = owner != null ? recordHold(owner, unitTime) : 0;
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            reportHold(rs.level, islandId, unitTime, lane);
            if (holdStreakStuck(streak)) {
                reportHoldStuck(rs.level, owner, unitTime, streak, lane);
            }
        });
    }

    private static void reportHoldStuck(ServerLevel level, IslandRegistry.PIsland owner,
                                        long unitTime, int streak, PreparedIslandLane<?> lane) {
        String message = "SCHEDULED-HOLD-STUCK streak=" + streak
                + " dim=" + level.dimension().identifier()
                + " island#" + owner.id + "/g" + owner.gen
                + " L=" + unitTime
                + " lane=" + (lane.blockLane ? "block" : "fluid")
                + " chunk=[" + ChunkPos.getX(lane.holdChunk)
                + "," + ChunkPos.getZ(lane.holdChunk) + "]"
                + " reason=" + lane.holdReason
                + " head=" + describeHead(lane.holdHead)
                + describeChunkReadiness(level, lane.holdChunk)
                + " -> still holding; the refused leg above is the bug to fix";
        LOGGER.warn("[scheduled-ticks] {}", message);
    }

    /** Probes every readiness leg independently; uses holder ticket level because C2ME nulls loadingChunkTracker. */
    private static String describeChunkReadiness(ServerLevel level, long chunkPos) {
        StringBuilder sb = new StringBuilder(160);
        ServerChunkCache cs;
        ChunkHolder holder;
        try {
            cs = level.getChunkSource();
            holder = cs.getVisibleChunkIfPresent(chunkPos);
        } catch (Throwable t) {
            return " readiness=probe-failed:" + t;
        }
        appendProbe(sb, "simLevel", () -> cs.chunkMap.getDistanceManager().getChunkLevel(chunkPos, true));
        appendProbe(sb, "entityTickingRange", () -> cs.chunkMap.getDistanceManager().inEntityTickingRange(chunkPos));
        appendProbe(sb, "ticketLevel", () -> holder == null ? "unloaded" : holder.getTicketLevel());
        appendProbe(sb, "tickingChunk", () -> holder != null && holder.getTickingChunk() != null);
        appendProbe(sb, "entitiesLoaded", () -> level.areEntitiesLoaded(chunkPos));
        appendProbe(sb, "shouldTickBlocks", () -> level.shouldTickBlocksAt(chunkPos));
        return sb.toString();
    }

    private static void appendProbe(StringBuilder sb, String name, Supplier<Object> leg) {
        sb.append(' ').append(name).append('=');
        try {
            sb.append(leg.get());
        } catch (Throwable t) {
            sb.append("probe-failed:").append(t.getClass().getSimpleName());
        }
    }

    private static void reportHold(ServerLevel level, long islandId, long unitTime,
                                   PreparedIslandLane<?> lane) {
        SCHEDULED_HOLDS.increment();
        long now = System.nanoTime();
        while (true) {
            long last = HOLD_LAST_LOG_NANOS.get();
            if (last != 0L && now - last < HOLD_LOG_INTERVAL_NANOS) return;
            if (HOLD_LAST_LOG_NANOS.compareAndSet(last, now)) break;
        }
        long total = SCHEDULED_HOLDS.sum();
        long sinceLast = Math.max(0L, total - HOLDS_REPORTED.getAndSet(total));
        String head = describeHead(lane.holdHead);
        String message = "SCHEDULED-HOLD total=" + total + " sinceLast=" + sinceLast
                + " dim=" + level.dimension().identifier()
                + " island#" + islandId
                + " L=" + unitTime
                + " lane=" + (lane.blockLane ? "block" : "fluid")
                + " chunk=[" + ChunkPos.getX(lane.holdChunk)
                + "," + ChunkPos.getZ(lane.holdChunk) + "]"
                + " reason=" + lane.holdReason + " head=" + head
                + describeChunkReadiness(level, lane.holdChunk);
        LOGGER.warn("[scheduled-ticks] {}", message);
    }

    /** Null-tolerant {@code LevelTicks.CONTAINER_DRAIN_ORDER}: empty containers sort last so PQ sifts never NPE. */
    private static Comparator<LevelChunkTicks<?>> containerOrder() {
        return (a, b) -> {
            ScheduledTick<?> ha = a.peek();
            ScheduledTick<?> hb = b.peek();
            if (ha == null) return hb == null ? 0 : 1;
            if (hb == null) return -1;
            return ScheduledTick.INTRA_TICK_DRAIN_ORDER.compare(ha, hb);
        };
    }

    /** Per-LevelTicks visibility registry: collect/poll/retire take readLock; clear/copy take writeLock. */
    public static final class SliceRegistry {
        final ReentrantReadWriteLock visibility = new ReentrantReadWriteLock();
        final Object membership = new Object();
        final ArrayList<SliceExecution<?>> active = new ArrayList<>();
    }

    /** One published slice; queues and pending set are accessed only under {@code state}. */
    static final class SliceExecution<T> {
        final LevelTicksIslandAccess<T> access;
        final SliceRegistry registry;
        final long clockIsland;
        final Object state = new Object();
        final ArrayDeque<ScheduledTick<T>> toRun = new ArrayDeque<>();
        final ArrayList<ScheduledTick<T>> alreadyRun = new ArrayList<>();
        final ObjectOpenCustomHashSet<ScheduledTick<?>> pending =
                new ObjectOpenCustomHashSet<>(ScheduledTick.UNIQUE_TICK_HASH);

        SliceExecution(LevelTicksIslandAccess<T> access, SliceRegistry registry, long clockIsland) {
            this.access = access;
            this.registry = registry;
            this.clockIsland = clockIsland;
        }
    }

    private static long currentClockIsland() {
        if (Thread.currentThread() instanceof RegionWorkerThread worker) {
            EpochDomain domain = worker.currentRegion != null
                    ? worker.currentRegion.domain : worker.currentDomain;
            if (domain != null && domain.owner != null && domain.unitGameTime != 0L) {
                return domain.owner.id;
            }
        }
        return FabroliaTickDomain.WALL;
    }

    private static <T> ScheduledTick<T> copyToCallerClock(
            LevelTicksIslandAccess<T> source, LevelTicksIslandAccess<T> target,
            long callerIsland, long island, ScheduledTick<T> tick) {
        if (source == target && callerIsland == island
                && (island != FabroliaTickDomain.WALL || !IslandClock.mainBeforeTick())) return tick;
        long sourceNow = source.fabrolia$clockNow(island);
        long callerNow;
        if (callerIsland == FabroliaTickDomain.WALL) {
            callerNow = target.fabrolia$clockNow(FabroliaTickDomain.WALL);
            // Match rebaseScheduledTick's delay bases so a copied tick stays due on the source tick.
            if (island != FabroliaTickDomain.WALL) sourceNow = LandingGate.delayBase(sourceNow);
            sourceNow = IslandClock.delayBase(sourceNow);
        } else {
            callerNow = IslandClock.contextTime();
        }
        long delta = callerNow - sourceNow;
        return delta == 0L ? tick : new ScheduledTick<>(tick.type(), tick.pos(),
                tick.triggerTick() + delta, tick.priority(), tick.subTickOrder());
    }

    private static <T> SliceExecution<T> registerSlice(LevelTicksIslandAccess<T> access) {
        SliceRegistry registry = access.fabrolia$sliceRegistry();
        SliceExecution<T> execution = new SliceExecution<>(access, registry, currentClockIsland());
        synchronized (registry.membership) {
            registry.active.add(execution);
        }
        return execution;
    }

    private static void retireSlice(SliceExecution<?> execution) {
        SliceRegistry registry = execution.registry;
        synchronized (registry.membership) {
            if (!registry.active.remove(execution)) {
                throw new IllegalStateException("scheduled-tick slice retired twice");
            }
        }
    }

    /** Phase-local {@code willTickThisTick}; null outside a custom slice falls through to vanilla. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static <T> Boolean willTickCollected(LevelTicks<T> scheduler, BlockPos pos, T type) {
        LevelTicksIslandAccess<T> access = (LevelTicksIslandAccess<T>) scheduler;
        SliceExecution<?> raw = CURRENT_SLICE.get();
        if (raw == null || raw.access != access) return null;
        SliceExecution<T> execution = (SliceExecution<T>) raw;
        synchronized (execution.state) {
            // Rebuild whenever empty (matching vanilla, even after the last tick polls).
            if (execution.pending.isEmpty()) {
                execution.pending.addAll((ArrayDeque) execution.toRun);
            }
            return execution.pending.contains(ScheduledTick.probe(type, pos));
        }
    }

    /**
     * Clears detached slice queues and vanilla state under one write-side visibility cut (leaves pending stale like
     * vanilla).
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static void clearCollectedArea(
            LevelTicks<?> scheduler, BoundingBox box, Runnable vanillaClear) {
        LevelTicksIslandAccess<?> access = (LevelTicksIslandAccess<?>) scheduler;
        SliceRegistry registry = access.fabrolia$sliceRegistry();
        Lock write = registry.visibility.writeLock();
        write.lock();
        try {
            TickStripes stripes = access.fabrolia$tickStripes();
            int[] held = stripes.lockAll();
            try {
                for (SliceExecution<?> raw : registry.active) {
                    SliceExecution lane = raw;
                    synchronized (lane.state) {
                        lane.alreadyRun.removeIf(t -> box.isInside(((ScheduledTick<?>) t).pos()));
                        lane.toRun.removeIf(t -> box.isInside(((ScheduledTick<?>) t).pos()));
                    }
                }
                vanillaClear.run();
            } finally {
                stripes.unlock(held);
            }
        } finally {
            write.unlock();
        }
    }

    /**
     * Full {@code copyAreaFrom} across vanilla and active custom slices. Snapshots source before
     * releasing its locks to avoid source/target lock cycles, normalizing into the caller clock.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <T> void copyCollectedAreaFrom(
            LevelTicks<T> target, LevelTicks<T> source, BoundingBox box, Vec3i offset) {
        LevelTicksIslandAccess<T> sourceAccess = (LevelTicksIslandAccess<T>) source;
        LevelTicksIslandAccess<T> targetAccess = (LevelTicksIslandAccess<T>) target;
        SliceRegistry registry = sourceAccess.fabrolia$sliceRegistry();
        ArrayList<ScheduledTick<T>> selected = new ArrayList<>();
        long caller = currentClockIsland();
        Lock write = registry.visibility.writeLock();
        write.lock();
        try {
            TickStripes sourceStripes = sourceAccess.fabrolia$tickStripes();
            int[] sourceHeld = sourceStripes.lockAll();
            try {
                // Vanilla category order: already-run, pending, durable.
                for (ScheduledTick<T> tick : sourceAccess.fabrolia$vanillaAlreadyRunThisTick()) {
                    if (!box.isInside(tick.pos())) continue;
                    selected.add(copyToCallerClock(sourceAccess, targetAccess,
                            caller, FabroliaTickDomain.WALL, tick));
                }
                for (SliceExecution<?> raw : registry.active) {
                    SliceExecution<T> lane = (SliceExecution<T>) raw;
                    synchronized (lane.state) {
                        for (ScheduledTick<T> tick : lane.alreadyRun) {
                            if (!box.isInside(tick.pos())) continue;
                            selected.add(copyToCallerClock(sourceAccess, targetAccess,
                                    caller, lane.clockIsland, tick));
                        }
                    }
                }
                for (ScheduledTick<T> tick : sourceAccess.fabrolia$vanillaToRunThisTick()) {
                    if (!box.isInside(tick.pos())) continue;
                    selected.add(copyToCallerClock(sourceAccess, targetAccess,
                            caller, FabroliaTickDomain.WALL, tick));
                }
                for (SliceExecution<?> raw : registry.active) {
                    SliceExecution<T> lane = (SliceExecution<T>) raw;
                    synchronized (lane.state) {
                        for (ScheduledTick<T> tick : lane.toRun) {
                            if (!box.isInside(tick.pos())) continue;
                            selected.add(copyToCallerClock(sourceAccess, targetAccess,
                                    caller, lane.clockIsland, tick));
                        }
                    }
                }

                Long2ObjectMap<LevelChunkTicks<T>> containers = sourceAccess.fabrolia$allContainers();
                int minChunkX = box.minX() >> 4;
                int maxChunkX = box.maxX() >> 4;
                int minChunkZ = box.minZ() >> 4;
                int maxChunkZ = box.maxZ() >> 4;
                for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
                    for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                        LevelChunkTicks<T> container = containers.get(ChunkPos.pack(chunkX, chunkZ));
                        if (container == null) continue;
                        synchronized (container) {
                            long island = container instanceof FabroliaTickDomain domain
                                    ? domain.fabrolia$domainIsland() : FabroliaTickDomain.WALL;
                            for (ScheduledTick<T> tick : container.getAll()
                                    .filter(t -> box.isInside(t.pos())).toList()) {
                                selected.add(copyToCallerClock(sourceAccess, targetAccess,
                                        caller, island, tick));
                            }
                        }
                    }
                }
            } finally {
                sourceStripes.unlock(sourceHeld);
            }
        } finally {
            write.unlock();
        }

        if (selected.isEmpty()) return;
        long minSubTick = Long.MAX_VALUE;
        long maxSubTick = Long.MIN_VALUE;
        for (ScheduledTick<T> tick : selected) {
            minSubTick = Math.min(minSubTick, tick.subTickOrder());
            maxSubTick = Math.max(maxSubTick, tick.subTickOrder());
        }
        for (ScheduledTick<T> tick : selected) {
            target.schedule(new ScheduledTick<>(tick.type(), tick.pos().offset(offset),
                    tick.triggerTick(), tick.priority(),
                    tick.subTickOrder() - minSubTick + maxSubTick + 1L));
        }
    }

    /**
     * Async-islands Main slot handler: registers scheduler/ticker/budget on {@code RegionizedServer}
     * and runs only global-domain due chunks on Main; island-owned chunks run in their own units.
     *
     * @return true if handled; false when async islands are off.
     */
    public static <T> boolean slotPartitionedAsync(LevelTicks<T> scheduler, ServerLevel level,
                                                   long gameTime, int maxTicks,
                                                   BiConsumer<BlockPos, T> ticker) {
        if (!RegionScheduler.isActive()) return false;
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive) return false;
        @SuppressWarnings("unchecked")
        LevelTicksIslandAccess<T> access = (LevelTicksIslandAccess<T>) scheduler;
        boolean isBlock = scheduler == level.getBlockTicks();
        AtomicInteger budget = isBlock ? rs.blockTickBudget : rs.fluidTickBudget;
        budget.set(maxTicks);
        if (isBlock) {
            rs.blockTicksAccess = access;
            rs.blockTicker = ticker;
        } else {
            rs.fluidTicksAccess = access;
            rs.fluidTicker = ticker;
        }
        Long2LongMap nextTick = access.fabrolia$nextTickForContainer();
        if (nextTick.isEmpty()) return true;
        LongArrayList globals = discoverGlobalDueChunks(rs, gameTime, access, nextTick);
        if (globals != null) {
            runSlice(access, globals, gameTime, budget, ticker);
        }
        return true;
    }

    private record CausalPreflightHold(long chunkPos, ScheduledTick<?> head, String reason) {}

    /**
     * Read-only causal admission probe before unit producer phases mutate this candidate tick.
     * Only containers that may hold a pulse-sensitive block tick are normalized and scanned.
     *
     * @return false when the unit must retry the same L before entering producer phases.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    static boolean preflightIslandScheduled(RegionizedServer rs, EpochDomain d, long unitTime) {
        Object accessObj = rs.blockTicksAccess;
        if (accessObj == null || d.owner == null) return true;
        LevelTicksIslandAccess access = (LevelTicksIslandAccess) accessObj;
        Long2LongMap nextTick = access.fabrolia$nextTickForContainer();
        if (nextTick.isEmpty()) return true;

        IslandRegistry.PIsland owner = d.owner;
        CausalPreflightHold hold = null;
        var cells = owner.cells.iterator();
        while (cells.hasNext() && hold == null) {
            long cellKey = cells.nextLong();
            Region core = rs.regionizer().peekByGridKey(cellKey);
            if (core == null || core.domain != d) {
                throw scheduledDiscoveryInvariant("causal preflight owner core", cellKey, core, d);
            }
            hold = probeCausalPreflightCell(rs, d, access, nextTick, cellKey, unitTime);
        }

        var haloCells = owner.haloCells.iterator();
        while (haloCells.hasNext() && hold == null) {
            long cellKey = haloCells.nextLong();
            Region halo = rs.regionizer().peekByGridKey(cellKey);
            int populatedChunks = halo == null ? 0 : halo.fullChunkCount.get();
            if (populatedChunks == 0) continue;
            if (populatedChunks < 0 || halo.domain != d) {
                throw scheduledDiscoveryInvariant("causal preflight populated owner halo",
                        cellKey, halo, d);
            }
            hold = probeCausalPreflightCell(rs, d, access, nextTick, cellKey, unitTime);
        }
        if (hold == null) return true;

        PreparedIslandLane diagnostic = new PreparedIslandLane(
                access, null, new AtomicInteger(0), true, true, null);
        markHold(diagnostic, hold.chunkPos(), hold.head(), hold.reason());
        noteHold(rs, owner, unitTime, diagnostic);
        return false;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static CausalPreflightHold probeCausalPreflightCell(
            RegionizedServer rs, EpochDomain d, LevelTicksIslandAccess access,
            Long2LongMap nextTick, long cellKey, long unitTime) {
        Long2ObjectMap<LevelChunkTicks<Object>> containers = access.fabrolia$allContainers();
        LongArrayList scheduled = scheduledChunksInCell(rs, nextTick, cellKey);
        if (scheduled.isEmpty()) return null;
        boolean frontierClosed = hasClosedScheduledFrontier(rs, d, cellKey);
        for (int i = 0, n = scheduled.size(); i < n; i++) {
            long chunkPos = scheduled.getLong(i);
            if (nextTick.get(chunkPos) == Long.MAX_VALUE) continue;
            LevelChunkTicks<Object> container = containers.get(chunkPos);
            if (container == null) continue;
            ScheduledTick<Object> head = container.peek();
            if (head == null) continue;
            CausalScheduledTickIndex hint = (CausalScheduledTickIndex) (Object) container;
            if (!ScheduledTickIslandAdmission.requiresPulseCoherence(head.type())
                    && !hint.fabrolia$mayContainPulseSensitiveTick()) {
                continue;
            }
            // Idempotent owner-clock heal for cold causal candidates; consumes no work.
            long next = TickDomains.enforceConsumerDomain(
                    rs.level, access, chunkPos, d.owner.id, d.owner.gen, unitTime);
            if (next > unitTime) continue;
            container = containers.get(chunkPos);
            head = container != null ? container.peek() : null;
            if (container == null || head == null || head.triggerTick() > unitTime
                    || !hasDuePulseSensitiveTick(container, head, unitTime)) {
                continue;
            }
            if (!frontierClosed) {
                return new CausalPreflightHold(chunkPos, head,
                        "pulse-sensitive-head-preflight/open-write-frontier");
            }
            boolean entityDmBefore = inEntityTickingRange(rs.level, chunkPos);
            if (access.fabrolia$tickCheck().test(chunkPos)) {
                endHold(container);
                continue;
            }
            boolean entityDmAfter = inEntityTickingRange(rs.level, chunkPos);
            if ((entityDmBefore || entityDmAfter)
                    && holdsFor(rs.level, d.owner, unitTime, chunkPos, container)) {
                return new CausalPreflightHold(chunkPos, head,
                        "pulse-sensitive-head-preflight/exact-refusal/dm-true");
            }
        }
        return null;
    }

    /** Narrowing heuristic only (simulation level <= 31, not vanilla's full tickCheck):
     *  outside DM range vanilla refuses for distance alone, so holding would freeze. */
    private static boolean inEntityTickingRange(ServerLevel level, long chunkPos) {
        return level.getChunkSource().chunkMap.getDistanceManager().inEntityTickingRange(chunkPos);
    }

    /** Whether a refused due pulse-sensitive container in simulated range holds the island at this L
     *  (chunk ticket level must ask for ticking, bounded by {@link ScheduledTickIslandAdmission.HoldBudget}). */
    private static boolean holdsFor(ServerLevel level, IslandRegistry.PIsland island, long unitTime,
                                    long chunkPos, LevelChunkTicks<?> container) {
        CausalScheduledTickIndex index = (CausalScheduledTickIndex) (Object) container;
        var holder = level.getChunkSource().getVisibleChunkIfPresent(chunkPos);
        if (holder == null || !ScheduledTickIslandAdmission.loadsToTicking(holder.getTicketLevel())) {
            endHold(container);
            return false;
        }
        if (index.fabrolia$holdUsedUp()) return false;
        if (island.readinessHolds.allows(unitTime, System.nanoTime())) return true;
        index.fabrolia$setHoldUsedUp(true);
        LOGGER.warn("[scheduled-ticks] SCHEDULED-HOLD-LIMIT dim={} chunk=[{},{}]{} -> the island goes on; "
                        + "this chunk's scheduled ticks wait until it is ready, as in vanilla",
                level.dimension().identifier(), ChunkPos.getX(chunkPos), ChunkPos.getZ(chunkPos),
                describeChunkReadiness(level, chunkPos));
        return false;
    }

    private static void endHold(LevelChunkTicks<?> container) {
        CausalScheduledTickIndex index = (CausalScheduledTickIndex) (Object) container;
        if (index.fabrolia$holdUsedUp()) index.fabrolia$setHoldUsedUp(false);
    }

    /** First island unit segment (before block events): block lane then fluid lane in vanilla order.
     *  A transient refusal on a due pulse-sensitive block tick holds the entire unit at this L when
     *  {@code mayHold} is true; returns true if admitted, false if held. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static boolean runIslandScheduled(RegionizedServer rs, EpochDomain d, long unitTime, boolean mayHold) {
        // Fresh 65536 budget per island tick (vanilla is 65536 per level tick; sharing main's
        // budget starves islands under main-thread stalls). Fail-closed admission is block-lane only.
        PreparedIslandLane<?> block = prepareIslandLane(rs, d, unitTime,
                rs.blockTicksAccess, rs.blockTicker, new AtomicInteger(65536), true, mayHold);
        if (block.hold) {
            noteHold(rs, d.owner, unitTime, block);
            return false;
        }
        SliceExecution<?> blockExecution = commitPreparedBlockLane(block, unitTime);
        if (block.hold) {
            noteHold(rs, d.owner, unitTime, block);
            return false;
        }
        if (d.owner != null) clearHoldStreak(d.owner);

        if (blockExecution != null) {
            runCollectedSlice((SliceExecution) blockExecution, (BiConsumer) block.ticker);
        }
        // Vanilla order: collect fluid only after all block handlers so delay-0 fluid ticks are visible.
        runVanillaIslandLane(rs, d, unitTime, rs.fluidTicksAccess, rs.fluidTicker,
                new AtomicInteger(65536));
        return true;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static PreparedIslandLane<?> prepareIslandLane(
            RegionizedServer rs, EpochDomain d, long unitTime,
            Object accessObj, BiConsumer tickerRaw,
            AtomicInteger budget, boolean blockLane, boolean mayHold) {
        if (accessObj == null || tickerRaw == null) {
            return new PreparedIslandLane<>(null, null, budget, blockLane, mayHold, null);
        }
        LevelTicksIslandAccess access = (LevelTicksIslandAccess) accessObj;
        Long2LongMap nextTick = access.fabrolia$nextTickForContainer();
        if (nextTick.isEmpty()) {
            return new PreparedIslandLane<>(access, tickerRaw, budget, blockLane, mayHold, null);
        }
        LongArrayList due = discoverIslandDueChunks(rs, d, unitTime, access, nextTick, false);
        PreparedIslandLane lane = new PreparedIslandLane(
                access, tickerRaw, budget, blockLane, mayHold, due);
        if (due != null) {
            prepareBlockSlice(rs, d, lane, unitTime);
        }
        return lane;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void runVanillaIslandLane(
            RegionizedServer rs, EpochDomain d, long unitTime,
            Object accessObj, BiConsumer tickerRaw,
            AtomicInteger budget) {
        if (accessObj == null || tickerRaw == null) return;
        LevelTicksIslandAccess access = (LevelTicksIslandAccess) accessObj;
        Long2LongMap nextTick = access.fabrolia$nextTickForContainer();
        if (nextTick.isEmpty()) return;
        LongArrayList due = discoverIslandDueChunks(rs, d, unitTime, access, nextTick, true);
        if (due == null) return;
        runSlice(access, due, unitTime, budget, tickerRaw, NewlyTickingChunks.ofOrNull(rs.level));
    }

    @SuppressWarnings({"rawtypes"})
    private static LongArrayList discoverIslandDueChunks(
            RegionizedServer rs, EpochDomain d, long unitTime,
            LevelTicksIslandAccess access, Long2LongMap nextTick, boolean closedFrontierOnly) {
        LongArrayList due = null;
        IslandRegistry.PIsland owner = d.owner;
        if (owner == null) return null;

        // Owner-local discovery over core + populated halo cells; a newly FULL halo may supply
        // work only once its one-cell write margin is also owned (block candidates kept for HOLD).
        long laneIslandId = owner.id;
        long laneGen = owner.gen;
        var cells = owner.cells.iterator();
        while (cells.hasNext()) {
            long cellKey = cells.nextLong();
            Region core = rs.regionizer().peekByGridKey(cellKey);
            if (core == null || core.domain != d) {
                throw scheduledDiscoveryInvariant("owner core", cellKey, core, d);
            }
            due = probeCellDueChunks(rs, access, nextTick, cellKey,
                    laneIslandId, laneGen, unitTime, due);
        }

        var haloCells = owner.haloCells.iterator();
        while (haloCells.hasNext()) {
            long cellKey = haloCells.nextLong();
            Region halo = rs.regionizer().peekByGridKey(cellKey);
            int populatedChunks = halo == null ? 0 : halo.fullChunkCount.get();
            if (populatedChunks == 0) continue;
            if (populatedChunks < 0 || halo.domain != d) {
                throw scheduledDiscoveryInvariant("populated owner halo", cellKey, halo, d);
            }
            if (closedFrontierOnly && !hasClosedScheduledFrontier(rs, d, cellKey)) continue;
            due = probeCellDueChunks(rs, access, nextTick, cellKey,
                    laneIslandId, laneGen, unitTime, due);
        }
        return due;
    }

    /**
     * True when a chunk is loaded within two cells of the island's core that the next rebuild will join to it: in a
     * halo cell without its one-cell write margin, or right behind the halo. Lightning, conduits and raids reach there.
     */
    static boolean hasOpenPopulatedFrontier(RegionizedServer rs, EpochDomain d) {
        IslandRegistry.PIsland owner = d.owner;
        if (owner == null) return false;
        var haloCells = owner.haloCells.iterator();
        while (haloCells.hasNext()) {
            long cellKey = haloCells.nextLong();
            boolean populated = isPopulated(rs.regionizer().peekByGridKey(cellKey));
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    long key = ChunkPos.pack((int) cellKey + dx, (int) (cellKey >> 32) + dz);
                    Region near = rs.regionizer().peekByGridKey(key);
                    if ((populated || isPopulated(near))
                            && (near == null ? rs.domainForCreation(key) : near.domain) != d) return true;
                }
            }
        }
        return false;
    }

    static boolean isPopulated(Region region) {
        return region != null && region.fullChunkCount.get() > 0;
    }

    private static boolean hasClosedScheduledFrontier(
            RegionizedServer rs, EpochDomain d, long cellKey) {
        if (d.owner.cells.contains(cellKey)) return true;
        int cellX = (int) cellKey;
        int cellZ = (int) (cellKey >> 32);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                long neighborKey = ((cellX + dx) & 0xFFFFFFFFL)
                        | (((cellZ + dz) & 0xFFFFFFFFL) << 32);
                Region neighbor = rs.regionizer().peekByGridKey(neighborKey);
                EpochDomain target = neighbor == null
                        ? rs.domainForCreation(neighborKey) : neighbor.domain;
                if (target != d) return false;
            }
        }
        return true;
    }

    /** Discover physical-Main due chunks from the FULL-transition discovery cell set; prunes
     *  adopted cells once their owner core/halo frontier is verified. */
    private static <T> LongArrayList discoverGlobalDueChunks(
            RegionizedServer rs, long gameTime, LevelTicksIslandAccess<T> access,
            Long2LongMap nextTick) {
        LongArrayList due = null;
        ThreadedRegionizer regionizer = rs.regionizer();
        var cells = rs.scheduledTickDiscoveryCellsMainThread("global discovery").iterator();
        while (cells.hasNext()) {
            long cellKey = cells.nextLong();
            Region region = regionizer.peekByGridKey(cellKey);
            if (region == null || region.fullChunkCount.get() <= 0 || region.domain == null) {
                throw scheduledDiscoveryInvariant(
                        "physical-Main candidate", cellKey, region, rs.globalDomain);
            }
            EpochDomain domain = region.domain;
            IslandRegistry.PIsland owner = domain.owner;
            if (owner != null) {
                if (owner.retired
                        || (!owner.cells.contains(cellKey) && !owner.haloCells.contains(cellKey))) {
                    throw scheduledDiscoveryInvariant(
                            "adopted candidate outside owner frontier", cellKey, region, domain);
                }
                cells.remove();
                continue;
            }
            if (domain != rs.globalDomain) {
                throw scheduledDiscoveryInvariant(
                        "ownerless non-global candidate", cellKey, region, rs.globalDomain);
            }
            due = probeCellDueChunks(rs, access, nextTick, cellKey, -1L, -1L, gameTime, due);
        }
        return due;
    }

    /** Group function of every {@code nextTickForContainer} map ({@link RegionGrid#DEFAULT_SHIFT}). */
    public static long scheduledTickCell(long chunkPos) {
        return TICK_CELLS.keyFor(chunkPos);
    }

    private static final RegionGrid TICK_CELLS = new RegionGrid(RegionGrid.DEFAULT_SHIFT);

    /** Chunk positions in {@code cellKey} that hold scheduled ticks, sorted x-then-z to preserve
     *  deterministic PriorityQueue tie-break insertion order for loaded containers. */
    private static LongArrayList scheduledChunksInCell(RegionizedServer rs, Long2LongMap nextTick,
                                                       long cellKey) {
        if (rs.regionizer().grid.shift != TICK_CELLS.shift
                || !(nextTick instanceof Long2LongConcurrentHashMap indexed)) {
            throw new IllegalStateException("scheduled-tick cell index does not match the region grid");
        }
        LongArrayList chunks = new LongArrayList();
        indexed.collectKeysInGroup(cellKey, chunks);
        chunks.sort((a, b) -> {
            int x = Integer.compare((int) a, (int) b);
            return x != 0 ? x : Integer.compare((int) (a >> 32), (int) (b >> 32));
        });
        return chunks;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static LongArrayList probeCellDueChunks(
            RegionizedServer rs, LevelTicksIslandAccess access, Long2LongMap nextTick,
            long cellKey, long laneIslandId, long laneGen, long laneTime,
            LongArrayList due) {
        LongArrayList scheduled = scheduledChunksInCell(rs, nextTick, cellKey);
        for (int i = 0, n = scheduled.size(); i < n; i++) {
            long chunkPos = scheduled.getLong(i);
            if (nextTick.get(chunkPos) == Long.MAX_VALUE) continue;
            long next = TickDomains.enforceConsumerDomain(
                    rs.level, access, chunkPos, laneIslandId, laneGen, laneTime);
            if (next > laneTime) continue;
            if (due == null) due = new LongArrayList(16);
            due.add(chunkPos);
        }
        return due;
    }

    private static IllegalStateException scheduledDiscoveryInvariant(
            String scope, long cellKey, Region region, EpochDomain expected) {
        String actual = region == null ? "<missing-region>"
                : region.domain == null ? "<null-domain>"
                : region.domain == expected ? "expected"
                : region.domain.owner == null ? "global/ownerless"
                : "island#" + region.domain.owner.id + "/gen" + region.domain.owner.gen;
        return new IllegalStateException("scheduled-tick discovery invariant failed: scope="
                + scope + " cell=" + (int) cellKey + "," + (int) (cellKey >> 32)
                + " full=" + (region == null ? -1 : region.fullChunkCount.get())
                + " actualDomain=" + actual);
    }

    private static <T> boolean hasDuePulseSensitiveTick(LevelChunkTicks<T> container,
                                                        ScheduledTick<T> head,
                                                        long gameTime) {
        if (head != null && head.triggerTick() <= gameTime
                && ScheduledTickIslandAdmission.requiresPulseCoherence(head.type())) {
            return true;
        }
        CausalScheduledTickIndex index = (CausalScheduledTickIndex) (Object) container;
        if (!index.fabrolia$mayContainPulseSensitiveTick()) return false;
        synchronized (container) {
            return container.getAll().anyMatch(tick -> tick.triggerTick() <= gameTime
                    && ScheduledTickIslandAdmission.requiresPulseCoherence(tick.type()));
        }
    }

    /** Read-only eligibility pass for the island block lane (outside tick stripes to avoid
     *  holder<->tickLock inversion). */
    private static <T> void prepareBlockSlice(RegionizedServer rs, EpochDomain d,
                                               PreparedIslandLane<T> lane,
                                               long gameTime) {
        ServerLevel level = rs.level;
        LevelTicksIslandAccess<T> access = lane.access;
        Long2ObjectMap<LevelChunkTicks<T>> containers = access.fabrolia$allContainers();
        LongPredicate tickCheck = access.fabrolia$tickCheck();
        NewlyTickingChunks stamps = NewlyTickingChunks.ofOrNull(level);
        long checkedCell = 0;
        boolean checkedFrontier = false;
        boolean frontierClosed = false;
        for (int i = 0, n = lane.dueChunks.size(); i < n; i++) {
            long chunkPos = lane.dueChunks.getLong(i);
            LevelChunkTicks<T> container = containers.get(chunkPos);
            if (container == null) {
                lane.prepared.add(new PreparedChunk<>(chunkPos, null, null, false));
                continue;
            }
            ScheduledTick<T> peek = container.peek();
            if (peek == null || peek.triggerTick() > gameTime) {
                lane.prepared.add(new PreparedChunk<>(chunkPos, container, peek, false));
                continue;
            }
            long cellKey = rs.regionizer().grid.keyFor(chunkPos);
            if (!checkedFrontier || checkedCell != cellKey) {
                frontierClosed = hasClosedScheduledFrontier(rs, d, cellKey);
                checkedCell = cellKey;
                checkedFrontier = true;
            }
            if (!frontierClosed) {
                lane.prepared.add(new PreparedChunk<>(chunkPos, container, peek, false));
                if (lane.mayHold && hasDuePulseSensitiveTick(container, peek, gameTime)) {
                    markHold(lane, chunkPos, peek, "pulse-sensitive-open-write-frontier");
                }
                continue;
            }

            boolean entityDmBefore = inEntityTickingRange(level, chunkPos);
            boolean exact = tickCheck.test(chunkPos);
            if (exact && stamps != null && !stamps.schedTicksAt(chunkPos, gameTime)) {
                // Chunk started ticking after Main's scheduled-tick slot: vanilla per-container refusal, never HOLD.
                lane.prepared.add(new PreparedChunk<>(chunkPos, container, peek, false));
                continue;
            }
            if (exact) {
                endHold(container);
                lane.prepared.add(new PreparedChunk<>(chunkPos, container, peek, true));
                continue;
            }
            lane.prepared.add(new PreparedChunk<>(chunkPos, container, peek, false));
            boolean entityDmAfter = inEntityTickingRange(level, chunkPos);
            boolean entityDmReady = entityDmBefore || entityDmAfter;
            boolean pulseCoherenceRequired = lane.mayHold && entityDmReady
                    && hasDuePulseSensitiveTick(container, peek, gameTime)
                    && holdsFor(level, d.owner, gameTime, chunkPos, container);
            ScheduledTickIslandAdmission.Decision decision =
                    ScheduledTickIslandAdmission.classify(false, entityDmReady, pulseCoherenceRequired);
            if (decision == ScheduledTickIslandAdmission.Decision.HOLD) {
                markHold(lane, chunkPos, peek, "pulse-sensitive-exact-refusal/dm-true");
            }
        }
    }

    /** Revalidate canonical block containers/heads under stripes; pulse-sensitive drift holds
     *  the unit, while ordinary drift falls back to per-container refusal. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean validatePreparedIslandLane(PreparedIslandLane<?> rawLane,
                                                       long unitTime) {
        PreparedIslandLane lane = rawLane;
        if (lane.access == null || lane.dueChunks == null) return true;
        Long2ObjectMap<LevelChunkTicks<Object>> containers = lane.access.fabrolia$allContainers();
        for (int i = 0, n = lane.prepared.size(); i < n; i++) {
            PreparedChunk<Object> prepared = (PreparedChunk<Object>) lane.prepared.get(i);
            LevelChunkTicks<Object> current = containers.get(prepared.chunkPos);
            ScheduledTick<Object> currentHead = current != null ? current.peek() : null;
            boolean stable = ScheduledTickIslandAdmission.preparedShapeStable(
                    prepared.container, current, prepared.head, currentHead);
            if (stable && prepared.admitted) {
                stable = prepared.head != null && prepared.head.triggerTick() <= unitTime;
            }
            if (!stable) {
                boolean preparedPulse = prepared.head != null
                        && prepared.head.triggerTick() <= unitTime
                        && ScheduledTickIslandAdmission.requiresPulseCoherence(prepared.head.type());
                boolean currentPulse = current != null
                        && hasDuePulseSensitiveTick(current, currentHead, unitTime);
                if (lane.mayHold && (preparedPulse || currentPulse)) {
                    markHold(lane, prepared.chunkPos,
                            currentPulse ? currentHead : prepared.head,
                            current == prepared.container
                                    ? "pulse-sensitive-head-drift"
                                    : "pulse-sensitive-container-drift");
                    return false;
                }
                lane.prepared.set(i, new PreparedChunk<>(
                        prepared.chunkPos, current, currentHead, false));
            }
        }
        return true;
    }

    /** Revalidate, detach, and collect the prepared block frontier under
     *  visibility read lock -> ascending tick stripes (never re-reading exact readiness). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static SliceExecution<?> commitPreparedBlockLane(
            PreparedIslandLane<?> lane, long gameTime) {
        if (lane.access == null || lane.dueChunks == null) return null;
        SliceRegistry registry = lane.access.fabrolia$sliceRegistry();
        Lock read = registry.visibility.readLock();
        read.lock();
        try {
            // Lock order: visibility -> scheduler stripes (ascending) -> slice state -> container.
            TickStripes stripes = lane.access.fabrolia$tickStripes();
            int[] held = stripes.lockSorted(lane.prepared.size(),
                    i -> ((PreparedChunk<?>) lane.prepared.get((int) i)).chunkPos);
            try {
                try {
                    if (!validatePreparedIslandLane(lane, gameTime)) return null;
                    PriorityQueue<?> ready = commitPreparedIslandSlice((PreparedIslandLane) lane);
                    return collectSlice((LevelTicksIslandAccess) lane.access,
                            (PriorityQueue) ready, gameTime, lane.budget);
                } catch (Throwable thrown) {
                    Throwable failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
                    failure = reindexPreparedAfterFailure(lane.access, lane.prepared, failure);
                    FailStops.<RuntimeException>rethrow(failure);
                    return null;
                }
            } finally {
                stripes.unlock(held);
            }
        } finally {
            read.unlock();
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static PriorityQueue<LevelChunkTicks<Object>> commitPreparedIslandSlice(
            PreparedIslandLane lane) {
        LevelTicksIslandAccess<Object> access = lane.access;
        Long2ObjectMap<LevelChunkTicks<Object>> containers = access.fabrolia$allContainers();
        Long2LongMap nextTick = access.fabrolia$nextTickForContainer();
        PriorityQueue<LevelChunkTicks<Object>> containersToTick =
                new PriorityQueue<>((Comparator) containerOrder());
        for (int i = 0, n = lane.prepared.size(); i < n; i++) {
            PreparedChunk<Object> prepared = (PreparedChunk<Object>) lane.prepared.get(i);
            LevelChunkTicks<Object> current = containers.get(prepared.chunkPos);
            if (prepared.container == null) {
                if (current == null) nextTick.remove(prepared.chunkPos);
                continue;
            }
            if (prepared.admitted) {
                nextTick.remove(prepared.chunkPos);
                containersToTick.add(prepared.container);
                continue;
            }
            if (current != prepared.container) continue;
            ScheduledTick<Object> peek = current.peek();
            if (peek == null) nextTick.remove(prepared.chunkPos);
            else nextTick.put(prepared.chunkPos, peek.triggerTick());
        }
        return containersToTick;
    }

    private static String describeHead(ScheduledTick<?> h) {
        if (h == null) return "-";
        return h.pos().toShortString() + " type=" + h.type()
                + " trigger=" + h.triggerTick() + " sub=" + h.subTickOrder();
    }

    private static <T> void runSlice(LevelTicksIslandAccess<T> access, LongArrayList dueChunks,
                                     long gameTime, AtomicInteger budget,
                                     BiConsumer<BlockPos, T> ticker) {
        runSlice(access, dueChunks, gameTime, budget, ticker, null);
    }

    /** Ordinary slice: read-only eligibility outside stripes, identity-validated commit + drain
     *  under visibility read lock -> stripes, then handler execution without locks. */
    private static <T> void runSlice(LevelTicksIslandAccess<T> access, LongArrayList dueChunks,
                                     long gameTime, AtomicInteger budget,
                                     BiConsumer<BlockPos, T> ticker,
                                     NewlyTickingChunks stamps) {
        RegionScheduler.throwWorkerFailureIfAny();
        SliceRegistry registry = access.fabrolia$sliceRegistry();
        Long2ObjectMap<LevelChunkTicks<T>> containers = access.fabrolia$allContainers();
        LongPredicate tickCheck = access.fabrolia$tickCheck();
        ArrayList<PreparedChunk<T>> prepared = new ArrayList<>(dueChunks.size());

        // Phase 1 outside stripes to avoid holder<->tickLock inversion.
        for (int i = 0, n = dueChunks.size(); i < n; i++) {
            long chunkPos = dueChunks.getLong(i);
            LevelChunkTicks<T> container = containers.get(chunkPos);
            if (container == null) {
                prepared.add(new PreparedChunk<>(chunkPos, null, null, false));
                continue;
            }
            ScheduledTick<T> peek = container.peek();
            if (peek == null || peek.triggerTick() > gameTime) {
                prepared.add(new PreparedChunk<>(chunkPos, container, peek, false));
            } else {
                boolean exact = tickCheck.test(chunkPos)
                        && (stamps == null || stamps.schedTicksAt(chunkPos, gameTime));
                prepared.add(new PreparedChunk<>(chunkPos, container, peek, exact));
            }
        }

        // Phase 2 revalidates container/head identity under visibility -> stripes.
        SliceExecution<T> execution;
        Lock read = registry.visibility.readLock();
        read.lock();
        try {
            TickStripes stripes = access.fabrolia$tickStripes();
            int[] held = stripes.lockSorted(prepared.size(), i -> prepared.get((int) i).chunkPos);
            try {
                Long2LongMap nextTick = access.fabrolia$nextTickForContainer();
                PriorityQueue<LevelChunkTicks<T>> containersToTick =
                        new PriorityQueue<>(containerOrder());
                try {
                    for (PreparedChunk<T> candidate : prepared) {
                        LevelChunkTicks<T> current = containers.get(candidate.chunkPos);
                        ScheduledTick<T> currentHead = current != null ? current.peek() : null;
                        boolean stable = ScheduledTickIslandAdmission.preparedShapeStable(
                                candidate.container, current, candidate.head, currentHead);
                        if (stable && candidate.admitted && currentHead != null
                                && currentHead.triggerTick() <= gameTime) {
                            nextTick.remove(candidate.chunkPos);
                            containersToTick.add(current);
                        } else if (currentHead == null) {
                            nextTick.remove(candidate.chunkPos);
                        } else {
                            nextTick.put(candidate.chunkPos, currentHead.triggerTick());
                        }
                    }
                    execution = collectSlice(access, containersToTick, gameTime, budget);
                } catch (Throwable thrown) {
                    Throwable failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
                    failure = reindexPreparedAfterFailure(access, prepared, failure);
                    FailStops.<RuntimeException>rethrow(failure);
                    return;
                }
            } finally {
                stripes.unlock(held);
            }
        } finally {
            read.unlock();
        }

        runCollectedSlice(execution, ticker);
        RegionScheduler.throwWorkerFailureIfAny();
    }

    /** Failure cleanup for prepare -> detach -> collect; caller holds stripes for every chunk. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Throwable reindexPreparedAfterFailure(
            LevelTicksIslandAccess<?> access,
            List<? extends PreparedChunk<?>> prepared,
            Throwable primary) {
        Throwable failure = primary;
        try {
            Long2ObjectMap<LevelChunkTicks<Object>> containers =
                    (Long2ObjectMap) access.fabrolia$allContainers();
            Long2LongMap nextTick = access.fabrolia$nextTickForContainer();
            for (int i = 0, n = prepared.size(); i < n; i++) {
                PreparedChunk<?> candidate = prepared.get(i);
                LevelChunkTicks<Object> current = containers.get(candidate.chunkPos);
                ScheduledTick<Object> head = current != null ? current.peek() : null;
                if (head == null) nextTick.remove(candidate.chunkPos);
                else nextTick.put(candidate.chunkPos, head.triggerTick());
            }
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        return failure;
    }

    /** Vanilla collectTicksToRun + leftover re-indexing, with no handlers. */
    private static <T> SliceExecution<T> collectSlice(
            LevelTicksIslandAccess<T> access,
            PriorityQueue<LevelChunkTicks<T>> containersToTick,
            long gameTime, AtomicInteger budget) {
        RegionScheduler.throwWorkerFailureIfAny();
        Long2LongMap nextTick = access.fabrolia$nextTickForContainer();
        SliceRegistry registry = access.fabrolia$sliceRegistry();
        Lock read = registry.visibility.readLock();
        read.lock();

        SliceExecution<T> execution = null;
        LevelChunkTicks<T> top = null;
        Throwable failure = null;
        try {
            // Register before first poll under the same read cut so writers see old state or replica.
            execution = registerSlice(access);
            while (budget.get() > 0 && (top = containersToTick.poll()) != null) {
                // Read comparison bar BEFORE locking top so container monitors are never nested.
                LevelChunkTicks<T> nextBest = containersToTick.peek();
                ScheduledTick<T> bar = nextBest != null ? nextBest.peek() : null;

                ScheduledTick<T> next;
                synchronized (execution.state) {
                synchronized (top) {
                    // Peek-before-poll: Lithium's poll() NPEs or wedges an empty head bucket when
                    // nextTickQueue is null/empty; peek() is null-safe in both vanilla and Lithium.
                    ScheduledTick<T> first = top.peek() != null ? top.poll() : null;
                    if (first == null) continue;
                    execution.toRun.add(first);
                    if (!execution.pending.isEmpty()) execution.pending.add(first);
                    budget.decrementAndGet();

                    while (budget.get() > 0) {
                        ScheduledTick<T> cand = top.peek();
                        if (cand == null || cand.triggerTick() > gameTime
                                || (bar != null && ScheduledTick.INTRA_TICK_DRAIN_ORDER.compare(cand, bar) > 0)) {
                            break;
                        }
                        top.poll();
                        execution.toRun.add(cand);
                        if (!execution.pending.isEmpty()) execution.pending.add(cand);
                        budget.decrementAndGet();
                    }

                    next = top.peek();
                }
                }
                if (next != null) {
                    if (next.triggerTick() <= gameTime && budget.get() > 0) {
                        containersToTick.add(top);
                    } else {
                        nextTick.put(ChunkPos.pack(next.pos()), next.triggerTick());
                    }
                }
                top = null;
            }
            for (LevelChunkTicks<T> leftover : containersToTick) {
                ScheduledTick<T> peek = leftover.peek();
                if (peek != null) {
                    nextTick.put(ChunkPos.pack(peek.pos()), peek.triggerTick());
                }
            }

            RegionScheduler.throwWorkerFailureIfAny();
            synchronized (execution.state) {
                execution.alreadyRun.ensureCapacity(execution.toRun.size());
            }
            return execution;
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            if (execution != null) {
                synchronized (execution.state) {
                    failure = restoreUnenteredCollected(access, execution, failure);
                }
            }
            failure = reindexUnfinishedContainers(access, top, containersToTick, failure);
            if (execution != null) {
                try {
                    retireSlice(execution);
                } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailure(failure, cleanup);
                }
            }
            FailStops.<RuntimeException>rethrow(failure);
            return execution;
        } finally {
            read.unlock();
        }
    }

    private static final class RunOneState {
        boolean ran;
    }

    /** Vanilla runCollectedTicks over one already-published local queue. */
    private static <T> void runCollectedSlice(
            SliceExecution<T> execution, BiConsumer<BlockPos, T> ticker) {
        LevelTicksIslandAccess<T> access = execution.access;
        SliceRegistry registry = execution.registry;
        Throwable failure = null;
        SliceExecution<?> previous = CURRENT_SLICE.get();
        boolean currentInstalled = false;
        try {
            CURRENT_SLICE.set(execution);
            currentInstalled = true;
            RunOneState state = new RunOneState();
            while (runOneCollectedTick(execution, ticker, state)) {
            }
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        } finally {
            if (currentInstalled) CURRENT_SLICE.set(previous);
        }

        // Retirement and failure restoration share one read cut so writers see no gap.
        Lock read = registry.visibility.readLock();
        read.lock();
        try {
            if (failure != null) {
                TickStripes stripes = access.fabrolia$tickStripes();
                int[] held = stripes.lockAll();
                try {
                    synchronized (execution.state) {
                        failure = restoreUnenteredCollected(access, execution, failure);
                    }
                } finally {
                    stripes.unlock(held);
                }
            }
            try {
                retireSlice(execution);
            } catch (Throwable cleanup) {
                failure = RegionScheduler.publishFatalAndSelectWinner(
                        FailStops.mergeFailure(failure, cleanup));
            }
        } finally {
            read.unlock();
        }

        if (failure == null) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable terminalFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(terminalFailure);
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    private static <T> boolean runOneCollectedTick(
            SliceExecution<T> execution,
            BiConsumer<BlockPos, T> ticker,
            RunOneState state) {
        state.ran = false;
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            ScheduledTick<T> tick = pollCollectedTick(execution);
            if (tick == null) return;
            state.ran = true;
            // No shouldTickBlocksAt re-check: vanilla decides eligibility once at collection.
            ticker.accept(tick.pos(), tick.type());
        });
        return state.ran;
    }

    /** Linearized queue -> alreadyRun transition; read lock ends before handler execution so
     *  handlers may call clearArea/copyAreaFrom without read-to-write deadlock. */
    static <T> ScheduledTick<T> pollCollectedTick(SliceExecution<T> execution) {
        SliceRegistry registry = execution.registry;
        Lock read = registry.visibility.readLock();
        read.lock();
        try {
            synchronized (execution.state) {
                ScheduledTick<T> tick = execution.toRun.poll();
                if (tick == null) return null;
                if (!execution.pending.isEmpty()) execution.pending.remove(tick);
                execution.alreadyRun.add(tick);
                return tick;
            }
        } finally {
            read.unlock();
        }
    }

    /** Failure cleanup: restore the exact never-entered suffix. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T> Throwable restoreUnenteredCollected(
            LevelTicksIslandAccess<T> access,
            SliceExecution<T> execution,
            Throwable primary) {
        Throwable failure = primary;
        try {
            LongOpenHashSet affected = new LongOpenHashSet();
            ScheduledTick<T> tick;
            while ((tick = execution.toRun.poll()) != null) {
                if (!execution.pending.isEmpty()) execution.pending.remove(tick);
                long chunkKey = ChunkPos.pack(tick.pos());
                Object raw = access.fabrolia$allContainers().get(chunkKey);
                if (!(raw instanceof LevelChunkTicks<?>)) {
                    failure = FailStops.mergeFailure(failure, new IllegalStateException(
                            "scheduled-tick failure cleanup lost container "
                                    + ChunkPos.getX(chunkKey) + ","
                                    + ChunkPos.getZ(chunkKey)));
                    continue;
                }
                LevelChunkTicks<T> container = (LevelChunkTicks<T>) raw;
                access.fabrolia$tickStripes().requireHeld(chunkKey);
                synchronized (container) {
                    TickDomains.restoreAccepted(container, tick);
                }
                affected.add(chunkKey);
            }
            Long2LongMap nextTick = access.fabrolia$nextTickForContainer();
            var it = affected.iterator();
            while (it.hasNext()) {
                long chunkKey = it.nextLong();
                LevelChunkTicks<T> container =
                        (LevelChunkTicks<T>) access.fabrolia$allContainers().get(chunkKey);
                if (container == null) continue;
                ScheduledTick<T> head;
                synchronized (container) {
                    head = container.peek();
                }
                if (head == null) nextTick.remove(chunkKey);
                else nextTick.put(chunkKey, head.triggerTick());
            }
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        return failure;
    }

    /** Rebuild due-key visibility if collection itself failed mid-container. */
    private static <T> Throwable reindexUnfinishedContainers(
            LevelTicksIslandAccess<T> access,
            LevelChunkTicks<T> active,
            PriorityQueue<LevelChunkTicks<T>> remaining,
            Throwable primary) {
        Throwable failure = primary;
        try {
            IdentityHashMap<LevelChunkTicks<T>, Boolean> seen = new IdentityHashMap<>();
            if (active != null) seen.put(active, Boolean.TRUE);
            for (LevelChunkTicks<T> container : remaining) {
                seen.put(container, Boolean.TRUE);
            }
            Long2LongMap nextTick = access.fabrolia$nextTickForContainer();
            for (LevelChunkTicks<T> container : seen.keySet()) {
                ScheduledTick<T> head;
                synchronized (container) {
                    head = container.peek();
                }
                if (head != null) {
                    long chunkKey = ChunkPos.pack(head.pos());
                    access.fabrolia$tickStripes().requireHeld(chunkKey);
                    nextTick.put(chunkKey, head.triggerTick());
                }
            }
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        return failure;
    }
}
