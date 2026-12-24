package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.entity.EntityNetherPortalInvoker;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Util;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.entity.vehicle.minecart.MinecartTNT;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Nether requests leave their source tick as data, never as a Main teleport task.
 * The full source-unit success receipt makes a cohort executable. Top-level
 * workers try its entire ownership footprint and back out without waiting when
 * any owner or preparation receipt is unavailable. A cohort's first irreversible
 * teleport is entered only after every member has a transition under that cut.
 */
public final class NetherPortalTransfers {
    private static final int WAITING = 0;
    private static final int ENTERED = 1;
    private static final int BODY_DONE = 2;
    private static final int TERMINAL = 3;
    private static final int CANCELLED = 4;
    private static final ConcurrentHashMap<UUID, Transfer> SOURCES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<ServerLevel, Source> FLAT_DOMAINS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<EpochDomain, Source> DOMAINS = new ConcurrentHashMap<>();
    private static final ThreadLocal<IdentityHashMap<Entity, Transfer>> DEPARTURES =
            ThreadLocal.withInitial(IdentityHashMap::new);
    private static final ThreadLocal<Scope> ACTIVE = new ThreadLocal<>();
    private static final ConcurrentHashMap<IslandRegistry.PIsland, Set<Transfer>> PRELUDES = new ConcurrentHashMap<>();
    /**
     * Domain sources whose cohort queue is non-empty, maintained under each
     * source's monitor by {@link NetherSourceCohorts.Activity}. Workers poll only
     * these, never every domain that ever submitted a transfer ({@link #DOMAINS}
     * also holds idle sources of live islands), and leave in O(1) when it is empty.
     */
    private static final Set<Source> QUEUED_SOURCES = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger QUEUED_SOURCE_COUNT = new AtomicInteger();
    /**
     * Minimum spacing between attempts of the same not-yet-executable head. A
     * head waits on island claims, player readiness or Main-side preparation;
     * re-running publishPrelude + tryCohort back-to-back only burned a worker
     * and churned the owners' claims. Bounded extra latency, far below a tick.
     */
    private static final long HEAD_RETRY_NANOS = 100_000L;
    private static final ThreadLocal<Boolean> CLAIMING = new ThreadLocal<>();
    private static volatile MinecraftServer server;
    private static final Logger LOGGER = LoggerFactory.getLogger(NetherPortalTransfers.class);
    /** Spacing of the boundary service while Main holds the next tick ({@link #holdsNextTick}). */
    private static final long HOLD_SERVICE_NANOS = 1_000_000L;
    private static final long HOLD_WARN_NANOS = 5_000_000_000L;
    /**
     * Liveness bound of a hold, on the watchdog's own measure: how far Main is past the time its
     * next tick was due, a backlog from before the hold included. 20 s, or half the configured max
     * tick time when that is lower ({@link #releaseBound}). A head that still needs a tick after it
     * no longer holds: the world runs on, loudly, rather than a hold dependency nobody found yet
     * stopping the server.
     */
    private static final long HOLD_RELEASE_NANOS = 20_000_000_000L;
    static final LongAdder HOLDS = new LongAdder();
    static final LongAdder HOLD_NANOS = new LongAdder();
    static final AtomicLong HOLD_MAX_NANOS = new AtomicLong();
    static final LongAdder HOLD_RELEASES = new LongAdder();
    /** Longest stretch of a hold in which its heads ran no load or POI publication and did not move on. */
    static final AtomicLong HOLD_QUIET_MAX_NANOS = new AtomicLong();
    /** Transfers that waited for a destination island to run the source's tick, and the longest such
     *  wait, from the first refused attempt to the body ({@link #destinationRunsThrough}). */
    static final LongAdder DUE_WAITS = new LongAdder();
    static final AtomicLong DUE_WAIT_MAX_NANOS = new AtomicLong();
    /** Transfers that stopped waiting after a Main tick period ({@code Transfer.dueThrough}). */
    static final LongAdder DUE_WAIT_BOUNDS = new LongAdder();
    // Physical Main only: the hold in progress (0 = none), its service and warning clocks, its
    // release bound and its current quiet stretch.
    private static long holdSince;
    private static long holdServedAt;
    private static long holdWarnAt;
    private static long holdLimitNanos;
    private static String holdQuietKey;
    private static long holdQuietSince;
    private static long holdQuietMax;

    private NetherPortalTransfers() {}

    public static void init(MinecraftServer current) {
        if (server != null && server != current) throw new IllegalStateException("Nether runtime changed without settlement");
        server = current;
    }

    /** Returns true only for synchronous vanilla execution, never for queue acceptance. */
    public static boolean submit(Entity root, NetherPortalBlock portal, BlockPos entry, ServerLevel level) {
        if (SOURCES.containsKey(root.getUUID()) || NetherPortalPlayerAccess.requestForLifecycle(root) != null) return false;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        // Physical Main can pump static MAIN_SYNC work before region workers finish.
        if (!RegionScheduler.isActive()
                && RegionalPlayerEntityTicksV2.isPhysicalServerThread(level.getServer())) {
            root.setPortalCooldown();
            TeleportTransition transition = portal.getPortalDestination(level, root, entry);
            if (transition != null) root.teleportToPortalDestination(level, transition);
            return true;
        }
        EpochDomain domain = runtime == null ? null : sourceDomain(runtime, root);
        Transfer transfer = new Transfer(root, level, domain,
                domain == null || domain.owner == null ? IslandClock.wallTime(level) : domain.unitGameTime);
        transfer.sourceChunks = new long[]{ChunkPos.pack(root.blockPosition())};
        transfer.capturing = true;
        try {
            if (!transfer.captureTree(root)) {
                transfer.cancel(null);
                return false;
            }
            if (transfer.state.get() != WAITING) return false;
            NetherPortalPlayerAccess.Reservation reservation = NetherPortalPlayerAccess.reserve(root, transfer);
            if (reservation == null) {
                transfer.cancel(null);
                return false;
            }
            synchronized (transfer) { transfer.players = reservation; }
            if (transfer.state.get() != WAITING) {
                reservation.cancel(transfer.cancellationFailure);
                return false;
            }
            if (!transfer.captureCustody()) {
                transfer.cancel(null);
                return false;
            }
            NetherPortalPreparation.Request preparation =
                    NetherPortalPreparation.capture(root, portal, entry, level);
            Source source;
            boolean accepted;
            do {
                source = domain == null
                        ? FLAT_DOMAINS.computeIfAbsent(level, key -> new Source(null, key))
                        : DOMAINS.computeIfAbsent(domain, key -> new Source(key, level));
                synchronized (transfer) {
                    accepted = transfer.state.get() == WAITING;
                    if (accepted) {
                        transfer.preparation = preparation;
                        transfer.queuedSource = source;
                        // A source pruned after the lookup takes no more work; use its successor.
                        if (!source.tryStage(transfer)) continue;
                    }
                }
                break;
            } while (true);
            if (!accepted) {
                preparation.close();
                reservation.cancel(transfer.cancellationFailure);
                return false;
            }
            for (Entity entity : transfer.entities) DEPARTURES.get().put(entity, transfer);
            // A spectator can be in the pearl's reservation. Disconnecting that player
            // cancels it BEFORE playerdata is written. Keep the contact on the source,
            // not on the short-lived reservation, including across repeated admissions.
            if (root instanceof ResumingPearl pearl && pearl.fabrolia$netherEntry() == null) {
                pearl.fabrolia$setNetherEntry(preparation.entry, root.getPortalCooldown());
            }
            root.setPortalCooldown();
        } catch (Throwable thrown) {
            Throwable winner = RegionScheduler.publishFatalAndSelectWinner(thrown);
            transfer.cancel(winner);
            FailStops.<RuntimeException>rethrow(winner);
        } finally {
            transfer.finishCapture();
        }
        return false;
    }

    private static EpochDomain sourceDomain(RegionizedServer runtime, Entity root) {
        if (Thread.currentThread() instanceof RegionWorkerThread worker) {
            EpochDomain domain = worker.currentRegion == null ? worker.currentDomain : worker.currentRegion.domain;
            if (domain != null) return domain;
        }
        return runtime.globalDomain;
    }

    public static boolean hasDepartedThisTick(Object entity) {
        Transfer transfer = DEPARTURES.get().get(entity);
        return transfer != null && transfer.state.get() != CANCELLED && transfer.state.get() != TERMINAL;
    }

    public static void completeTickLocalDeparture(Entity entity) {
        // Runs after every entity tick; clear() rewrites the whole table even when empty.
        IdentityHashMap<Entity, Transfer> departures = DEPARTURES.get();
        if (!departures.isEmpty()) departures.clear();
    }

    public static void abortTickLocalTransfers() {
        Throwable failure = RegionScheduler.workerFailureOrNull();
        for (Transfer transfer : Set.copyOf(DEPARTURES.get().values())) transfer.cancel(failure);
        DEPARTURES.get().clear();
    }

    static NetherSourceCohorts.Prepared<?> prepareSeal(EpochDomain domain) {
        Source source = domain == null ? null : DOMAINS.get(domain);
        return source == null ? EMPTY_SOURCE.prepare() : source.queue.prepare();
    }

