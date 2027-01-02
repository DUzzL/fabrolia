package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.entity.EntityLevelCallbackAccessor;
import com.axalotl.fabrolia.common.mixin.entity.EntityNetherPortalInvoker;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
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
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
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
 * Nether requests leave their source tick as data, never as a Main teleport task. A cohort becomes
 * executable with the success of its whole source unit. Top-level workers try its complete footprint and
 * back out without waiting when an owner or a preparation is not available; the first irreversible
 * teleport starts only once every member has a transition under those claims.
 *
 * <p>Lock order: island claims, reservation monitor, consumption guard.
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
     * Domain sources with a non-empty queue, maintained under each source's monitor. Workers poll only
     * these: {@link #DOMAINS} also holds the idle sources of live islands.
     */
    private static final Set<Source> QUEUED_SOURCES = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger QUEUED_SOURCE_COUNT = new AtomicInteger();
    /**
     * Minimum spacing between attempts of a head that is not executable yet: retrying back to back burns a
     * worker and churns the owners' claims.
     */
    private static final long HEAD_RETRY_NANOS = 100_000L;
    private static final ThreadLocal<Boolean> CLAIMING = new ThreadLocal<>();
    private static volatile MinecraftServer server;
    private static final Logger LOGGER = LoggerFactory.getLogger(NetherPortalTransfers.class);
    /** Spacing of the boundary service while Main holds the next tick ({@link #holdsNextTick}). */
    private static final long HOLD_SERVICE_NANOS = 1_000_000L;
    private static final long HOLD_WARN_NANOS = 5_000_000_000L;
    /**
     * Liveness bound of a hold, on the watchdog's measure: how far Main is past the due time of its next
     * tick, or half the max tick time when lower ({@link #releaseBound}). A head that still needs a tick then
     * stops holding, rather than an unknown dependency stopping the server.
     */
    private static final long HOLD_RELEASE_NANOS = 20_000_000_000L;
    static final LongAdder HOLDS = new LongAdder();
    static final LongAdder HOLD_NANOS = new LongAdder();
    static final AtomicLong HOLD_MAX_NANOS = new AtomicLong();
    static final LongAdder HOLD_RELEASES = new LongAdder();
    /** Longest stretch of a hold without a load, a POI publication or any progress of its heads. */
    static final AtomicLong HOLD_QUIET_MAX_NANOS = new AtomicLong();
    /** Transfers that waited for a destination island's tick ({@link #destinationRunsThrough}), and the
     *  longest wait from the first refused attempt to the body. */
    static final LongAdder DUE_WAITS = new LongAdder();
    static final AtomicLong DUE_WAIT_MAX_NANOS = new AtomicLong();
    /** Transfers that stopped waiting at their bound ({@code Transfer.dueThrough}). */
    static final LongAdder DUE_WAIT_BOUNDS = new LongAdder();
    // Physical Main only: the hold in progress (0 = none) with its clocks, bound and quiet stretch.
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

    /** True only when the portal ran at once as in vanilla, never for an accepted request. */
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
                        // A source pruned after the lookup takes no more work: use its successor.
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
            // Disconnecting a spectator in the pearl's reservation cancels it before playerdata is written.
            // So the contact is kept on the pearl, also across repeated admissions.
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
        /** Written by the gate holder (since before paced); a racy read only skips or repeats one poll. */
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
        /** Main, for a retired island's source or an idle flat source after regions restart. */
        synchronized void pruneIfIdle() {
            if (!queue.isIdle()) return;
            pruned = true;
            // Inside the monitor, so a submit that still resolves this source is refused only until here.
            if (domain != null) DOMAINS.remove(domain, this);
            else FLAT_DOMAINS.remove(level, this);
        }
        /** Under this source's queue monitor, so its transitions are ordered. */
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
     * Drops the idle sources of retired islands, which would pin their domain and island forever. A submit
     * that resolved a source just before fails {@link Source#tryStage} and resolves again.
     */
    private static void pruneRetiredDomains() {
        for (Source source : DOMAINS.values()) {
            IslandRegistry.PIsland owner = source.domain.owner;
            if (owner != null && owner.retired) source.pruneIfIdle();
        }
        // Flat sources come only from regions-off ticks; idle ones left over would pause all islands every tick.
        if (RegionScheduler.isActive()) {
            for (Source source : FLAT_DOMAINS.values()) source.pruneIfIdle();
        }
    }

    /** Set removal is atomic: exactly one remover decrements. */
    private static void forgetQueued(Source source) {
        if (QUEUED_SOURCES.remove(source)) QUEUED_SOURCE_COUNT.decrementAndGet();
    }

    private static final NetherSourceCohorts<Transfer> EMPTY_SOURCE =
            new NetherSourceCohorts<>(Transfer::cancel);

    static boolean serviceOne() {
        return serviceOne(true);
    }

    /** Top-level worker loop only, never a region or help pump. */
    private static boolean serviceOne(boolean honorPacing) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)
                || worker.currentRegion != null || worker.currentDomain != null
                || ParallelProcessor.IN_ENTITY_TICK.get()) return false;
        // Idle exit before the pool lifecycle monitor.
        if (QUEUED_SOURCE_COUNT.get() == 0 && !NetherPortalPreparation.hasStaged()) return false;
        RegionWorkerPool causalPool = RegionWorkerPool.currentThreadCausalOwnerOrNull();
        if (causalPool == null || !causalPool.mayServiceDetachedTransfers()) return false;
        NetherPortalPreparation.serviceClaimFree();
        if (QUEUED_SOURCE_COUNT.get() == 0) return false;
        for (Source source : QUEUED_SOURCES) {
            if (honorPacing && source.pacedAt(System.nanoTime())) continue;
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
                    // Pacing belongs to the gate holder: published before the gate opens.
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
     * A unit about to claim its island is when a head whose prelude holds that island can take the claim
     * instead, so this ignores the pacing.
     */
    static void beforeUnitAdmission() {
        serviceOne(false);
    }

    /**
     * Read under unitAdmissionLock; takes no player or preparation monitor. A destination island the body
     * waits for may run up to that tick ({@code Transfer.preludeAllowance}); the unit after it is stopped, so
     * the arrival lands between the two.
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
            // A destination island the transfer waits for may run up to that tick.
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
            // Before the owners see the token: they read it under their unitAdmissionLock.
            token.preludeAllowance = allowance.isEmpty() ? Map.of() : Collections.unmodifiableMap(allowance);
            for (IslandRegistry.PIsland owner : token.preludeOwners) {
                if (!desired.containsKey(owner)) removePrelude(owner, token);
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
            for (IslandRegistry.PIsland owner : token.preludeOwners) removePrelude(owner, token);
            token.preludeOwners = List.of();
        }
    }

    /** Under the {@link #PRELUDES} monitor. */
    private static void removePrelude(IslandRegistry.PIsland owner, Transfer token) {
        synchronized (owner.unitAdmissionLock) {
            Set<Transfer> pending = PRELUDES.get(owner);
            if (pending == null) return;
            pending.remove(token);
            if (pending.isEmpty()) PRELUDES.remove(owner, pending);
        }
    }

    /**
     * The tick a destination island must have run before a body may add an arrival to it. Vanilla ticks the
     * levels in {@code getAllLevels} order and teleports inside the source's tick S. An entity entering an
     * earlier level (Nether to Overworld) finds S done there and first ticks in S + 1; one entering a later
     * level arrives before that level runs S. A player crosses in {@code doTick}, after every level
     * ({@code afterLevels}), so its destination has run S in both directions.
     *
     * <p>Only a lower bound: the destination's unit S + 1 waits under the prelude
     * ({@link #blocksAutonomousUnit}), but its unit S can run in parallel with the source's, before a body from
     * an earlier level. That arrival first ticks one tick later than in vanilla (Overworld to Nether).
     *
     * <p>Pure. Capped at Main's tick, the last one an island can run while Main holds
     * ({@link #holdsNextTick}). {@code Long.MIN_VALUE}: no wait (unknown level or tick, no Main tick).
     */
    static long destinationRunsThrough(int destinationOrder, int sourceOrder, long sourceTick, long mainTick,
                                       boolean afterLevels) {
        if (mainTick == Long.MIN_VALUE || destinationOrder < 0 || sourceOrder < 0 || sourceTick < 0L)
            return Long.MIN_VALUE;
        return Math.min(afterLevels || destinationOrder < sourceOrder ? sourceTick : sourceTick - 1L, mainTick);
    }

    /**
     * Whether a copy starts with the fuse that the source had at the portal. Vanilla copies at the beginning of
     * the source's tick S, here the copy is made after it, with a fuse one lower. That is right if vanilla's copy
     * would still tick in S and this one does not any more; otherwise the fuse would be one too low.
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
     * Whether {@code owner}, an island of {@code destination}, has not run tick {@code through} yet and
     * catches up on its own. As in Main's lead wait ({@code MainClock.awaitsIslands}) only an island that
     * keeps Main's pace counts; unlike there also one held for Main's pending rebuild, because a held tick
     * runs that rebuild ({@code RegionScheduler.rebuildPendingTopologyWhileHeld}).
     *
     * <p>With temporal sessions on the level, defer the definitive pacing decision to the
     * claimed check, when session remapping and the destination's ownership agree.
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
     * Whether a live body must wait for a destination island ({@link #destinationRunsThrough}): checked over
     * the footprint's owners before the claims, over the claimed owners under them. Records the wait.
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
            // resolve() would refuse these: decided before the claims to spare the owners a round trip.
            if (!quiescent) {
                for (Transfer transfer : live) {
                    if (transfer.preparation.awaitingMain()) return false;
                }
                // Before the claims: a destination island the body waits for must keep its own.
                if (awaitsDestinationTick(live, footprint, null)) return false;
            }
            claims = Claims.tryAcquire(footprint, quiescent);
            if (claims == null) return false;
            // Under the claims the owners' ticks hold still; since the first check a rebuild can have handed a
            // destination chunk to another island.
            if (!quiescent && awaitsDestinationTick(live, footprint, claims)) return false;
            for (Transfer transfer : live) {
                // The previous owner could have unloaded this source while the footprint was built.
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
            // Geometry, every player token and all owners are ready together. A fence raised late may refuse the
            // whole body, but not the authority needed to finish the preparation or restore the poses.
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
            // Published before the claims are released: Main may see the tail now, but its own claim attempt
            // backs out.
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
                        catch (Throwable cleanup) { failure = publishCleanup(failure, cleanup); }
                        finally { ACTIVE.set(null); }
                    }
                }
            }
            for (Transfer transfer : playerClaims) {
                if (!transfer.bodyEntered) {
                    try { transfer.players.releaseExecution(); }
                    catch (Throwable cleanup) { failure = publishCleanup(failure, cleanup); }
                }
            }
            if (claims != null) {
                try { claims.close(); }
                catch (Throwable cleanup) { failure = publishCleanup(failure, cleanup); }
            }
            for (Transfer transfer : live) {
                try {
                    if (transfer.denied) transfer.cancel(null);
                    transfer.endAttempt();
                } catch (Throwable cleanup) { failure = publishCleanup(failure, cleanup); }
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }
    }

    private static Throwable publishCleanup(Throwable failure, Throwable cleanup) {
        return RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup));
    }

    private static final class Transfer {
        final Entity root;
        final ServerLevel sourceLevel;
        final EpochDomain sourceDomain;
        final long sourceTick;
        /** The root's portal cooldown before this crossing. */
        final int sourceCooldown;
        final AtomicInteger state = new AtomicInteger(WAITING);
        final ArrayList<Entity> entities = new ArrayList<>();
        final ArrayList<Entity> custodyEntities = new ArrayList<>();
        final ArrayList<IndexedSource> indexedSources = new ArrayList<>();
        final ArrayList<NetherPortalPlayerAccess.SourceReference> metadataLocations = new ArrayList<>();
        final IdentityHashMap<Entity, Entity> vehicles = new IdentityHashMap<>();
        final IdentityHashMap<Entity, Position> portalPoses = new IdentityHashMap<>();
        // Published arrays are immutable; Main never walks the capture-owned pose map.
        private volatile long[] sourceChunks = new long[0];
        final IdentityHashMap<Entity, Position> resumePoses = new IdentityHashMap<>();
        final IdentityHashMap<Entity, Boolean> arrivals = new IdentityHashMap<>();
        final IdentityHashMap<Entity, TeleportTransition> destinations = new IdentityHashMap<>();
        List<IslandRegistry.PIsland> preludeOwners = List.of();
        /** The tick each destination island may run up to under the prelude ({@link #blocksAutonomousUnit}). */
        volatile Map<IslandRegistry.PIsland, Long> preludeAllowance = Map.of();
        Source queuedSource;
        NetherPortalPreparation.Request preparation;
        NetherPortalPlayerAccess.Reservation players;
        boolean denied;
        boolean bodyEntered;
        // Physical Main only: this cohort no longer holds the next tick.
        boolean holdReleased;
        // Attempt-owned: the first refused wait for a destination island's tick and whether it reached its bound.
        MainClock.RebuildWait dueWait;
        boolean dueWaitBounded;
        private boolean attempting;
        private boolean capturing;
        // Written under this. TERMINAL alone does not tell a cancellation from a committed teleport.
        private volatile boolean cancelledBeforeEntry;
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
         * {@link NetherPortalTransfers#destinationRunsThrough} for this body, {@code Long.MIN_VALUE} when it
         * waits for nothing. A wall-lane source (a vehicle tree lent to Main, a Main fallback tick) has no island
         * tick to order by: its arrival can land before the destination island's unit of that tick.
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
         * Attempt-owned: {@link #destinationRunsThrough()} until {@link MainClock#rebuildWait}, so Main holds its
         * next tick for at most one period. An island held for the rebuild runs the tick in that time; one that
         * cannot run it without Main's next tick (an entity-status escalation, a scheduled-tick hold for unloaded
         * entities) would hold Main until the hold's release. After the bound the body lands one tick early.
         */
        long dueThrough(long now) {
            long through = destinationRunsThrough();
            MainClock.RebuildWait wait = dueWait;
            if (through == Long.MIN_VALUE || wait == null) return through;
            if (dueWaitBounded) return Long.MIN_VALUE;
            if (!wait.expired(now)) return through;
            dueWaitBounded = true;
            DUE_WAIT_BOUNDS.increment();
            return Long.MIN_VALUE;
        }

        /** Attempt-owned: the first refused attempt. */
        void noteDueWait() {
            if (dueWait != null) return;
            dueWait = MainClock.rebuildWait(TemporalControl.globalIslandTargetNanos);
            DUE_WAITS.increment();
        }

        /** After the body, under its claims. */
        void noteExecuted(Claims claims) {
            MainClock.RebuildWait wait = dueWait;
            long waited = wait == null ? 0L : System.nanoTime() - wait.elapsedStart();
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
            // A source owner never waits for a consumer, which may itself wait for Main's world fence.
            // The entity's own tick is reentrant here.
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
            // The guard is not held across the passengers.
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
                EntityInLevelCallback callback = null;
                long residentSection = EntityResidencyAccess.NO_SECTION;
                if (key == RegionKeyed.NO_REGION && runtime != null) {
                    callback = ((EntityLevelCallbackAccessor) entity).fabrolia$getLevelCallback();
                    if (callback instanceof EntityResidencyAccess residency) {
                        residentSection = residency.fabrolia$residentSection(entity);
                        if (residentSection != EntityResidencyAccess.NO_SECTION) {
                            long cell = runtime.regionizer().grid.keyFor(
                                    SectionPos.x(residentSection), SectionPos.z(residentSection));
                            region = runtime.regionizer().peekByGridKey(cell);
                        }
                    }
                }
                BlockPos indexedPosition;
                if (region == null) {
                    // No ticking index may still mean a live FULL resident. After the body only references that
                    // no level holds can be left out: removed, or refused at the arrival.
                    if (state.get() == BODY_DONE && key == RegionKeyed.NO_REGION
                            && (entity.isRemoved() || callback == EntityInLevelCallback.NULL)) continue;
                    if (residentSection != EntityResidencyAccess.NO_SECTION) {
                        preparation.requireArrival(level, ChunkPos.pack(
                                SectionPos.x(residentSection), SectionPos.z(residentSection)));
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
                        && (((EntityLevelCallbackAccessor) entity).fabrolia$getLevelCallback() != indexed.callback
                        || !(indexed.callback instanceof EntityResidencyAccess residency)
                        || !residency.fabrolia$isResident(entity, indexed.residentSection))) return false;
                // These live reads need the claim of the indexed owner.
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
            int minX = Mth.floor(box.minX) >> 4;
            int maxX = Mth.floor(box.maxX) >> 4;
            int minZ = Mth.floor(box.minZ) >> 4;
            int maxZ = Mth.floor(box.maxZ) >> 4;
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
            // A denial by vanilla consumes the contact as a teleport does.
            if (root instanceof ResumingPearl pearl) pearl.fabrolia$setNetherEntry(null, 0);
            // Entity#teleportToPortalDestination in two parts: the denial is decided before the players are
            // entered, and the body needs the entity that teleport returns.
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
                players.runInTickOfRoot(() -> root.teleport(transition));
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

        /** True only for a healthy cancellation before the entry; the release may still be to come. */
        boolean cancel(Throwable failure) {
            synchronized (this) {
                int previous = state.get();
                if (previous == CANCELLED || previous == TERMINAL) return cancelledBeforeEntry;
                if (failure != null) failure = RegionScheduler.publishFatalAndSelectWinner(failure);
                if (failure == null && (previous == ENTERED || previous == BODY_DONE && !denied))
                    throw new IllegalStateException("lifecycle cancelled an entered Nether body");
                cancellationFailure = failure;
                // Capture can still publish passengers. An attempt has to get the source claim and recheck
                // WAITING before it touches the live source.
                cancelledBeforeEntry = failure == null && !capturing;
                state.set(CANCELLED);
                if (capturing || attempting) return cancelledBeforeEntry;
            }
            finishCancellation();
            return cancelledBeforeEntry;
        }

        private void finishCancellation() {
            Throwable primary = cancellationFailure;
            // The world reservation goes first, while the listener exclusion still keeps a competing player
            // body out: the cancellation may run a real disconnect at once on Main.
            try { release(); }
            catch (Throwable cleanup) { primary = publishCleanup(primary, cleanup); }
            try { if (players != null) players.cancel(primary); }
            catch (Throwable cleanup) { primary = publishCleanup(primary, cleanup); }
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
            // Pending stays published while waiting, so every native entrant rechecks and leaves. Lock order:
            // claims, reservation monitor (held by both releasing callers), guard. A guard holder takes neither
            // of the first two, only the leaf CAMERAS.
            if (guard != null) guard.enterActivity();
            try {
                // The next reservation must not publish its flag before this one is cleared.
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
                                 EntityInLevelCallback callback, long residentSection) {}

    private record Position(Vec3 position, Vec3 motion, float yaw, float pitch, Pose pose, int fuse) {
        static Position capture(Entity entity) {
            return new Position(entity.position(), entity.getDeltaMovement(), entity.getYRot(), entity.getXRot(), entity.getPose(),
                    entity instanceof PrimedTnt tnt ? tnt.getFuse() : entity instanceof MinecartTNT cart ? cart.getFuse() : 0);
        }
        /** Only what the entity's own tick has counted down; somebody can have set another fuse. */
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
                        IslandCommands.noteMainHeld(owner, true);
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
         * Admission only: no region of the footprint shows a claim, done seal or open claim transaction. Other
         * threads raise these for a moment without this island's claim (Main's heal seals halo regions, a
         * refused stale claimant opens a transaction before it backs out), so they may refuse the entry but must
         * not revoke authority already held.
         */
        boolean admits(ServerLevel level, BlockPos pos) {
            if (!owns(level, pos)) return false;
            RegionizedServer runtime = RegionScheduler.forLevel(level);
            Region region = runtime.regionizer().peekRegionForChunk(ChunkPos.pack(pos));
            return region == null || !region.hasClaimOrDoneSeal()
                    && region.activeClaimTransactions() == 0;
        }
        /**
         * Authority for the attempt and its body: only state that cannot change while this thread holds the
         * owners' claims. No region body starts between units (ColorGate checks its unit window around every
         * region claim), and a claim-rebase closure needs an all-island quiesce, which the claims exclude.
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
                IslandCommands.noteMainHeld(owner, false);
                try { owner.clearClaim(); }
                catch (Throwable cleanup) { failure = publishCleanup(failure, cleanup); }
                try { owner.releaseClaim(); }
                catch (Throwable cleanup) { failure = publishCleanup(failure, cleanup); }
            }
            owners.clear();
            acquired.clear();
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }
    }

    public static Object currentTransfer() { Scope scope = ACTIVE.get(); return scope == null ? null : scope.transfer; }
    public static long gameTimeFor(ServerLevel level) {
        // Every getGameTime() lands here: the thread type is cheaper to test than the thread local.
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
    /**
     * The owner of the waiting {@code entity} took the crossing back. An attempt that is still running out keeps
     * the flag up until its release, but never touches the source again. For callers that have read the flag.
     */
    public static boolean isCancelled(Entity entity) {
        Transfer transfer = SOURCES.get(entity.getUUID());
        // The release clears the flag before it takes the entry out.
        return transfer != null ? transfer.cancelledBeforeEntry
                : !(entity instanceof SyncItemPickup.PortalReservation source && source.fabrolia$isPortalPending());
    }
    public static boolean isSourceMutationBlocked(Object entity) {
        boolean pending = entity instanceof SyncItemPickup.PortalReservation reservation
                && reservation.fabrolia$isPortalPending();
        if (entity instanceof Entity source) {
            // Preparatory player custody does not revoke the native consumer that already owns the consumption
            // guard. Other callers keep the full protection.
            if (!SyncItemPickup.holdsUnreservedConsumption(source)) {
                Object captured = NetherPortalPlayerAccess.requestForLifecycle(source);
                pending = pending && !isCancelled(source)
                        || captured instanceof Transfer transfer && transfer.state.get() < TERMINAL;
            }
            return pending && !owns(source) && !AsyncIslandPlayerTicks.ownsPendingNetherTurn(source);
        }
        return pending && !((SyncItemPickup.PortalReservation) entity).fabrolia$isPortalResolutionOwner();
    }

    /** At the destination add seam: only entities of the running body, inside its claims. */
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

    /** Owned by the projectile: accessed before publication, under its claims or the logout fence. */
    public interface ResumingPearl {
        BlockPos fabrolia$netherEntry();
        int fabrolia$sourceCooldown();
        void fabrolia$setNetherEntry(BlockPos entry, int sourceCooldown);
    }

    /** Only for playerdata at logout: a destination clone must not inherit an unfinished crossing. */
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
            // The destination clone keeps the UUID, but not the source's lifecycle lease. The root can precede
            // its capture; captured passengers carry the pending flag.
            if (transfer != null && transfer.root != entity
                    && !(entity instanceof ParallelProcessor.TickGuard guard && guard.fabrolia$isPortalPending())) return null;
        }
        return transfer != null && currentTransfer() != transfer ? transfer : null;
    }

    /** What waits stays in the portal and tries again in its next tick there. */
    public static void cancelForLifecycle(Entity entity) {
        cancelWaiting(entity, false);
    }

    /** {@code entity} goes elsewhere or dies. In vanilla it has crossed before, so it keeps that cooldown. */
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
     * The cooldown to save for {@code entity}, which waits in a portal: the one from before the crossing. Vanilla
     * renews a cooldown for as long as the entity touches the portal, so with the crossing's own cooldown an item,
     * a cart or a mob at rest there would never cross after a restart.
     */
    public static int cooldownBeforeCrossing(Entity entity, int cooldown) {
        Transfer transfer = SOURCES.get(entity.getUUID());
        return transfer != null && transfer.root == entity && !transfer.bodyEntered ? transfer.sourceCooldown : cooldown;
    }

    /**
     * Only the source owner may unload after a cancellation. A worker's attempt can still hold the
     * reservation until endAttempt; waiting for it here could stall the claims it needs.
     */
    public static boolean cancelForUnload(Entity entity) {
        Transfer transfer = lifecycleSource(entity);
        if (transfer == null) return false;
        requireLifecycleOwnership(entity);
        return transfer.cancel(null);
    }

    private static void requireLifecycleOwnership(Entity entity) {
        // A consumer that won the source guard may finish its native discard, player custody included.
        // MAIN_SYNC consumers need no spatial claim for that entity.
        if (!SyncItemPickup.holdsUnreservedConsumption(entity)
                && (!(entity.level() instanceof ServerLevel level)
                || !RegionScheduler.ownsCurrentContext(level, entity.blockPosition())
                && !AsyncIslandPlayerTicks.ownsPendingNetherTurn(entity)
                && !(RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                && !RegionScheduler.isActive())))
            throw new IllegalStateException("Nether lifecycle cancellation lacks source ownership");
    }

    /** False if an island of the crossing is at work. Main holds the islands until {@code afterwards} is done. */
    public static boolean tryRunPlayerMetadata(Object identity, Runnable body, Runnable afterwards) {
        if (!(identity instanceof Transfer transfer)
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server))
            throw new IllegalStateException("Nether metadata lost its exact Main request");
        if (transfer.state.get() != BODY_DONE) throw new IllegalStateException("Nether metadata preceded body completion");
        ArrayList<NetherPortalPreparation.ChunkRef> footprint = new ArrayList<>();
        // The world fence is enough: a unit that waits inside its tick lends its island, but keeps the claim.
        boolean quiescent = !RegionScheduler.isActive() || RegionScheduler.ownsExactExecutionTurn()
                || IslandCommands.fenceWindowHeld();
        if (!transfer.addFootprint(footprint, quiescent)) return false;
        Claims claims = Claims.tryAcquire(footprint, quiescent);
        if (claims == null) return false;
        try {
            if (!transfer.validateIndexedSources(claims)) return false;
            if (!claims.allowsEntry()) return false;
            ACTIVE.set(new Scope(transfer, claims));
            RegionScheduler.runSuccessBodyIfHealthy(body);
            ACTIVE.set(null);
            afterwards.run();
            return true;
        } finally {
            ACTIVE.set(null);
            claims.close();
        }
    }

    /**
     * Vanilla resolves a portal inside the entity's tick: a slow destination stalls the server and no game
     * tick passes. Here an accepted cohort that is still queued is unfinished work of a tick Main has already
     * run, so Main starts no further tick meanwhile. It serves the post-tick boundary and runs a pending
     * topology rebuild, which adopts a freshly loaded destination into an island; vanilla's managed wait runs
     * the server and chunk tasks a preparation waits for.
     *
     * <p>Deviations, each bounded:
     * <ul>
     *   <li>A head whose player waits for its own turn on Main does not hold: that turn needs the next tick.</li>
     *   <li>Main checks once the islands that keep its pace finished its tick, at most until
     *       {@code MainClock.leadBound}. A cohort sealed later is seen at the next check, so Main can start
     *       one more tick first.</li>
     *   <li>The hold stops Main only. An island behind Main's tick runs its late units meanwhile, so the
     *       carts queued behind the head lose at most that lag plus one tick. With
     *       {@code -Dfabrolia.islandClock.main=false} islands do not stop at Main's tick at all.</li>
     *   <li>A hold ends with an error at {@link #HOLD_RELEASE_NANOS}; its heads continue across ticks.</li>
     * </ul>
     *
     * <p>Physical Main only, from vanilla's wait for the next tick
     * ({@code MinecraftServerMixin.fabrolia$markExactTopLevelManagedBlock}), never inside a task.
     */
    public static boolean holdsNextTick(MinecraftServer current) {
        if (server != current || !current.isRunning()) {
            endHold();
            return false;
        }
        if (!hasWaitingHead()) return startNextTick();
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
            if (!hasWaitingHead()) return startNextTick();
            RegionScheduler.rebuildPendingTopologyWhileHeld(current);
            // Spaced from the end of a pass, so a long one is not followed by the next at once.
            now = System.nanoTime();
            holdServedAt = now;
            trackQuiet(now);
        }
        // The measure of ServerWatchdog.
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

    private static boolean startNextTick() {
        endHold();
        NetherPortalPlayerAccess.finishCrossings();
        return false;
    }

    /** Physical Main: whether it holds its next tick right now. */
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

    /** Measures how long the heads made no progress and had no load or POI publication running. */
    private static void trackQuiet(long now) {
        String key = quietKey();
        if (key == null || !key.equals(holdQuietKey)) {
            holdQuietKey = key;
            holdQuietSince = now;
        } else {
            holdQuietMax = Math.max(holdQuietMax, now - holdQuietSince);
        }
    }

    /** Null while a load or POI publication of an accepted head runs, else the state of the heads. */
    private static String quietKey() {
        StringBuilder out = new StringBuilder();
        for (Source source : sourcesWithHeads()) {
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

    private static List<Source> sourcesWithHeads() {
        ArrayList<Source> sources = new ArrayList<>(QUEUED_SOURCES);
        sources.addAll(FLAT_DOMAINS.values());
        return sources;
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
            // Written before staging; the queue monitor orders that write before this read.
            NetherPortalPlayerAccess.Reservation players = transfer.players;
            if (transfer.state.get() == WAITING && players != null && players.waitsForPlayers()) return false;
        }
        return true;
    }

    /** The heads queued now no longer hold; later cohorts do. */
    private static void releaseHeldHeads() {
        for (Source source : sourcesWithHeads()) {
            for (Transfer transfer : source.queue.acceptedHead()) transfer.holdReleased = true;
        }
    }

    private static String holdForensics() {
        StringBuilder out = new StringBuilder();
        int shown = 0;
        for (Source source : sourcesWithHeads()) {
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
        // Main's player ticks have unwound too; their fake-removal view must not reach the validation of a
        // still-live source.
        DEPARTURES.get().clear();
        NetherPortalPlayerAccess.drainMetadata();
        pruneRetiredDomains();
        if (RegionScheduler.isActive()) NetherPortalPreparation.serviceMain(current);
        else NetherPortalPreparation.serviceQuiescent(current);
        boolean compatibility = false;
        for (Source source : FLAT_DOMAINS.values()) {
            if (!source.queue.isIdle()) { compatibility = true; break; }
        }
        if (!compatibility) {
            for (Source source : QUEUED_SOURCES) {
                RegionizedServer runtime = RegionScheduler.forLevel(source.level);
                if (runtime == null || !runtime.asyncActive) { compatibility = true; break; }
            }
        }
        if (!compatibility) return;
        boolean paused = RegionScheduler.isActive();
        // Queued next-unit work stays parked: it must not wait on the pacer this pause excludes.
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
        // NeoForge announces the server late: one that cannot use its port stops before it had a runtime.
        if (server == null && SOURCES.isEmpty()) return;
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                || RegionScheduler.isActive())
            throw new IllegalStateException("Nether compatibility flush requires retired worker execution");
        // A player turn handed to Main after serviceMain can still make its live source look removed.
        DEPARTURES.remove();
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

    /** After the workers' steps settled. An entered request keeps its custody until its body closes. */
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