    static void seal(EpochDomain domain) {
        NetherSourceCohorts.Prepared<?> seal = prepareSeal(domain);
        try {
            RegionScheduler.commitSuccessIfHealthy(seal::commit);
        } catch (Throwable thrown) {
            Throwable failure = seal.cancel(RegionScheduler.publishFatalAndSelectWinner(thrown));
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    static void abortDomain(EpochDomain domain, Throwable failure) {
        Source source = DOMAINS.get(domain);
        if (source != null) source.queue.cancelOpen(failure);
    }

    private static final class Source {
        final EpochDomain domain;
        final ServerLevel level;
        final NetherSourceCohorts<Transfer> queue;
        /** Gate-holder written (since before paced); a racy read only skips or repeats one poll. */
        volatile long pacedSince;
        volatile boolean paced;
        Source(EpochDomain domain, ServerLevel level) {
            this.domain = domain;
            this.level = level;
            this.queue = domain == null
                    ? new NetherSourceCohorts<>(Transfer::cancel)
                    : new NetherSourceCohorts<>(Transfer::cancel, this::queuedChanged);
        }
        /** Guarded by this: a pruned source accepts nothing (see {@link #pruneRetiredDomains}). */
        private boolean pruned;
        synchronized boolean tryStage(Transfer transfer) {
            if (pruned) return false;
            queue.stage(transfer);
            return true;
        }
        /** Main, for a retired island's source: drop it once it holds no work. */
        synchronized void pruneIfIdle() {
            if (!queue.isIdle()) return;
            pruned = true;
            // Inside the monitor: a submit that still resolves this source
            // refuses it in tryStage only until this removal, never spinning.
            DOMAINS.remove(domain, this);
        }
        /** Under this source's monitor: one source's transitions are totally ordered. */
        private void queuedChanged(boolean nonEmpty) {
            if (nonEmpty) {
                if (QUEUED_SOURCES.add(this)) QUEUED_SOURCE_COUNT.incrementAndGet();
            } else {
                forgetQueued(this);
            }
        }
        boolean pacedAt(long now) {
            return paced && now - pacedSince < HEAD_RETRY_NANOS;
        }
    }

    /**
     * Drop the sources of retired islands once they hold no work. Retired
     * islands run no unit, so their domains stage nothing new, but a source
     * kept forever pins its domain and retired island: one entry per island
     * that ever sent a Nether transfer. A submit that resolved a source just
     * before pruning fails {@link Source#tryStage} and re-resolves.
     */
    private static void pruneRetiredDomains() {
        for (Source source : DOMAINS.values()) {
            IslandRegistry.PIsland owner = source.domain.owner;
            if (owner != null && owner.retired) source.pruneIfIdle();
        }
    }

    /** Exactly one remover decrements: CHM key-set removal is atomic. */
    private static void forgetQueued(Source source) {
        if (QUEUED_SOURCES.remove(source)) QUEUED_SOURCE_COUNT.decrementAndGet();
    }

    private static final NetherSourceCohorts<Transfer> EMPTY_SOURCE =
            new NetherSourceCohorts<>(Transfer::cancel);

    /** The idle worker-loop pass: a head that just failed is re-tried after {@link #HEAD_RETRY_NANOS}. */
    static boolean serviceOne() {
        return serviceOne(true);
    }

    /** Only the top-level worker loop calls this; never a region/help pump. */
    private static boolean serviceOne(boolean honorPacing) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)
                || worker.currentRegion != null || worker.currentDomain != null
                || ParallelProcessor.IN_ENTITY_TICK.get()) return false;
        // Idle exit before the pool lifecycle monitor: nothing transported and
        // nothing for serviceClaimFree to move.
        if (QUEUED_SOURCE_COUNT.get() == 0 && !NetherPortalPreparation.hasStaged()) return false;
        RegionWorkerPool causalPool = RegionWorkerPool.currentThreadCausalOwnerOrNull();
        if (causalPool == null || !causalPool.mayServiceDetachedTransfers()) return false;
        NetherPortalPreparation.serviceClaimFree();
        if (QUEUED_SOURCE_COUNT.get() == 0) return false;
        for (Source source : QUEUED_SOURCES) {
            if (honorPacing && source.pacedAt(System.nanoTime())) continue;
            // At most one attempt per source; every other poller backs out on
            // the cohort gate without touching the source monitor.
            NetherSourceCohorts.Cohort<Transfer> cohort = source.queue.tryAcquireHead();
            if (cohort == null) continue;
            boolean executed = false;
            try {
                try {
                    executed = tryCohort(cohort, false);
                    if (executed) {
                        cohort.complete();
                        clearPrelude(cohort.items().getFirst());
                    } else {
                        publishPrelude(cohort.items());
                    }
                } finally {
                    // Pacing belongs to the gate holder: publish it before the gate opens.
                    if (executed) {
                        source.paced = false;
                    } else {
                        source.pacedSince = System.nanoTime();
                        source.paced = true;
                    }
                    cohort.close();
                }
            } catch (Throwable failure) {
                FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
            } finally {
                NetherPortalPreparation.serviceClaimFree();
            }
            if (executed) return true;
        }
        return false;
    }

    /**
     * A unit about to claim its island is exactly when a head whose prelude
     * holds that island can take the claim instead, so this path ignores
     * pacing (a lagging or chained island must not lose its drive to it).
     */
    static void beforeUnitAdmission() {
        serviceOne(false);
    }

    /**
     * Read under unitAdmissionLock; never takes a player or preparation monitor. A destination
     * island the body waits for may run its units up to the tick the body waits for
     * ({@code Transfer.preludeAllowance}); the prelude stops the unit after it, so the arrival
     * lands between the two.
     */
    static boolean blocksAutonomousUnit(IslandRegistry.PIsland owner) {
        if (Boolean.TRUE.equals(CLAIMING.get())) return false;
        Set<Transfer> pending = PRELUDES.get(owner);
        if (pending == null || pending.isEmpty()) return false;
        long next = owner.logicalTick + 1L;
        for (Transfer token : pending) {
            Long through = token.preludeAllowance.get(owner);
            if (through == null || next > through) return true;
        }
        return false;
    }

    private static void publishPrelude(List<Transfer> items) {
        Transfer token = items.getFirst();
        IdentityHashMap<IslandRegistry.PIsland, Boolean> desired = new IdentityHashMap<>();
        IdentityHashMap<IslandRegistry.PIsland, Long> allowance = new IdentityHashMap<>();
        long now = System.nanoTime();
        boolean ready = false;
        for (Transfer transfer : items) {
            if (transfer.state.get() != WAITING) continue;
            if (!transfer.players.ready() || !transfer.preparation.readyToAttempt()) {
                clearPrelude(token);
                return;
            }
            ArrayList<NetherPortalPreparation.ChunkRef> footprint = new ArrayList<>();
            if (!transfer.addFootprint(footprint, false) || !transfer.preparation.readyToAttempt()) {
                clearPrelude(token);
                return;
            }
            // A destination island the transfer waits for must run that unit: its prelude lets it
            // run up to the tick waited for (blocksAutonomousUnit).
            long through = transfer.dueThrough(now);
            ServerLevel destination = transfer.preparation.destination();
            for (NetherPortalPreparation.ChunkRef ref : footprint) {
                RegionizedServer runtime = RegionScheduler.forLevel(ref.level());
                if (runtime == null || !runtime.asyncActive) continue;
                IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(ref.chunkKey());
                if (owner == null || owner.retired) continue;
                desired.put(owner, Boolean.TRUE);
                if (behind(owner, destination, through, false, true)) allowance.merge(owner, through, Math::min);
            }
            ready = true;
        }
        if (!ready) { clearPrelude(token); return; }
        synchronized (PRELUDES) {
            Source registered = token.sourceDomain == null ? FLAT_DOMAINS.get(token.sourceLevel)
                    : DOMAINS.get(token.sourceDomain);
            boolean waiting = false;
            for (Transfer transfer : items) waiting |= transfer.state.get() == WAITING;
            if (registered == null || registered != token.queuedSource || !waiting) {
                clearPrelude(token);
                return;
            }
            List<IslandRegistry.PIsland> publication = List.copyOf(desired.keySet());
            // Before the owners see the token: a reader under an owner's unitAdmissionLock reads it.
            token.preludeAllowance = allowance.isEmpty() ? java.util.Map.of()
                    : java.util.Collections.unmodifiableMap(allowance);
            for (IslandRegistry.PIsland owner : token.preludeOwners) {
                if (desired.containsKey(owner)) continue;
                synchronized (owner.unitAdmissionLock) {
                    Set<Transfer> pending = PRELUDES.get(owner);
                    if (pending != null) {
                        pending.remove(token);
                        if (pending.isEmpty()) PRELUDES.remove(owner, pending);
                    }
                }
            }
            for (IslandRegistry.PIsland owner : publication) {
                synchronized (owner.unitAdmissionLock) {
                    if (!owner.retired) PRELUDES.computeIfAbsent(owner,
                            ignored -> ConcurrentHashMap.newKeySet()).add(token);
                }
            }
            token.preludeOwners = publication;
        }
    }

    private static void clearPrelude(Transfer token) {
        synchronized (PRELUDES) {
            for (IslandRegistry.PIsland owner : token.preludeOwners) {
                synchronized (owner.unitAdmissionLock) {
                    Set<Transfer> pending = PRELUDES.get(owner);
                    if (pending != null) {
                        pending.remove(token);
                        if (pending.isEmpty()) PRELUDES.remove(owner, pending);
                    }
                }
            }
            token.preludeOwners = List.of();
        }
    }

    /**
     * The tick a destination island must have run before a body may add an arrival to it.
     * Vanilla ticks the levels one after another ({@code MinecraftServer#getAllLevels}) and
     * teleports inside the source's tick S: an entity leaving a later level enters an earlier one
     * that has already run S (Nether to Overworld) and first ticks there in S + 1; one leaving an
     * earlier level enters a later one before that level runs S. Under the Main clock an island's
     * tick is the game tick. A body that won the Overworld island's claim before its unit S put a
     * loader cart into that unit: it crossed one tick early (world eater report, 2026-12-18). A
     * player crosses in {@code ServerPlayer.doTick}, which vanilla's connection tick runs after
     * every level ({@code afterLevels}): its destination has run S in both directions.
     *
     * <p>A lower bound: the destination island's unit S + 1 waits under the prelude
     * ({@link #blocksAutonomousUnit}), but its unit S can run before a body from an earlier level, in
     * parallel with the source's unit S, so the arrival then first ticks in S + 1 where vanilla ticks
     * it in S (Overworld to Nether: a minecart crosses in 2 ticks where vanilla takes 1, harness case
     * {@code portal_ow}, a canary).
     *
     * <p>Pure. Capped at Main's tick, the last tick an island can run without Main's next one; Main
     * holds that tick while the cohort is queued ({@link #holdsNextTick}). {@code Long.MIN_VALUE}
     * means no wait: an unknown level or tick, or no published Main tick.
     */
    static long destinationRunsThrough(int destinationOrder, int sourceOrder, long sourceTick, long mainTick,
                                       boolean afterLevels) {
        if (mainTick == Long.MIN_VALUE || destinationOrder < 0 || sourceOrder < 0 || sourceTick < 0L)
            return Long.MIN_VALUE;
        return Math.min(afterLevels || destinationOrder < sourceOrder ? sourceTick : sourceTick - 1L, mainTick);
    }

    /**
     * Whether a copy starts with the fuse that the source had at the portal. Vanilla makes the copy at the beginning
     * of the source's tick {@code S}, here it is made after that tick, when the fuse is one lower. That is what vanilla's
     * copy has after {@code S} if its level ticks after the source's, so it is right for a copy that does not tick in
     * {@code S} any more. It is too low if the copy still does, or if vanilla's copy does not either.
     */
    static boolean keepsFuse(int destinationOrder, int sourceOrder, long destinationTick, long sourceTick) {
        return destinationOrder < sourceOrder || destinationTick < sourceTick;
    }

    /** Index of {@code level} in vanilla's level tick order, -1 if the server does not tick it. */
    static int tickOrder(ServerLevel level) {
        if (level == null || level.getServer() == null) return -1;
        int order = 0;
        for (ServerLevel each : level.getServer().getAllLevels()) {
            if (each == level) return order;
            order++;
        }
        return -1;
    }

    /**
     * Whether {@code owner}, an island of {@code destination}, has not run tick {@code through}
     * yet and catches up on its own. As Main's lead wait ({@code MainClock.awaitsIslands}), a body
     * waits only for an island that keeps Main's pace ({@link MainClock#keepsPace}); a slower one
     * lags as before. Unlike the lead wait, also for an island held for Main's pending rebuild: a
     * held tick runs that rebuild ({@code RegionScheduler.rebuildPendingTopologyWhileHeld}), and its
     * commit pulls the island's retry forward ({@code TemporalControl.Pacer.rebuildCommitted}).
     *
     * <p>Without the claims a rebuild can rewrite the island's cells, which the temporal-session
     * checks of {@code keepsPace} read. With sessions on the level an unclaimed check answers
     * {@code unclaimedAnswer} instead: the check before the claims does not wait (the one under the
     * claims decides), and a prelude lets the island run up to {@code through}. A session added
     * between the {@code temporalSessions} read and those checks still reaches the cells without the
     * claims; that needs a session command and a rebuild's in-place rewrite inside that window (the
     * pacer reads the cells in a far wider one). Closing it needs copy-on-write cells.
     */
    private static boolean behind(IslandRegistry.PIsland owner, ServerLevel destination, long through,
                                  boolean claimed, boolean unclaimedAnswer) {
        if (owner == null || owner.retired || destination == null || owner.domainLevel() != destination
                || owner.logicalTick >= through) return false;
        RegionizedServer runtime = RegionScheduler.forLevel(destination);
        if (!claimed && runtime != null && !runtime.temporalSessions.isEmpty()) return unclaimedAnswer;
        return MainClock.keepsPace(runtime, owner);
    }

    /**
     * Whether a live body must wait for a destination island to run its source's tick
     * ({@link #destinationRunsThrough}): over the footprint's owners before the claims, over
     * the claimed owners under them. Records the wait on every live transfer; after one Main tick
     * period a transfer no longer waits ({@code Transfer.dueThrough}).
     */
    private static boolean awaitsDestinationTick(List<Transfer> live,
            List<NetherPortalPreparation.ChunkRef> footprint, Claims claims) {
        boolean waits = false;
        long now = System.nanoTime();
        for (Transfer transfer : live) {
            long through = transfer.dueThrough(now);
            if (through == Long.MIN_VALUE) continue;
            ServerLevel destination = transfer.preparation.destination();
            if (claims != null) {
                for (IslandRegistry.PIsland owner : claims.owners) waits |= behind(owner, destination, through, true, false);
            } else {
                RegionizedServer runtime = RegionScheduler.forLevel(destination);
                if (runtime == null) continue;
                for (NetherPortalPreparation.ChunkRef ref : footprint) {
                    if (ref.level() != destination) continue;
                    if (behind(runtime.islandOwnerOfChunk(ref.chunkKey()), destination, through, false, false)) {
                        waits = true;
                        break;
                    }
                }
            }
            if (waits) break;
        }
        if (waits) for (Transfer transfer : live) transfer.noteDueWait();
        return waits;
    }

    private static boolean tryCohort(NetherSourceCohorts.Cohort<Transfer> cohort, boolean quiescent) {
        ArrayList<Transfer> live = new ArrayList<>();
        ArrayList<Transfer> prepared = new ArrayList<>();
        ArrayList<Transfer> playerClaims = new ArrayList<>();
        ArrayList<NetherPortalPreparation.ChunkRef> footprint = new ArrayList<>();
        Claims claims = null;
        Throwable failure = null;
        try {
            for (Transfer transfer : cohort.items()) {
                if (!transfer.beginAttempt()) {
                    if (transfer.state.get() == WAITING) return false;
                    continue;
                }
                live.add(transfer);
                if (!transfer.players.ready()) return false;
                if (!transfer.addFootprint(footprint, quiescent)) return false;
            }
            if (live.isEmpty()) return true;
            // resolve() refuses while Main still owes this destination its
            // preparation; deciding that before Claims.tryAcquire spares the
            // owners a claim/pose/restore round-trip per attempt meanwhile.
            if (!quiescent) {
                for (Transfer transfer : live) {
                    if (transfer.preparation.awaitingMain()) return false;
                }
                // Before the claims: a destination island the body waits for must keep its own.
                if (awaitsDestinationTick(live, footprint, null)) return false;
            }
            claims = Claims.tryAcquire(footprint, quiescent);
            if (claims == null) return false;
            // Under the claims the owners' ticks hold still; a rebuilt topology can have handed a
            // destination chunk to another island since the first check.
            if (!quiescent && awaitsDestinationTick(live, footprint, claims)) return false;
            for (Transfer transfer : live) {
                // The previous owner could have unloaded this source while we built the footprint.
                if (transfer.state.get() != WAITING) continue;
                ACTIVE.set(new Scope(transfer, claims));
                try {
                    if (!transfer.validateIndexedSources(claims)) return false;
                    if (!transfer.valid()) { transfer.cancel(null); continue; }
                    transfer.applyPortalPose();
                    prepared.add(transfer);
                    if (!transfer.preparation.resolve()) return false;
                    if (!transfer.prepareArrivals()) return false;
                } finally { ACTIVE.set(null); }
            }
            for (Transfer transfer : prepared) {
                if (transfer.state.get() != WAITING) continue;
                ACTIVE.set(new Scope(transfer, claims));
                try {
                    if (!transfer.players.reserveExecution()) return false;
                    playerClaims.add(transfer);
                } finally { ACTIVE.set(null); }
            }
            // Geometry, every player token, and all owners are ready together.
            // Late fences may refuse this whole body, but never revoke the
            // held authority needed to finish preparation or restore its poses.
            if (!claims.allowsEntry()) return false;
            RegionScheduler.throwWorkerFailureIfAny();
            Claims enteredClaims = claims;
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                for (Transfer transfer : prepared) {
                    if (transfer.state.get() != WAITING) continue;
                    Scope scope = new Scope(transfer, enteredClaims);
                    ACTIVE.set(scope);
                    try { transfer.execute(scope); }
                    finally { ACTIVE.set(null); }
                    transfer.noteExecuted(enteredClaims);
                }
            });
            // Publish data-only tails before releasing claims. A Main consumer
            // may observe the queue now, but its try-all claim attempt backs out.
            for (Transfer transfer : prepared) {
                if (transfer.state.get() == BODY_DONE && !transfer.denied)
                    transfer.players.complete(transfer::release);
            }
            return true;
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            for (Transfer transfer : live) {
                try { transfer.cancel(failure); }
                catch (Throwable cleanup) { failure = FailStops.mergeFailure(failure, cleanup); }
            }
            FailStops.<RuntimeException>rethrow(failure);
            return false;
        } finally {
            ACTIVE.set(null);
            if (claims != null) {
                for (Transfer transfer : prepared) {
                    if (!transfer.bodyEntered && !transfer.resumePoses.isEmpty()) {
                        ACTIVE.set(new Scope(transfer, claims));
                        try { transfer.restoreResumePose(); }
                        catch (Throwable cleanup) { failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup)); }
                        finally { ACTIVE.set(null); }
                    }
                }
            }
            for (Transfer transfer : playerClaims) {
                if (!transfer.bodyEntered) {
                    try { transfer.players.releaseExecution(); }
                    catch (Throwable cleanup) { failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup)); }
                }
            }
            if (claims != null) {
                try { claims.close(); }
                catch (Throwable cleanup) { failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup)); }
            }
            for (Transfer transfer : live) {
                try {
                    if (transfer.denied) transfer.cancel(null);
                    transfer.endAttempt();
                } catch (Throwable cleanup) { failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup)); }
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }
    }

    private static final class Transfer {
        final Entity root;
        final ServerLevel sourceLevel;
        final EpochDomain sourceDomain;
        final long sourceTick;
        /** The root's portal cooldown before this crossing started one. */
        final int sourceCooldown;
        final AtomicInteger state = new AtomicInteger(WAITING);
        final ArrayList<Entity> entities = new ArrayList<>();
        final ArrayList<Entity> custodyEntities = new ArrayList<>();
        final ArrayList<IndexedSource> indexedSources = new ArrayList<>();
        final ArrayList<NetherPortalPlayerAccess.SourceReference> metadataLocations = new ArrayList<>();
        final IdentityHashMap<Entity, Entity> vehicles = new IdentityHashMap<>();
        final IdentityHashMap<Entity, Position> portalPoses = new IdentityHashMap<>();
        // Published arrays are immutable; Main never traverses the capture-owned pose map.
        private volatile long[] sourceChunks = new long[0];
        final IdentityHashMap<Entity, Position> resumePoses = new IdentityHashMap<>();
        final IdentityHashMap<Entity, Boolean> arrivals = new IdentityHashMap<>();
        final IdentityHashMap<Entity, TeleportTransition> destinations = new IdentityHashMap<>();
        List<IslandRegistry.PIsland> preludeOwners = List.of();
        /** The destination islands the body waits for and the tick each may run up to under the
         *  prelude ({@link #blocksAutonomousUnit}); written before the owners see the token. */
        volatile java.util.Map<IslandRegistry.PIsland, Long> preludeAllowance = java.util.Map.of();
        Source queuedSource;
        NetherPortalPreparation.Request preparation;
        NetherPortalPlayerAccess.Reservation players;
        boolean denied;
        boolean bodyEntered;
        // Physical Main only: a released hold (holdsNextTick) no longer waits for this cohort.
        boolean holdReleased;
        // Attempt-owned: when an attempt first waited for a destination island's tick (0 = never),
        // and whether that wait reached its bound.
        long dueWaitSince;
        boolean dueWaitBounded;
        private boolean attempting;
        private boolean capturing;
        // Guarded by this. TERMINAL alone cannot distinguish cancellation from a committed teleport.
        private boolean cancelledBeforeEntry;
        private Throwable cancellationFailure;

        synchronized boolean beginAttempt() {
            if (capturing || state.get() != WAITING) return false;
            if (attempting) throw new IllegalStateException("Nether request acquired by two attempts");
            attempting = true;
            return true;
        }

        void endAttempt() {
            boolean cancelled;
            synchronized (this) {
                attempting = false;
                cancelled = state.get() == CANCELLED;
            }
            if (cancelled) finishCancellation();
        }

        void finishCapture() {
            boolean cancelled;
            synchronized (this) {
                capturing = false;
                cancelled = state.get() == CANCELLED;
            }
            if (cancelled) finishCancellation();
        }

        Transfer(Entity root, ServerLevel sourceLevel, EpochDomain sourceDomain, long sourceTick) {
            this.root = root;
            this.sourceLevel = sourceLevel;
            this.sourceDomain = sourceDomain;
            this.sourceTick = sourceTick;
            this.sourceCooldown = root.getPortalCooldown();
        }

        /** The root's owner, after the cancellation of a crossing whose body did not run. */
        void restoreCooldown() {
            if (!bodyEntered) root.setPortalCooldown(sourceCooldown);
        }

        /**
         * {@link NetherPortalTransfers#destinationRunsThrough} for this body, or {@code Long.MIN_VALUE}
         * when it waits for nothing: no Main clock, a wall-lane source, no destination level, or
         * islands the tick manager drives itself (freeze, step, sprint). A wall-lane source (a vehicle
         * tree lent to Main, a Main fallback tick) has no island tick to order by and is not covered:
         * its arrival can land before the destination island's unit of that tick.
         */
        long destinationRunsThrough() {
            if (!MainClock.ENABLED || sourceDomain == null || sourceDomain.owner == null || preparation == null)
                return Long.MIN_VALUE;
            ServerLevel destination = preparation.destination();
            MinecraftServer current = sourceLevel.getServer();
            if (destination == null || current == null || TemporalControl.manuallyDriven(current)
                    || !current.tickRateManager().runsNormally()) return Long.MIN_VALUE;
            return NetherPortalTransfers.destinationRunsThrough(tickOrder(destination), tickOrder(sourceLevel),
                    sourceTick, MainClock.tick(), root instanceof ServerPlayer);
        }

        /**
         * Attempt-owned: {@link #destinationRunsThrough()} while the body may still wait for it, at
         * most one Main tick period from the first refused attempt (as Main's lead wait). An island
         * that cannot run the tick without Main's next one (an entity-status escalation, a
         * scheduled-tick hold for unloaded entities) would otherwise hold Main until the hold's
         * release; after the bound the body lands as before the wait, one tick early.
         */
        long dueThrough(long now) {
            long through = destinationRunsThrough();
            if (through == Long.MIN_VALUE || dueWaitSince == 0L) return through;
            if (dueWaitBounded) return Long.MIN_VALUE;
            if (now - dueWaitSince < MainClock.period(TemporalControl.globalIslandTargetNanos)) return through;
            dueWaitBounded = true;
            DUE_WAIT_BOUNDS.increment();
            return Long.MIN_VALUE;
        }

        /** Attempt-owned (beginAttempt orders successive attempts): the first refused attempt. */
        void noteDueWait() {
            if (dueWaitSince != 0L) return;
            dueWaitSince = System.nanoTime();
            DUE_WAITS.increment();
        }

        /** After the body, under its claims: the wait it had and, traced, both clocks. */
        void noteExecuted(Claims claims) {
            long waited = dueWaitSince == 0L ? 0L : System.nanoTime() - dueWaitSince;
            if (waited > 0L) DUE_WAIT_MAX_NANOS.accumulateAndGet(waited, Math::max);
            if (!ClockTrace.ENABLED) return;
            ServerLevel destination = preparation.destination();
            long destinationTick = Long.MAX_VALUE;
            for (IslandRegistry.PIsland owner : claims.owners) {
                if (owner.domainLevel() == destination) destinationTick = Math.min(destinationTick, owner.logicalTick);
            }
            ClockTrace.netherBody(sourceLevel, sourceTick, destinationRunsThrough(),
                    destinationTick == Long.MAX_VALUE ? -1L : destinationTick, waited, dueWaitBounded, denied);
        }

        boolean captureTree(Entity entity) {
            if (!captureEntityTree(entity)) return false;
            long[] chunks = new long[entities.size()];
            for (int i = 0; i < chunks.length; i++)
                chunks[i] = ChunkPos.pack(BlockPos.containing(portalPoses.get(entities.get(i)).position));
            sourceChunks = chunks;
            return true;
        }

        private boolean captureEntityTree(Entity entity) {
            if (portalPoses.containsKey(entity)) throw new IllegalStateException("cyclic Nether passenger tree");
            SyncItemPickup.Guard guard = SyncItemPickup.guard(entity);
            // A source owner must never wait for a consumer which may itself
            // be waiting for Main's world fence. An own tick remains reentrant.
            if (guard != null && !guard.tryEnterReservation()) return false;
            try {
                if (state.get() != WAITING || entity.isRemoved()) return false;
                Transfer prior = SOURCES.putIfAbsent(entity.getUUID(), this);
                if (prior != null && prior != this) return false;
                entities.add(entity);
                portalPoses.put(entity, Position.capture(entity));
                vehicles.put(entity, entity.getVehicle());
                ((ParallelProcessor.TickGuard) entity).fabrolia$setPortalPending(true);
            } finally {
                if (guard != null) guard.exitReservation();
            }
            // Never retain the publication scope across passenger traversal.
            for (Entity passenger : entity.getPassengers()) {
                if (!captureEntityTree(passenger)) return false;
            }
            return true;
        }

        boolean captureCustody() {
            for (Entity entity : players.sourceReferences()) {
                if (portalPoses.containsKey(entity)) continue;
                SyncItemPickup.Guard guard = SyncItemPickup.guard(entity);
                if (guard != null && !guard.tryEnterReservation()) return false;
                try {
                    if (state.get() != WAITING || entity.isRemoved()) return false;
                    Transfer prior = SOURCES.putIfAbsent(entity.getUUID(), this);
                    if (prior != null && prior != this) return false;
                    custodyEntities.add(entity);
                    ((ParallelProcessor.TickGuard) entity).fabrolia$setPortalPending(true);
                } finally {
                    if (guard != null) guard.exitReservation();
                }
            }
            return true;
        }


        boolean addFootprint(List<NetherPortalPreparation.ChunkRef> footprint, boolean quiescent) {
            footprint.addAll(preparation.footprint());
            for (Entity entity : entities) {
                footprint.add(new NetherPortalPreparation.ChunkRef(sourceLevel,
                        ChunkPos.pack(BlockPos.containing(portalPoses.get(entity).position))));
            }
            indexedSources.clear();
            List<NetherPortalPlayerAccess.SourceReference> locations =
                    state.get() == BODY_DONE ? metadataLocations : players.sourceLocations();
            for (NetherPortalPlayerAccess.SourceReference reference : locations) {
                Entity entity = reference.entity();
                ServerLevel level = reference.level();
                RegionizedServer runtime = RegionScheduler.forLevel(level);
                long key = ((RegionKeyed) entity).fabrolia$getRegionKey();
                Region region = runtime == null || key == RegionKeyed.NO_REGION
                        ? null : runtime.regionizer().peekByGridKey(key);
                net.minecraft.world.level.entity.EntityInLevelCallback callback = null;
                long residentSection = EntityResidencyAccess.NO_SECTION;
                if (key == RegionKeyed.NO_REGION && runtime != null) {
                    callback = ((com.axalotl.fabrolia.common.mixin.entity.EntityLevelCallbackAccessor) entity)
                            .fabrolia$getLevelCallback();
                    if (callback instanceof EntityResidencyAccess residency) {
                        residentSection = residency.fabrolia$residentSection(entity);
                        if (residentSection != EntityResidencyAccess.NO_SECTION) {
                            long cell = runtime.regionizer().grid.keyFor(
                                    net.minecraft.core.SectionPos.x(residentSection),
                                    net.minecraft.core.SectionPos.z(residentSection));
                            region = runtime.regionizer().peekByGridKey(cell);
                        }
                    }
                }
                BlockPos indexedPosition;
                if (region == null) {
                    // A missing ticking index may still name a live FULL resident.
                    // Only genuinely removed post-body references can be omitted.
                    if (state.get() == BODY_DONE && key == RegionKeyed.NO_REGION && entity.isRemoved()) continue;
                    if (residentSection != EntityResidencyAccess.NO_SECTION) {
                        preparation.requireArrival(level, ChunkPos.pack(
                                net.minecraft.core.SectionPos.x(residentSection),
                                net.minecraft.core.SectionPos.z(residentSection)));
                    }
                    if (!quiescent || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(level.getServer())) return false;
                    indexedPosition = entity.blockPosition();
                } else {
                    if (!runtime.ownsRegion(region)) return false;
                    int shift = runtime.regionizer().grid.shift + 4;
                    indexedPosition = new BlockPos((int) region.gridKey << shift, 0,
                            (int) (region.gridKey >>> 32) << shift);
                }
                footprint.add(new NetherPortalPreparation.ChunkRef(level, ChunkPos.pack(indexedPosition)));
                indexedSources.add(new IndexedSource(reference, key, runtime, region, indexedPosition,
                        callback, residentSection));
            }
            return true;
        }

        boolean validateIndexedSources(Claims claims) {
            for (IndexedSource indexed : indexedSources) {
                Entity entity = indexed.reference.entity();
                ServerLevel level = indexed.reference.level();
                if (((RegionKeyed) entity).fabrolia$getRegionKey() != indexed.key
                        || RegionScheduler.forLevel(level) != indexed.runtime
                        || !claims.owns(level, indexed.position)) return false;
                if (indexed.region != null && (indexed.runtime.regionizer().peekByGridKey(indexed.region.gridKey) != indexed.region
                        || !indexed.runtime.ownsRegion(indexed.region))) return false;
                if (!claims.quiescent && indexed.callback != null
                        && (((com.axalotl.fabrolia.common.mixin.entity.EntityLevelCallbackAccessor) entity)
                                .fabrolia$getLevelCallback() != indexed.callback
                        || !(indexed.callback instanceof EntityResidencyAccess residency)
                        || !residency.fabrolia$isResident(entity, indexed.residentSection))) return false;
                // Only the exact indexed-owner claim permits these live reads.
                if (entity.level() != level || entity.isRemoved()) return false;
                BlockPos live = entity.blockPosition();
                if (!claims.owns(level, live)) {
                    preparation.requireArrival(level, ChunkPos.pack(live));
                    return false;
                }
            }
            return true;
        }

        void captureMetadataLocations() {
            metadataLocations.clear();
            IdentityHashMap<Entity, Boolean> captured = new IdentityHashMap<>();
            for (Entity entity : players.sourceReferences()) {
                if (!entity.isRemoved() && captured.put(entity, Boolean.TRUE) == null)
                    metadataLocations.add(new NetherPortalPlayerAccess.SourceReference(entity, (ServerLevel) entity.level()));
            }
            for (Entity entity : arrivals.keySet()) {
                if (!entity.isRemoved() && captured.put(entity, Boolean.TRUE) == null)
                    metadataLocations.add(new NetherPortalPlayerAccess.SourceReference(entity, (ServerLevel) entity.level()));
            }
        }

        boolean prepareArrivals() {
            destinations.clear();
            TeleportTransition transition = preparation.transition();
            if (transition == null) return true;
            boolean ready = prepareArrival(root, transition);
            for (ServerPlayer player : players.references()) {
                if (players.isTeleportCandidate(player) && !destinations.containsKey(player))
                    ready &= prepareArrival(player, transition);
            }
            return ready && preparation.readyToAttempt();
        }

        private boolean prepareArrival(Entity entity, TeleportTransition transition) {
            destinations.put(entity, transition);
            Vec3 target = PositionMoveRotation.calculateAbsolute(PositionMoveRotation.of(entity),
                    PositionMoveRotation.of(transition), transition.relatives()).position();
            ServerLevel destination = transition.newLevel();
            preparation.requireArrival(destination, ChunkPos.pack(BlockPos.containing(target)));
            var box = entity.getBoundingBox().move(target.subtract(entity.position()));
            if (entity instanceof ItemEntity) box = box.inflate(0.5);
            int minX = net.minecraft.util.Mth.floor(box.minX) >> 4;
            int maxX = net.minecraft.util.Mth.floor(box.maxX) >> 4;
            int minZ = net.minecraft.util.Mth.floor(box.minZ) >> 4;
            int maxZ = net.minecraft.util.Mth.floor(box.maxZ) >> 4;
            boolean ready = true;
            for (int z = minZ; z <= maxZ; z++) for (int x = minX; x <= maxX; x++) {
                BlockPos pos = new BlockPos(x << 4, 0, z << 4);
                if (!owns(destination, pos)) {
                    preparation.requireArrival(destination, ChunkPos.pack(x, z));
                    ready = false;
                }
            }
            if (!(entity instanceof ServerPlayer)) {
                for (Entity passenger : entity.getPassengers()) {
                    ready &= prepareArrival(passenger,
                            ((EntityNetherPortalInvoker) entity).fabrolia$passengerTransition(transition, passenger));
                }
            }
            return ready;
        }

        boolean valid() {
            if (state.get() != WAITING) return false;
            for (Entity entity : entities) {
                if (entity.getRemovalReason() != null || entity.level() != sourceLevel) {
                    if (entity instanceof ServerPlayer) return false;
                    throw new IllegalStateException("accepted Nether source lost: " + entity.getUUID());
                }
                if (entity.getVehicle() != vehicles.get(entity)) {
                    throw new IllegalStateException("accepted Nether ride topology changed: " + entity.getUUID());
                }
                if (SOURCES.get(entity.getUUID()) != this)
                    throw new IllegalStateException("Nether reservation lost exact identity");
            }
            return state.get() == WAITING;
        }

        void applyPortalPose() {
            for (Entity entity : entities) {
                resumePoses.put(entity, Position.capture(entity));
                portalPoses.get(entity).apply(entity);
            }
        }

        void restoreResumePose() {
            for (Entity entity : entities) {
                Position resume = resumePoses.get(entity);
                if (resume != null && entity.getRemovalReason() == null) resume.apply(entity);
            }
            resumePoses.clear();
        }

        void execute(Scope scope) {
            TeleportTransition transition = preparation.transition();
            // Both a final vanilla denial and an actual teleport consume the contact.
            if (root instanceof ResumingPearl pearl) pearl.fabrolia$setNetherEntry(null, 0);
            // Exactly 26.3 Entity#teleportToPortalDestination, split in two: the
            // denial is decided before body admission (custody state), and the
            // body needs teleport's result entity.
            if (transition == null || !sourceLevel.isAllowedToEnterPortal(transition.newLevel())
                    || sourceLevel.dimension() != transition.newLevel().dimension()
                    && !root.canTeleport(sourceLevel, transition.newLevel())) {
                restoreResumePose();
                denied = true;
                state.set(BODY_DONE);
                return;
            }
            long[] previousSource = CrossDimArrivals.CARRIED_SOURCE.get();
            CrossDimArrivals.CARRIED_SOURCE.set(new long[]{sourceTick, CrossDimArrivals.domainKeyOf(sourceDomain)});
            try (NetherPortalPlayerAccess.Scope ignored = players.enter()) {
                synchronized (this) {
                    if (state.get() != WAITING)
                        throw new IllegalStateException("Nether execution custody was cancelled after player admission");
                    state.set(ENTERED);
                    bodyEntered = true;
                }
                keepFuses(transition);
                if (root instanceof ServerPlayer player) {
                    // In vanilla the player's own tick teleports: another mod's exception costs this
                    // player the connection, not the server.
                    AsyncIslandPlayerTicks.runUnderConnectionLoop(player.connection, () -> player.teleport(transition));
                } else {
                    root.teleport(transition);
                }
                root.portalProcess = null;
                captureMetadataLocations();
            } finally {
                if (previousSource == null) CrossDimArrivals.CARRIED_SOURCE.remove();
                else CrossDimArrivals.CARRIED_SOURCE.set(previousSource);
            }
            state.set(BODY_DONE);
        }

        private void keepFuses(TeleportTransition transition) {
            ServerLevel destination = transition.newLevel();
            RegionizedServer runtime = RegionScheduler.forLevel(destination);
            IslandRegistry.PIsland owner = runtime == null ? null
                    : runtime.islandOwnerOfChunk(ChunkPos.pack(BlockPos.containing(transition.position())));
            long destinationTick = owner == null ? Long.MAX_VALUE : owner.logicalTick;
            if (!keepsFuse(tickOrder(destination), tickOrder(sourceLevel), destinationTick, sourceTick)) return;
            for (Entity entity : entities) portalPoses.get(entity).restoreFuse(entity);
        }

        /** True only for a healthy pre-entry cancellation, not necessarily a completed release. */
        boolean cancel(Throwable failure) {
            synchronized (this) {
                int previous = state.get();
                if (previous == CANCELLED || previous == TERMINAL) return cancelledBeforeEntry;
                if (failure != null) failure = RegionScheduler.publishFatalAndSelectWinner(failure);
                if (failure == null && (previous == ENTERED || previous == BODY_DONE && !denied))
                    throw new IllegalStateException("lifecycle cancelled an entered Nether body");
                cancellationFailure = failure;
                // Capture can still publish passengers. An attempt, in contrast, must acquire
                // the source claim and recheck WAITING before it can touch the live source.
                cancelledBeforeEntry = failure == null && !capturing;
                state.set(CANCELLED);
                if (capturing || attempting) return cancelledBeforeEntry;
            }
            finishCancellation();
            return cancelledBeforeEntry;
        }

        private void finishCancellation() {
            Throwable primary = cancellationFailure;
            // Retire the world reservation first, while the listener exclusion
            // still prevents a competing player body. Cancellation may dispatch
            // a real disconnect synchronously on Main.
            try { release(); }
            catch (Throwable cleanup) { primary = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(primary, cleanup)); }
            try { if (players != null) players.cancel(primary); }
            catch (Throwable cleanup) { primary = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(primary, cleanup)); }
            if (primary != null && primary != cancellationFailure) FailStops.<RuntimeException>rethrow(primary);
        }

        void release() {
            synchronized (this) {
                if (state.getAndSet(TERMINAL) == TERMINAL) return;
            }
            Throwable failure = null;
            for (Entity entity : entities) {
                try {
                    releaseSource(entity);
                } catch (Throwable cleanup) { failure = FailStops.mergeFailure(failure, cleanup); }
            }
            for (Entity entity : custodyEntities) {
                try {
                    releaseSource(entity);
                } catch (Throwable cleanup) { failure = FailStops.mergeFailure(failure, cleanup); }
            }
            if (entities.isEmpty()) SOURCES.remove(root.getUUID(), this);
            try { if (preparation != null) preparation.close(); }
            catch (Throwable cleanup) { failure = FailStops.mergeFailure(failure, cleanup); }
            if (failure != null) FailStops.<RuntimeException>rethrow(
                    RegionScheduler.publishFatalAndSelectWinner(failure));
        }

        private void releaseSource(Entity entity) {
            SyncItemPickup.Guard guard = SyncItemPickup.guard(entity);
            // Pending stays published while waiting, so every native entrant
            // rechecks and leaves without work. Lock order here is claims ->
            // Reservation monitor -> guard (inline finish and the Main tail both
            // release under the reservation monitor); guard holders never take
            // a reservation monitor or an island claim, only the leaf CAMERAS.
            if (guard != null) guard.enterActivity();
            try {
                // Do not let the next reservation publish its flag before this one clears it.
                if (SOURCES.get(entity.getUUID()) == this) {
                    ((ParallelProcessor.TickGuard) entity).fabrolia$setPortalPending(false);
                    SOURCES.remove(entity.getUUID(), this);
                }
            } finally {
                if (guard != null) guard.exitActivity();
            }
        }
    }

    private record IndexedSource(NetherPortalPlayerAccess.SourceReference reference, long key,
                                 RegionizedServer runtime, Region region, BlockPos position,
                                 net.minecraft.world.level.entity.EntityInLevelCallback callback,
                                 long residentSection) {}

    private record Position(Vec3 position, Vec3 motion, float yaw, float pitch, Pose pose, int fuse) {
        static Position capture(Entity entity) {
            return new Position(entity.position(), entity.getDeltaMovement(), entity.getYRot(), entity.getXRot(), entity.getPose(),
                    entity instanceof PrimedTnt tnt ? tnt.getFuse() : entity instanceof MinecartTNT cart ? cart.getFuse() : 0);
        }
        /** Only what the entity's own tick has counted down since; somebody can have set another fuse. */
        void restoreFuse(Entity entity) {
            if (entity instanceof PrimedTnt tnt && tnt.getFuse() == fuse - 1) tnt.setFuse(fuse);
            if (entity instanceof MinecartTNT cart && fuse > 0 && cart.fuse == fuse - 1) cart.fuse = fuse;
        }
        void apply(Entity entity) {
            entity.setPose(pose);
            entity.setPos(position.x, position.y, position.z);
            entity.setDeltaMovement(motion);
            entity.setYRot(yaw);
            entity.setXRot(pitch);
        }
    }

    private static final class Scope {
        final Transfer transfer;
        final Claims claims;
        Scope(Transfer transfer, Claims claims) { this.transfer = transfer; this.claims = claims; }
        boolean references(Entity entity) {
            if (transfer.portalPoses.containsKey(entity) || transfer.arrivals.containsKey(entity)) return true;
            for (Entity source : transfer.players.sourceReferences()) if (source == entity) return true;
            return false;
        }
    }

    private static final class Claims implements AutoCloseable {
        final ArrayList<IslandRegistry.PIsland> owners = new ArrayList<>();
        final ArrayList<IslandRegistry.PIsland> acquired = new ArrayList<>();
        final boolean quiescent;
        private Claims(boolean quiescent) {
            this.quiescent = quiescent;
        }
        static Claims tryAcquire(List<NetherPortalPreparation.ChunkRef> footprint, boolean quiescent) {
            Claims claims = new Claims(quiescent);
            if (quiescent) return claims;
            IdentityHashMap<IslandRegistry.PIsland, Boolean> unique = new IdentityHashMap<>();
            for (NetherPortalPreparation.ChunkRef chunk : footprint) {
                RegionizedServer runtime = RegionScheduler.forLevel(chunk.level());
                if (runtime == null || !RegionScheduler.ownsRuntimeGeneration(runtime)) return null;
                IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(chunk.chunkKey());
                if (owner == null || owner.retired) return null;
                if (!allowsEntry(runtime, owner)) return null;
                unique.put(owner, Boolean.TRUE);
            }
            ArrayList<IslandRegistry.PIsland> ordered = new ArrayList<>(unique.keySet());
            ordered.sort(Comparator.comparing((IslandRegistry.PIsland owner) -> owner.domainLevel().dimension().identifier().toString())
                    .thenComparingLong(owner -> owner.id).thenComparingLong(owner -> owner.gen));
            claims.owners.ensureCapacity(ordered.size());
            claims.acquired.ensureCapacity(ordered.size());
            Boolean previousClaiming = CLAIMING.get();
            CLAIMING.set(true);
            try {
                for (IslandRegistry.PIsland owner : ordered) {
                    RegionizedServer runtime = RegionScheduler.forLevel(owner.domainLevel());
                    if (mainOwns(runtime, owner)) {
                        claims.owners.add(owner);
                        continue;
                    }
                    synchronized (owner.unitAdmissionLock) {
                        if (owner.retired || owner.globalSprintFenced
                                || !owner.tryClaimAutonomousWork()) {
                            claims.close();
                            return null;
                        }
                        claims.owners.add(owner);
                        claims.acquired.add(owner);
                        owner.noteClaim("nether-transfer");
                    }
                }
                for (NetherPortalPreparation.ChunkRef chunk : footprint) {
                    if (!claims.admits(chunk.level(), BlockPos.containing(
                            ChunkPos.unpack(chunk.chunkKey()).getMinBlockX(), 0,
                            ChunkPos.unpack(chunk.chunkKey()).getMinBlockZ()))) {
                        claims.close();
                        return null;
                    }
                }
                if (!claims.allowsEntry()) {
                    claims.close();
                    return null;
                }
                return claims;
            } catch (Throwable thrown) {
                Throwable failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
                try { claims.close(); } catch (Throwable cleanup) { failure = FailStops.mergeFailure(failure, cleanup); }
                FailStops.<RuntimeException>rethrow(failure);
                return null;
            }
            finally {
                if (previousClaiming == null) CLAIMING.remove();
                else CLAIMING.set(previousClaiming);
            }
        }
        boolean allowsEntry() {
            if (quiescent) return true;
            for (IslandRegistry.PIsland owner : owners) {
                if (!allowsEntry(RegionScheduler.forLevel(owner.domainLevel()), owner)) return false;
            }
            return true;
        }
        private static boolean allowsEntry(RegionizedServer runtime, IslandRegistry.PIsland owner) {
            return mainOwns(runtime, owner) || runtime != null && runtime.asyncActive
                    && !runtime.mainClaimsFenceActive() && !runtime.globalSprintAdmissionFenced
                    && !owner.globalSprintFenced;
        }
        /**
         * Admission-only belt, checked once while acquiring: no region of the
         * footprint shows a claim, done seal or open claim transaction right now.
         * These are TRANSIENT signals other threads raise without this island's
         * claim (Main's heal takes DONE_SEAL blindly on unsealed halo/member
         * regions; a refused stale ready claimant CASes currentWorker and opens
         * a claim transaction before backing out), so they may only refuse entry,
         * never revoke authority already held (2026-10-04 production crash:
         * "Nether player entry lacks exact transfer authority").
         */
        boolean admits(ServerLevel level, BlockPos pos) {
            if (!owns(level, pos)) return false;
            RegionizedServer runtime = RegionScheduler.forLevel(level);
            Region region = runtime.regionizer().peekRegionForChunk(ChunkPos.pack(pos));
            return region == null || !region.hasClaimOrDoneSeal()
                    && region.activeClaimTransactions() == 0;
        }
        /**
         * Exact authority for the attempt and its body: only state that cannot
         * change while this thread holds the owners' island claims. No island
         * region body can start between units (ColorGate's unit window is
         * checked before and after every region claim CAS), and claim-rebase
         * closure needs all-island quiesce, which these held claims exclude
         * (gap adoption only touches dead owners, which fail above).
         */
        boolean owns(ServerLevel level, BlockPos pos) {
            if (quiescent) return RegionalPlayerEntityTicksV2.isPhysicalServerThread(level.getServer());
            RegionizedServer runtime = RegionScheduler.forLevel(level);
            if (runtime == null || !RegionScheduler.ownsRuntimeGeneration(runtime)) return false;
            IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(ChunkPos.pack(pos));
            if (owner == null || owner.retired || !owners.contains(owner)
                    || !owner.unitClaim.get() || owner.claimHolder != Thread.currentThread()) return false;
            Region region = runtime.regionizer().peekRegionForChunk(ChunkPos.pack(pos));
            return region == null || !region.claimRebaseClosed();
        }
        private static boolean mainOwns(RegionizedServer runtime, IslandRegistry.PIsland owner) {
            return runtime != null && owner != null
                    && RegionalPlayerEntityTicksV2.isPhysicalServerThread(runtime.level.getServer())
                    && (runtime.currentThreadHoldsAllClaims() || IslandCommands.mainHolds(owner));
        }
        @Override public void close() {
            Throwable failure = null;
            for (int i = acquired.size() - 1; i >= 0; i--) {
                IslandRegistry.PIsland owner = acquired.get(i);
                try { owner.clearClaim(); }
                catch (Throwable cleanup) { failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup)); }
                try { owner.unitClaim.set(false); }
                catch (Throwable cleanup) { failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup)); }
            }
            owners.clear();
            acquired.clear();
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }
    }

    public static Object currentTransfer() { Scope scope = ACTIVE.get(); return scope == null ? null : scope.transfer; }
    public static long gameTimeFor(ServerLevel level) {
        // Every getGameTime() lands here: test the thread type before the
        // thread-local lookup, which only a worker inside a transfer needs.
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) return Long.MIN_VALUE;
        Scope scope = ACTIVE.get();
        if (scope == null) return Long.MIN_VALUE;
        Transfer transfer = scope.transfer;
        BlockPos position;
        if (level == transfer.sourceLevel) {
            position = BlockPos.containing(transfer.portalPoses.get(transfer.root).position);
        } else {
            TeleportTransition transition = transfer.preparation.transition();
            if (transition == null || transition.newLevel() != level) return Long.MIN_VALUE;
            position = BlockPos.containing(transition.position());
        }
        if (!scope.claims.owns(level, position)) return Long.MIN_VALUE;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        IslandRegistry.PIsland owner = runtime == null ? null
                : runtime.islandOwnerOfChunk(ChunkPos.pack(position));
        return owner == null ? Long.MIN_VALUE : owner.logicalTick;
    }
    public static boolean owns(ServerLevel level, BlockPos pos) {
        Scope scope = ACTIVE.get();
        return scope != null && scope.claims.owns(level, pos);
    }
    public static boolean owns(Entity entity) {
        Scope scope = ACTIVE.get();
        return scope != null && entity != null && scope.references(entity)
                && entity.level() instanceof ServerLevel level && scope.claims.owns(level, entity.blockPosition());
    }
    public static boolean isResolvingSource(Object entity) {
        return entity instanceof Entity source && owns(source);
    }
    public static boolean isSourceMutationBlocked(Object entity) {
        boolean pending = entity instanceof SyncItemPickup.PortalReservation reservation
                && reservation.fabrolia$isPortalPending();
        if (entity instanceof Entity source) {
            // Preparatory player custody cannot revoke the native consumer
            // that already owns the consumption guard. Other lifecycle callers
            // retain the full captured-custody protection.
            if (!SyncItemPickup.holdsUnreservedConsumption(source)) {
                Object captured = NetherPortalPlayerAccess.requestForLifecycle(source);
                pending |= captured instanceof Transfer transfer && transfer.state.get() != TERMINAL;
            }
            return pending && !owns(source) && !AsyncIslandPlayerTicks.ownsPendingNetherTurn(source);
        }
        return pending && !((SyncItemPickup.PortalReservation) entity).fabrolia$isPortalResolutionOwner();
    }

    /** Called at the actual destination add seam, not by arbitrary unpublished entities. */
    public static boolean admitArrival(ServerLevel level, Entity entity) {
        Scope scope = ACTIVE.get();
        if (scope == null) return false;
        if (!scope.claims.owns(level, entity.blockPosition()))
            throw new IllegalStateException("Nether arrival escaped its prepared ownership footprint");
        boolean expected = false;
        for (Entity source : scope.transfer.entities) {
            if (source.getUUID().equals(entity.getUUID())) { expected = true; break; }
        }
        if (!expected) for (ServerPlayer player : scope.transfer.players.references()) {
            if (player == entity && scope.transfer.players.isTeleportCandidate(player)) { expected = true; break; }
        }
        if (!expected) throw new IllegalStateException("Nether add introduced an uncaptured entity identity");
        scope.transfer.arrivals.put(entity, Boolean.TRUE);
        NetherPortalPlayerAccess.captureArrivalMetadata(entity);
        return true;
    }

    private static final String PEARL_ENTRY = "fabrolia:pending_nether_entry";

    /** Owned by the exact projectile: accessed before publication, under its claims or the logout fence. */
    public interface ResumingPearl {
        BlockPos fabrolia$netherEntry();
        int fabrolia$sourceCooldown();
        void fabrolia$setNetherEntry(BlockPos entry, int sourceCooldown);
    }

    /** Only for playerdata at logout. A destination clone must not inherit an unfinished crossing. */
    public static void savePearlDeparture(ThrownEnderpearl pearl, ValueOutput output) {
        ResumingPearl source = (ResumingPearl) pearl;
        BlockPos entry = source.fabrolia$netherEntry();
        if (entry != null) {
            output.putInt("PortalCooldown", source.fabrolia$sourceCooldown());
            output.store(PEARL_ENTRY, BlockPos.CODEC, entry);
        }
    }

    public static void restorePearlDeparture(Entity candidate, ValueInput input) {
        if (!(candidate instanceof ThrownEnderpearl pearl)) return;
        BlockPos entry = input.read(PEARL_ENTRY, BlockPos.CODEC).orElse(null);
        // loadEntityRecursive uses the same processor for the root and its passengers.
        if (entry != null && pearl.getUUID().equals(input.read("UUID", UUIDUtil.CODEC).orElse(null))) {
            ((ResumingPearl) pearl).fabrolia$setNetherEntry(entry, pearl.getPortalCooldown());
        }
    }

    private static Transfer lifecycleSource(Entity entity) {
        if (entity == null) return null;
        Transfer transfer;
        if (NetherPortalPlayerAccess.requestForLifecycle(entity) instanceof Transfer captured) {
            transfer = captured;
        } else {
            transfer = SOURCES.get(entity.getUUID());
            // The destination clone keeps the UUID, not the source incarnation's lifecycle lease.
            // The root can precede identity capture; captured passengers carry the pending flag.
            if (transfer != null && transfer.root != entity
                    && !(entity instanceof ParallelProcessor.TickGuard guard && guard.fabrolia$isPortalPending())) return null;
        }
        return transfer != null && currentTransfer() != transfer ? transfer : null;
    }

    /** What waits stays in the portal, and tries again in its next tick there. */
    public static void cancelForLifecycle(Entity entity) {
        cancelWaiting(entity, false);
    }

    /** {@code entity} goes elsewhere or dies. In vanilla it has crossed before, so it keeps the cooldown of that. */
    public static void cancelForTeleport(Entity entity) {
        cancelWaiting(entity, true);
    }

    private static void cancelWaiting(Entity entity, boolean leaves) {
        Transfer transfer = lifecycleSource(entity);
        if (transfer == null || transfer.state.get() == TERMINAL || transfer.state.get() == CANCELLED) return;
        requireLifecycleOwnership(entity);
        transfer.cancel(null);
        // A player's own crossing: the change is mostly a teleport of the player.
        if (!(transfer.root instanceof ServerPlayer) && !(leaves && transfer.root == entity)) {
            transfer.restoreCooldown();
        }
    }

    /**
     * The cooldown to save for {@code entity}, which waits in a portal. The one it has begins with the crossing, and
     * vanilla renews it for as long as the entity touches the portal: saved here, an item, a cart or a mob at rest
     * in the portal would never cross after a restart.
     */
    public static int cooldownBeforeCrossing(Entity entity, int cooldown) {
        Transfer transfer = SOURCES.get(entity.getUUID());
        return transfer != null && transfer.root == entity && !transfer.bodyEntered ? transfer.sourceCooldown : cooldown;
    }

    /**
     * Only the source owner may unload after cancellation. A speculative worker can still
     * hold the reservation until endAttempt; waiting for it here could stall its own claims.
     */
    public static boolean cancelForUnload(Entity entity) {
        Transfer transfer = lifecycleSource(entity);
        if (transfer == null) return false;
        requireLifecycleOwnership(entity);
        return transfer.cancel(null);
    }

    private static void requireLifecycleOwnership(Entity entity) {
        // A consumer which won the source guard may finish its native
        // discard, including cancellation of preparatory player custody.
        // MAIN_SYNC consumers need no spatial claim for that exact identity.
        if (!SyncItemPickup.holdsUnreservedConsumption(entity)
                && (!(entity.level() instanceof ServerLevel level)
                || !RegionScheduler.ownsCurrentContext(level, entity.blockPosition())
                && !AsyncIslandPlayerTicks.ownsPendingNetherTurn(entity)
                && !(RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                && !RegionScheduler.isActive())))
            throw new IllegalStateException("Nether lifecycle cancellation lacks source ownership");
    }

    public static boolean tryRunPlayerMetadata(Object identity, Runnable body) {
        if (!(identity instanceof Transfer transfer)
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server))
            throw new IllegalStateException("Nether metadata lost its exact Main request");
        if (transfer.state.get() != BODY_DONE) throw new IllegalStateException("Nether metadata preceded body completion");
        ArrayList<NetherPortalPreparation.ChunkRef> footprint = new ArrayList<>();
        boolean quiescent = !RegionScheduler.isActive() || RegionScheduler.ownsExactExecutionTurn();
        if (!transfer.addFootprint(footprint, quiescent)) return false;
        Claims claims = Claims.tryAcquire(footprint, quiescent);
        if (claims == null) return false;
        try {
            if (!transfer.validateIndexedSources(claims)) return false;
            if (!claims.allowsEntry()) return false;
            ACTIVE.set(new Scope(transfer, claims));
            RegionScheduler.runSuccessBodyIfHealthy(body);
            return true;
        } finally {
            ACTIVE.set(null);
            claims.close();
        }
    }

    /**
     * Vanilla resolves a portal inside the entity's tick: a slow destination stalls the server, and
     * no game tick passes before the entity has crossed. Here a request leaves its source tick as
     * data, so an accepted cohort still queued when Main is about to start its next tick is unfinished
     * work of a tick Main has already run. Main starts no further tick while one is queued. Meanwhile
     * it serves the post-tick boundary (preparation turns, routed bodies of parked coordinators, ...)
     * and runs a pending topology rebuild, which adopts a freshly loaded destination into an island;
     * vanilla's managed wait runs the server tasks (portal POI publications) and chunk tasks a
     * preparation waits for. Without the hold the world ran on while a loader cart waited behind an
     * unrelated slow destination of its island, and the loader's PORTAL tickets ran out (world eater
     * report, 2026-12-18).
     *
     * <p>Deviations, each bounded:
     * <ul>
     *   <li>A head whose player still waits for its own turn on Main does not hold: that turn needs
     *       Main's next tick.</li>
     *   <li>Main checks once the islands that keep its pace finished its tick
     *       ({@code MainClock.awaitsIslands}). It waits for them only in a catch-up, at most until
     *       {@code MainClock.leadBound}: a cohort sealed by a unit that ends later is seen at the next
     *       check, so Main can start one more tick first.</li>
     *   <li>The hold stops Main only. An island behind Main's tick (one that does not keep Main's
     *       pace, {@code MainClock.keepsPace}, or one Main stopped waiting for at the bound) runs its
     *       late units meanwhile
     *       ({@code MainClock} stops an island at Main's tick), while the carts queued behind the
     *       head wait: they lose at most the source island's lag behind Main at the check, plus one
     *       tick. Without {@code MainClock} ({@code -Dfabrolia.islandClock.main=false}) islands do
     *       not stop at Main's tick at all.</li>
     *   <li>A hold ends with an error at its liveness bound ({@link #HOLD_RELEASE_NANOS}); its heads
     *       then continue across ticks.</li>
     * </ul>
     *
     * <p>Physical Main only, from vanilla's wait for the next tick
     * ({@code MinecraftServerMixin.fabrolia$markExactTopLevelManagedBlock}), never inside a task.
     */
    public static boolean holdsNextTick(MinecraftServer current) {
        if (server != current || !current.isRunning() || !hasWaitingHead()) {
            endHold();
            return false;
        }
        long now = System.nanoTime();
        if (holdSince == 0L) {
            holdSince = now;
            holdServedAt = now - HOLD_SERVICE_NANOS;
            holdWarnAt = now + HOLD_WARN_NANOS;
            holdLimitNanos = releaseBound(current);
            holdQuietKey = null;
            holdQuietSince = now;
            holdQuietMax = 0L;
            HOLDS.increment();
        }
        if (now - holdServedAt >= HOLD_SERVICE_NANOS) {
            RegionScheduler.repeatPostTickBoundary(current);
            if (!hasWaitingHead()) {
                endHold();
                return false;
            }
            RegionScheduler.rebuildPendingTopologyWhileHeld(current);
            // Spaced from the end of a pass: a long pass is not followed by the next at once.
            now = System.nanoTime();
            holdServedAt = now;
            trackQuiet(now);
        }
        // The watchdog's measure (ServerWatchdog): how far Main is past the time its next tick was due.
        long overdue = Util.getNanos() - current.getNextTickTime();
        if (overdue >= holdLimitNanos) {
            LOGGER.error("[nether] Main released its next tick {} ms after it was due ({} ms held): the queued "
                    + "portal transfers did not finish in that time and now continue across ticks. "
                    + "Please report this with the log: {}",
                    overdue / 1_000_000L, (now - holdSince) / 1_000_000L, holdForensics());
            releaseHeldHeads();
            HOLD_RELEASES.increment();
            endHold();
            return false;
        }
        if (now - holdWarnAt >= 0L) {
            holdWarnAt = now + HOLD_WARN_NANOS;
            LOGGER.warn("[nether] Main has held the next tick for {} ms for queued portal transfers "
                    + "(quiet for {} ms): {}", (now - holdSince) / 1_000_000L,
                    holdQuietKey == null ? 0L : (now - holdQuietSince) / 1_000_000L, holdForensics());
        }
        return true;
    }

    /** Physical Main: whether Main holds its next tick right now ({@link #holdsNextTick}). */
    public static boolean holdingNextTick() {
        return holdSince != 0L;
    }

    /** {@link #HOLD_RELEASE_NANOS}, or half a dedicated server's max tick time when that is lower. */
    private static long releaseBound(MinecraftServer current) {
        if (current instanceof DedicatedServer dedicated && dedicated.getMaxTickLength() > 0L) {
            return Math.min(HOLD_RELEASE_NANOS, dedicated.getMaxTickLength() * 1_000_000L / 2L);
        }
        return HOLD_RELEASE_NANOS;
    }

    /** Measures how long the heads have been quiet: no load or POI publication of theirs runs, no change. */
    private static void trackQuiet(long now) {
        String key = quietKey();
        if (key == null || !key.equals(holdQuietKey)) {
            holdQuietKey = key;
            holdQuietSince = now;
        } else {
            holdQuietMax = Math.max(holdQuietMax, now - holdQuietSince);
        }
    }

    /** Null while a load or POI publication of an accepted head runs; else the heads' state. */
    private static String quietKey() {
        StringBuilder out = new StringBuilder();
        ArrayList<Source> sources = new ArrayList<>(QUEUED_SOURCES);
        sources.addAll(FLAT_DOMAINS.values());
        for (Source source : sources) {
            List<Transfer> head = source.queue.acceptedHead();
            if (head.isEmpty()) continue;
            out.append(System.identityHashCode(head.getFirst())).append(':').append(head.size());
            for (Transfer transfer : head) {
                out.append(':').append(transfer.state.get());
                if (transfer.preparation == null) continue;
                String key = transfer.preparation.quietKey();
                if (key == null) return null;
                out.append('=').append(key);
            }
            out.append(';');
        }
        return out.toString();
    }

    private static void endHold() {
        if (holdSince == 0L) return;
        long held = System.nanoTime() - holdSince;
        holdSince = 0L;
        HOLD_NANOS.add(held);
        HOLD_MAX_NANOS.accumulateAndGet(held, Math::max);
        HOLD_QUIET_MAX_NANOS.accumulateAndGet(holdQuietMax, Math::max);
    }

    private static boolean hasWaitingHead() {
        if (QUEUED_SOURCE_COUNT.get() != 0) {
            for (Source source : QUEUED_SOURCES) if (holdsWorld(source)) return true;
        }
        // Flat sources are queued only between serviceMain's seal and their compatibility attempt.
        for (Source source : FLAT_DOMAINS.values()) if (holdsWorld(source)) return true;
        return false;
    }

    private static boolean holdsWorld(Source source) {
        List<Transfer> head = source.queue.acceptedHead();
        if (head.isEmpty() || head.getFirst().holdReleased) return false;
        for (Transfer transfer : head) {
            // Published before staging; the queue monitor orders that write before this read.
            NetherPortalPlayerAccess.Reservation players = transfer.players;
            if (transfer.state.get() == WAITING && players != null && players.waitsForPlayers()) return false;
        }
        return true;
    }

    /** The heads queued at a released hold no longer hold; later cohorts do. */
    private static void releaseHeldHeads() {
        ArrayList<Source> sources = new ArrayList<>(QUEUED_SOURCES);
        sources.addAll(FLAT_DOMAINS.values());
        for (Source source : sources) {
            for (Transfer transfer : source.queue.acceptedHead()) transfer.holdReleased = true;
        }
    }

    private static String holdForensics() {
        StringBuilder out = new StringBuilder();
        int shown = 0;
        ArrayList<Source> sources = new ArrayList<>(QUEUED_SOURCES);
        sources.addAll(FLAT_DOMAINS.values());
        for (Source source : sources) {
            List<Transfer> head = source.queue.acceptedHead();
            if (head.isEmpty()) continue;
            if (shown++ == 3) { out.append(" ..."); break; }
            Transfer first = head.getFirst();
            IslandRegistry.PIsland owner = source.domain == null ? null : source.domain.owner;
            out.append(shown == 1 ? "" : "; ").append(source.level.dimension())
                    .append(source.domain == null ? " flat" : owner == null ? " global" : " island#" + owner.id)
                    .append(" head=").append(head.size()).append(" root=")
                    .append(first.root.getClass().getSimpleName()).append('@').append(first.root.blockPosition())
                    .append(" state=").append(first.state.get())
                    .append(first.preparation == null ? "" : " " + first.preparation.describe());
        }
        return out.toString();
    }

    static String diagnostics() {
        return " netherHolds=" + HOLDS.sum() + " netherHoldMs=" + HOLD_NANOS.sum() / 1_000_000L
                + " netherHoldMaxMs=" + HOLD_MAX_NANOS.get() / 1_000_000L
                + " netherHoldReleases=" + HOLD_RELEASES.sum()
                + " netherHoldQuietMaxMs=" + HOLD_QUIET_MAX_NANOS.get() / 1_000_000L
                + " netherDueWaits=" + DUE_WAITS.sum()
                + " netherDueWaitMaxUs=" + DUE_WAIT_MAX_NANOS.get() / 1_000L
                + " netherDueWaitBounds=" + DUE_WAIT_BOUNDS.sum();
    }

    public static void serviceMain(MinecraftServer current) {
        if (server != current) return;
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(current)
                || RegionWorkerPool.currentThreadCausalOwnerOrNull() != null
                || !RegionalPlayerEntityTicksV2.schedulerLifecycleTransitionAllowed(current))
            throw new IllegalStateException("Nether Main maintenance lost its completed tick boundary");
        // Vanilla Main player ticks have also unwound; their fake-removal view
        // must not leak into compatibility validation of the still-live source.
        DEPARTURES.get().clear();
        NetherPortalPlayerAccess.drainMetadata();
        pruneRetiredDomains();
        if (RegionScheduler.isActive()) NetherPortalPreparation.serviceMain(current);
        else NetherPortalPreparation.serviceQuiescent(current);
        boolean compatibility = !FLAT_DOMAINS.isEmpty();
        // serviceCompatibility is a no-op for an empty queue: scan only queued sources.
        for (Source source : QUEUED_SOURCES) {
            RegionizedServer runtime = RegionScheduler.forLevel(source.level);
            if (runtime == null || !runtime.asyncActive) { compatibility = true; break; }
        }
        if (!compatibility) return;
        boolean paused = RegionScheduler.isActive();
        // Queued next-unit work must stay parked, not wait on the pacer this pause excludes.
        if (paused && !RegionScheduler.pauseMainPreparationTurn()) return;
        try {
            for (Source source : FLAT_DOMAINS.values()) {
                NetherSourceCohorts.Prepared<?> seal = source.queue.prepare();
                RegionScheduler.commitSuccessIfHealthy(seal::commit);
                serviceCompatibility(source);
            }
            for (Source source : QUEUED_SOURCES) {
                RegionizedServer runtime = RegionScheduler.forLevel(source.level);
                if (runtime == null || !runtime.asyncActive) serviceCompatibility(source);
            }
            NetherPortalPlayerAccess.drainMetadata();
        } finally {
            if (paused) RegionScheduler.resumeExactPlayerTurn();
        }
    }

    private static void serviceCompatibility(Source source) {
        NetherSourceCohorts.Cohort<Transfer> cohort;
        while ((cohort = source.queue.tryAcquireHead()) != null) {
            try {
                if (!tryCohort(cohort, true)) return;
                cohort.complete();
                clearPrelude(cohort.items().getFirst());
            } finally { cohort.close(); }
        }
    }

    public static void flushQuiescent() {
        // NeoForge announces the server late: one that cannot use its port stops before it ever had a runtime.
        if (server == null && SOURCES.isEmpty()) return;
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                || RegionScheduler.isActive())
            throw new IllegalStateException("Nether compatibility flush requires retired worker execution");
        for (Source source : DOMAINS.values()) seal(source.domain);
        for (Source source : FLAT_DOMAINS.values()) {
            NetherSourceCohorts.Prepared<?> seal = source.queue.prepare();
            RegionScheduler.commitSuccessIfHealthy(seal::commit);
        }
        ArrayList<Source> sources = new ArrayList<>(DOMAINS.values());
        sources.addAll(FLAT_DOMAINS.values());
        for (Source source : sources) {
            NetherSourceCohorts.Cohort<Transfer> cohort;
            while ((cohort = source.queue.tryAcquireHead()) != null) {
                try {
                    while (!tryCohort(cohort, true)) {
                        NetherSourceCohorts.Cohort<Transfer> waiting = cohort;
                        server.managedBlock(() -> playersReady(waiting));
                        NetherPortalPreparation.serviceClaimFree();
                        NetherPortalPreparation.serviceQuiescent(server);
                        NetherPortalPlayerAccess.drainMetadata();
                        RegionScheduler.throwWorkerFailureIfAny();
                    }
                    cohort.complete();
                    clearPrelude(cohort.items().getFirst());
                } finally { cohort.close(); }
            }
        }
        NetherPortalPlayerAccess.drainMetadata();
        NetherPortalPreparation.serviceQuiescent(server);
        if (!SOURCES.isEmpty()) throw new IllegalStateException("Nether metadata survived runtime retirement");
    }

    private static boolean playersReady(NetherSourceCohorts.Cohort<Transfer> cohort) {
        RegionScheduler.throwWorkerFailureIfAny();
        for (Transfer transfer : cohort.items())
            if (transfer.state.get() == WAITING && !transfer.players.ready()) return false;
        return true;
    }

    public static void onLevelUnload(ServerLevel level) {
        for (Transfer transfer : Set.copyOf(SOURCES.values())) {
            if (transfer.sourceLevel == level
                    || transfer.preparation.footprint().stream().anyMatch(ref -> ref.level() == level)) {
                transfer.cancel(null);
            }
        }
        synchronized (PRELUDES) {
            DOMAINS.entrySet().removeIf(entry -> {
                if (entry.getValue().level != level) return false;
                // Its transfers were cancelled above; like DOMAINS, stop polling it.
                forgetQueued(entry.getValue());
                return true;
            });
            FLAT_DOMAINS.remove(level);
            Set<Transfer> notices = ConcurrentHashMap.newKeySet();
            for (Set<Transfer> pending : PRELUDES.values()) notices.addAll(pending);
            for (Transfer token : notices) {
                boolean affected = token.sourceLevel == level;
                for (IslandRegistry.PIsland owner : token.preludeOwners)
                    affected |= owner.domainLevel() == level;
                if (affected) clearPrelude(token);
            }
        }
        NetherPortalPreparation.onLevelUnload(level);
        RegionScheduler.throwWorkerFailureIfAny();
    }
    public static int pendingCount() { return Set.copyOf(SOURCES.values()).size(); }
    public static boolean hasPending() { return !SOURCES.isEmpty(); }
    public static void shutdown() {
        if (!SOURCES.isEmpty()) throw new IllegalStateException("Nether shutdown retained accepted requests");
        holdSince = 0L;
        DOMAINS.clear();
        QUEUED_SOURCES.clear();
        QUEUED_SOURCE_COUNT.set(0);
        FLAT_DOMAINS.clear();
        PRELUDES.clear();
        NetherPortalPreparation.resetAfterShutdown();
        server = null;
    }

    /** Registered-generation cancellation after worker steps/root publication settle;
     * an entered request retains custody through attempting until its body closes. */
    public static Throwable cancelFailedGeneration(Throwable failure) {
        failure = RegionScheduler.publishFatalAndSelectWinner(failure);
        for (Transfer transfer : Set.copyOf(SOURCES.values())) {
            try {
                transfer.cancel(failure);
                transfer.restoreCooldown();
            } catch (Throwable cleanup) { failure = FailStops.mergeFailure(failure, cleanup); }
        }
        DOMAINS.clear();
        for (Source source : QUEUED_SOURCES) forgetQueued(source);
        FLAT_DOMAINS.clear();
        PRELUDES.clear();
        return failure;
    }
    public static void forEachPendingSourceChunk(ServerLevel level, LongConsumer sink) {
        for (Transfer transfer : Set.copyOf(SOURCES.values())) if (transfer.sourceLevel == level) {
            for (long chunk : transfer.sourceChunks) sink.accept(chunk);
        }
    }
}
