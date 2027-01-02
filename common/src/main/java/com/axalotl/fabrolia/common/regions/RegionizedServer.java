package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.fastutil.Long2ObjectConcurrentHashMap;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor;
import com.axalotl.fabrolia.common.utils.SpawnFutureTaker;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongArrays;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrays;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.vehicle.VehicleEntity;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Interaction;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.decoration.BlockAttachedEntity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Ravager;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.vehicle.minecart.MinecartCommandBlock;
import net.minecraft.world.entity.vehicle.minecart.MinecartTNT;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ConcretePowderBlock;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.ticks.LevelChunkTicks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;

/**
 * Per-{@link ServerLevel} region container, ownership index, and tick dispatcher.
 *
 * <p>Live region entity sets are ownership indexes only; vanilla entity order comes from visiting
 * a finite snapshot of EntityTickList filtered per island domain (global remainder on Main).
 * Main-only compatibility ticks and nonlocal TNT footprints run on the fenced Main lane.
 */
public final class RegionizedServer {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-RegionTick");

    public final ServerLevel level;
    private final ThreadedRegionizer regionizer;
    final CopperIslandClaims copperContainers = new CopperIslandClaims();

    RegionizedServer(ServerLevel level, RegionGrid grid) {
        this.islandRegistry.dim = level.dimension().identifier().toString();
        this.level = level;
        this.regionizer = new ThreadedRegionizer(level, grid);
        this.regionizer.owner = this;   // epoch source for fresh-region doneEpoch stamping
        this.platformHandoff = EndArrivalSavedData.tracker(level);
    }

    public ThreadedRegionizer regionizer() { return regionizer; }

    /** Identity check rejecting a delayed Region from a retired scheduler generation. */
    boolean ownsRegion(Region region) {
        return region != null && region.level == level && regionizer.peekByGridKey(region.gridKey) == region;
    }

    /** Default level scheduling timeline (all regions in sync mode; gap/unpopulated regions in async mode). */
    final EpochDomain globalDomain = new EpochDomain();
    /** Epoch where global dispatch is queue-only (exact player-order mode stamps {@link Region#groupedEpoch}
     *  for queue draining without authorizing {@link #tickOwned(Region)}); checked via {@link #owesEntityPhase}. */
    private volatile long queueOnlyEntityEpoch = Long.MIN_VALUE;
    /** Global-owned arrivals and unresolved topology transport awaiting Main's cut. */
    final ConcurrentLinkedQueue<CrossDimArrivals.StagedOp> globalArrivals = new ConcurrentLinkedQueue<>();
    /** Global-lane ordering monitor guarding batch appends to {@link #globalArrivals} and publishGlobal's
     *  drain/requeue window so cohorts stay contiguous. Lock order: topology read -> globalArrivalsLock ->
     *  island queue or platformHandoff (no waits or world mutation under these monitors). */
    final Object globalArrivalsLock = new Object();

    /** Per-level End-platform falling-block handoff tracker (level-scoped so topology churn cannot drop
     *  airborne cohorts; settled on vanilla FallingBlockEntity removal). */
    final EndPlatformHandoff.Tracker platformHandoff;
    /** Main restores once, after the ServerLevel storage is initialized. */
    boolean endArrivalsRestored;

    private static boolean failClosedMarkerChecked;

    /** Coherent per-tick async mode latch: written only at tick head ({@link #onLevelTickStart}). */
    public volatile boolean asyncActive;
    /** Regions currently carry island domains (forces a reassignment pass back to globalDomain on OFF). */
    private boolean domainsIslandized;

    public void sealGlobalStage() {
        CrossDimArrivals.seal(globalDomain);
    }

    /** Creation domain for a new cell: the immutable topology snapshot owns it, not the creating worker's context
     *  (cold gaps stay global). Creation READ pairs with topology publication's WRITE cut. */
    EpochDomain domainForCreation(long gridKey) {
        if (asyncActive) {
            var snap = cellDomainSnapshot;
            if (snap != null) {
                EpochDomain d = snap.get(gridKey);
                if (d != null) return d;
            }
        }
        return globalDomain;
    }

    /** Queue-only dispatch identity used by ColorGate: such a region owes no entity body, but completes only with
     *  an empty queue. An ownerless domain other than the global one must never match the level's decision. */
    boolean isQueueOnlyEntityEpoch(EpochDomain expectedDomain, long expectedEpoch) {
        return expectedDomain != null && expectedDomain.epoch == expectedEpoch
                && (expectedDomain == globalDomain
                    ? queueOnlyEntityEpoch == expectedEpoch
                    : expectedDomain.owner != null
                        && expectedDomain.owner.domainLevel() == level
                        && expectedDomain.owner.domain == expectedDomain
                        && expectedDomain.queueOnlyEntityEpoch == expectedEpoch);
    }

    /** Publish entity phase completion; {@code entityEpoch} is written last for barrier visibility. */
    void commitEntityPhase(Region r) {
        long dt = r.stagedPhaseNanos;
        long ema = r.emaPhaseNanos;
        r.emaPhaseNanos = ema == 0 ? dt : ema + ((dt - ema) >> 2);
        r.entityEpoch = r.domain.epoch;
    }

    public void onLevelTickStart() {
        RegionScheduler.mainCurrentLevel = level;
        tickedSinceCheck = true;
        unloadAnnounced = false;
        if (ClockTrace.ENABLED) ClockTrace.levelHead(level);
        if (!failClosedMarkerChecked) {
            failClosedMarkerChecked = true;
            // Fail-closed state is session-only; remove any leftover marker file from older builds.
            try {
                Path stale = Paths.get("config", "fabrolia-failclosed.marker");
                if (Files.deleteIfExists(stale)) {
                    LOGGER.info("[async-islands] deleted stale fail-closed marker from an older "
                            + "Fabrolia — crash state no longer persists across restarts.");
                }
            } catch (IOException | SecurityException markerFailure) {
                FailStops.<RuntimeException>rethrow(
                        RegionScheduler.publishFatalAndSelectWinner(markerFailure));
            }
        }
        boolean wantAsync = RegionScheduler.asyncModeWantedAtLevelHead();
        // Collapse at once: with async left running, the writer that tripped would go on writing across domains.
        if (FabroliaConfig.asyncFailClosedTripped && asyncActive) {
            LOGGER.error("[async-islands] FAIL-CLOSED containment: collapsing to SYNC now "
                    + "(this tick head) for {} — async stays refused for the rest of this session "
                    + "(a restart clears it).",
                    level.dimension().identifier());
        }
        if (wantAsync != asyncActive) {
            if (FabroliaConfig.asyncFailClosedTripped) {
                com.axalotl.fabrolia.common.config.OptimizationStatuses.refresh();
            }
            if (wantAsync) {
                if (level.getChunkSource() instanceof IslandChunkPassAccess chunkPass) {
                    chunkPass.fabrolia$publishWorldBorder();
                }
                asyncActive = true;
                RegionScheduler.updateAsyncLive();
                // Avoid running accumulated sync-mode shadow-clock backlog back to back.
                for (IslandRegistry.PIsland island : islandRegistry.islands()) island.clockRestartWanted = true;
                islandsDirty = true;   // force a rebuild -> domain (re)assignment pass
            } else {
                // Collapse every loaded container's island tag while the registry still holds the live islands: the
                // rebuild's rebase misses containers outside reassigned regions. Then run this tick's datapack
                // functions for entities that Main's tick tag skipped as island work.
                switchToWallUnderQuiesce();
                IslandFunctionHead.catchUpRetiredIslands(level);
            }
            LOGGER.info("[async-islands] {} for {} (applies this tick)",
                    wantAsync ? "ENABLED" : "DISABLED", level.dimension().identifier());
            if (wantAsync) {
                LOGGER.info("[async-islands] compatibility envelope: vanilla mechanics island-isolated by construction; "
                        + "A5 exact real players and audited Carpet fakes use their autonomous island owner "
                        + "when /fabrolia regions playerticks is enabled; unsupported player states fail per-player to Main; "
                        + "commands exactly-once "
                        + "(local=island cadence, global=fenced); mods writing across islands are detected "
                        + "(crossDOMAIN counter) and fail-stop; command-block minecarts + posless custom "
                        + "tickers run at world cadence.");
            }
        }
        // Shadow clocks advance in sync mode only; switchToWallUnderQuiesce above already drained live units.
        if (!asyncActive) {
            islandRegistry.advanceShadow(this, level.getGameTime());
        }
        globalDomain.epoch++;
    }

    /** ASYNC->SYNC switch under all-island quiesce: drains live units, flips {@code asyncActive} false,
     *  and translates container tags against each island's final L before releasing claims. */
    private void switchToWallUnderQuiesce() {
        boolean quiesced = quiesceAllIslands();
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                if (!currentThreadHoldsAllClaims()) {
                    throw new IllegalStateException(
                            "async OFF switch without every island claim of "
                                    + level.dimension().identifier());
                }
                asyncActive = false;
                RegionScheduler.updateAsyncLive();
                islandsDirty = true;
                TickDomains.collapseAllToWall(java.util.List.of(this));
            });
        } catch (Throwable primary) {
            failure = RegionScheduler.publishFatalAndSelectWinner(primary);
        }
        if (quiesced) {
            failure = releaseAllIslands(failure);
        }
        if (failure == null) {
            try {
                // Stop this tick head if a peer winner published during claim release.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable completionFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(completionFailure);
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
        }
    }

    /** Connected component of populated regions, at least {@link #ISLAND_BFS_RADIUS} empty cells from any other: no
     *  single-tick effect chain bridges that, and a cell loaded mid-tick is adjacent to at most one island. */
    public record Island(int id, ArrayList<Region> members, long entityLoad) {}

    /** Island BFS joins populated cells within this Chebyshev cell distance (>= RADIUS empty cells between islands). */
    public static final int ISLAND_BFS_RADIUS = 2;

    private volatile boolean islandsDirty = true;

    /** Any thread: request a topology rebuild at the next level tick head. */
    void requestCouplingRebuild() {
        islandsDirty = true;
    }

    /** Any thread: stop further units for {@code island} and replace it on Main's clock at the next rebuild. */
    void requestClockRestart(IslandRegistry.PIsland island) {
        island.clockRestartWanted = true;
        islandsDirty = true;
    }

    boolean topologyRebuildPending() {
        return islandsDirty;
    }

    /** Completed topology rebuilds (Main writes, any thread reads; releases frontier-held islands). */
    volatile long topologyRebuilds;
    private volatile List<Island> islands = List.of();

    /** Max ticks lazy topology drift (depopulated core cells or region-map growth) waits before a rebuild. */
    static final int LAZY_TOPOLOGY_TICKS = 100;

    /** Region-map growth since last rebuild that makes a lazy refresh due. */
    static final int LAZY_REGION_GROWTH = 256;

    /** Committed core cells that dropped to 0 full chunks since the last rebuild (Main-only). Over-approximating
     *  the island preserves all separation/halo invariants, and repopulating cancels the drift without quiesce. */
    private final LongOpenHashSet lazyDepopulatedCells = new LongOpenHashSet();

    /** Main thread: rebuild body is between its BFS population read and the committed snapshot. */
    private boolean topologyRebuildInFlight;
    private ArrayList<IslandRegistry.PIsland.StampedEvent> topologyBlockEvents;
    private long lastTopologyRebuildGameTime;
    private int regionCountAtLastRebuild;

    /** Populated global-lane cells that may still hold scheduled work (Main-only: FULL-status seam produces,
     *  block/fluid LevelTicks consume and lazily prune adopted cells). */
    private final LongOpenHashSet scheduledTickDiscoveryCells = new LongOpenHashSet();

    /** Main thread: record FULL chunk load/unload and mark topology dirty on 0 <-> 1 cell transitions. */
    public void onChunkFullTransition(long packedChunkPos, boolean nowFull, LevelChunk chunk) {
        // Fail closed if called off-main before touching plain fastutil sets.
        scheduledTickDiscoveryCellsMainThread("chunk population transition");
        Region r = regionizer.regionForGridKey(regionizer.grid.keyFor(packedChunkPos));
        Region.FullChunkTransition transition = r.applyFullChunkTransition(packedChunkPos, nowFull);
        if (transition == Region.FullChunkTransition.POPULATION_BOUNDARY) {
            if (nowFull) {
                scheduledTickDiscoveryCells.add(r.gridKey);
            } else {
                scheduledTickDiscoveryCells.remove(r.gridKey);
            }
            notePopulationBoundary(r.gridKey, nowFull);
        }
    }

    /** Main thread: defer committed core-cell depopulation as lazy drift in async mode; rebuild eagerly
     *  for non-core cells, in-flight rebuilds, or sync mode (where wall eviction reclaims idle regions). */
    private void notePopulationBoundary(long cell, boolean nowFull) {
        if (topologyRebuildInFlight || !(asyncActive || domainsIslandized)
                || islandRegistry.byCell(cell) == null) {
            islandsDirty = true;
            return;
        }
        if (nowFull) {
            lazyDepopulatedCells.remove(cell);
        } else {
            lazyDepopulatedCells.add(cell);
        }
    }

    private boolean lazyTopologyRefreshDue() {
        boolean pending = !lazyDepopulatedCells.isEmpty()
                || (asyncActive && regionizer.regionCount() - regionCountAtLastRebuild >= LAZY_REGION_GROWTH);
        return pending && level.getGameTime() - lastTopologyRebuildGameTime >= LAZY_TOPOLOGY_TICKS;
    }

    /** Main-only mutable view used by physical LevelTicks slots. */
    LongOpenHashSet scheduledTickDiscoveryCellsMainThread(String operation) {
        MinecraftServer server = level.getServer();
        Thread expected = server == null ? null : server.getRunningThread();
        Thread current = Thread.currentThread();
        if (expected != null && current == expected) {
            return scheduledTickDiscoveryCells;
        }
        throw new IllegalStateException("scheduled-tick cell index " + operation
                + " off main: current=" + current.getName()
                + " expected=" + (expected == null ? "<missing>" : expected.getName())
                + " level=" + level.dimension().identifier());
    }

    public List<Island> islands() { return islands; }

    /** Main-only gridKey -> islandId lookup (core + 8 neighbors; -1 = global lane), rebuilt with {@link #islands}. */
    private final Long2IntOpenHashMap gridToIsland = new Long2IntOpenHashMap(512);
    { gridToIsland.defaultReturnValue(-1); }

    /** Immutable cell -> domain snapshot (core + 1-cell halo) published at rebuild for off-worker region creation. */
    private volatile Long2ObjectOpenHashMap<EpochDomain> cellDomainSnapshot;

    /** Committed core+halo ownership cut for arrival routing (immutable map; shared with topology admission). Not
     *  {@link #asyncActive}: OFF may be requested while the old island units still run. */
    Long2ObjectMap<EpochDomain> arrivalOwnerSnapshot() {
        return cellDomainSnapshot;
    }

    /** Persistent island identities and shadow clocks (Main-only). */
    public final IslandRegistry islandRegistry = new IslandRegistry();
    /** NeoForge fresh block entities for global-lane chunks, loaded at Main's {@code tickBlockEntities} head. */
    final ConcurrentLinkedQueue<BlockEntity> freshBlockEntities = FreshBlockEntities.newQueue();

    public IslandRegistry islandRegistry() { return islandRegistry; }

    // Scheduled-tick plumbing written by Main's LevelTicks.tick and read by island unit coordinators.
    volatile Object blockTicksAccess;
    volatile Object fluidTicksAccess;
    volatile BiConsumer<?, ?> blockTicker;
    volatile BiConsumer<?, ?> fluidTicker;
    /** Temporal-control sessions (rate overrides and sprint obligations), lineage-mapped by cell set. */
    public final List<TemporalControl.Session> temporalSessions = new CopyOnWriteArrayList<>();

    /** Players with a {@link RegionScheduler.PetMiss}. Written under its own monitor, read without. */
    final List<AsyncIslandPlayerTicks.PlayerState> petMisses = new CopyOnWriteArrayList<>();

    /** Once per server tick: a player who has left must not stay in the list. */
    void forgetOldPetMisses() {
        if (petMisses.isEmpty()) return;
        long now = MainClock.tick();
        synchronized (petMisses) {
            petMisses.removeIf(state -> {
                var miss = state.petMiss;
                return miss == null || miss.runtime() != this || Long.compareUnsigned(now - miss.main(), 1) > 0;
            });
        }
    }

    final AtomicInteger blockTickBudget = new AtomicInteger();
    final AtomicInteger fluidTickBudget = new AtomicInteger();

    /** Global mob-cap aggregate across islands and Main's remainder lane. */
    public final SpawnCapLanes spawnCapLanes = new SpawnCapLanes();

    /** Main-only: true when {@code r} is ticked by its island unit rather than Main's global lane. */
    public boolean islandOwned(Region r) {
        if (!asyncActive) return false;
        EpochDomain d = r.domain;
        return d != null && d.owner != null;
    }

    private final ArrayList<IslandRegistry.PIsland> quiescedIslands = new ArrayList<>();
    /** Immutable publication that Main owns an exclusive window over every island in this level
     *  (never published on mere fence intent; checked by {@link #currentThreadHoldsAllClaims()}). */
    private static final class MainAllClaimsOwnership {
        final Object receipt;
        final Thread owner;
        final boolean globalFence;

        MainAllClaimsOwnership(Object receipt, Thread owner, boolean globalFence) {
            this.receipt = receipt;
            this.owner = owner;
            this.globalFence = globalFence;
        }
    }

    /** Read off-main by packet/save/pacing paths; published via one volatile edge. */
    private volatile MainAllClaimsOwnership mainAllClaimsOwnership;

    /** Global-fence acquisition intent: stops autonomous successor publication but grants no ownership. */
    private volatile Object globalFenceIntent;

    /** Receipt owned by this level's local save/topology quiesce (Main-only). */
    private Object localAllClaimsReceipt;

    /** Striped read/write admission cut for tracker ownership routing (write side only publishes/retires the
     *  receipt without taking tracker monitors, avoiding tracker -> read-admission inversion). */
    private final TrackingTopologyAdmissionGate trackingTopologyAdmission =
            new TrackingTopologyAdmissionGate();

    /** Immutable identity of one tracker snapshot -> retirement -> reroute transaction. */
    static final class TrackingTopologyTransitionReceipt {
        final RegionizedServer runtime;
        final Object allClaimsReceipt;
        final Thread owner;
        final TrackerTopologySnapshot<IslandTrackedEntityAccess, IslandRegistry.PIsland> cadences;

        TrackingTopologyTransitionReceipt(
                RegionizedServer runtime, Object allClaimsReceipt, Thread owner,
                TrackerTopologySnapshot<IslandTrackedEntityAccess, IslandRegistry.PIsland> cadences) {
            this.runtime = runtime;
            this.allClaimsReceipt = allClaimsReceipt;
            this.owner = owner;
            this.cadences = cadences;
        }
    }

    private volatile TrackingTopologyTransitionReceipt trackingTopologyTransition;

    /** Server-wide admission fence for global-sprint boundaries; read under unitAdmissionLock. */
    volatile boolean globalSprintAdmissionFenced;
    private volatile Object globalSprintAdmissionFenceOwner;

    public boolean mainHoldsAllClaims() {
        return mainAllClaimsOwnership != null;
    }

    /** Acquisition intent or acquired all-claims window (for pacer/completion admission only). */
    boolean mainClaimsFenceActive() {
        return globalFenceIntent != null || mainAllClaimsOwnership != null;
    }

    /** Rendezvous token for a coordinator parking at a command-result boundary (grants no ownership). */
    Object globalFenceIntentReceipt() {
        return globalFenceIntent;
    }

    boolean globalFenceIntentMatches(Object receipt) {
        return receipt != null && globalFenceIntent == receipt;
    }

    /** True only when the calling thread itself owns the active all-claims window (skip-claim authority). */
    public boolean currentThreadHoldsAllClaims() {
        MainAllClaimsOwnership ownership = mainAllClaimsOwnership;
        return ownership != null && ownership.owner == Thread.currentThread();
    }

    /** True while the current worker coordinates a claimed unit of this level: a topology transition needs every
     *  island claim, so none can open. A helper, a foreign level or a detached continuation gets no exemption. */
    boolean unitPinsTrackingTopology() {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return false;
        EpochDomain domain = worker.currentDomain;
        IslandRegistry.PIsland unit = domain == null ? null : domain.owner;
        return unit != null && unit.domain == domain && unit.domainLevel() == level
                && unit.claimHolder == worker && unit.unitClaim.get() && !unit.retired
                && trackingTopologyTransition == null;
    }

    /** Enter/exit a tracker-routing decision so topology receipt publication drains in-flight decisions. */
    void enterTrackingTopologyRouting() {
        trackingTopologyAdmission.readLock();
    }

    void exitTrackingTopologyRouting() {
        trackingTopologyAdmission.readUnlock();
    }

    /** Physical Main opens/closes every transition, so reading on Main needs no routing admission. */
    boolean trackingTopologyTransitionOpenOnMain() {
        return trackingTopologyTransition != null;
    }

    /** /tick freeze: island units do not run, so Main flushes idle islands' tracker tails here before
     *  vanilla's sendEntityChanges pass under a non-blocking claim. Physical Main, level tail. */
    public void publishFrozenIslandTracking() {
        if (!asyncActive || level.tickRateManager().runsNormally()) return;
        for (IslandRegistry.PIsland island : new ArrayList<>(islandRegistry.islands())) {
            if (island.pendingEntityUpdates.isEmpty()) continue;
            if (currentThreadHoldsAllClaims() || IslandCommands.mainHolds(island)) {
                IslandEntityTracking.flushFrozen(this, island);
                continue;
            }
            if (island.submitQueued.get()
                    || !IslandCommands.tryMainClaim(island, "frozenTracking")) continue;
            Throwable failure = null;
            try {
                IslandEntityTracking.flushFrozen(this, island);
            } catch (Throwable thrown) {
                failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            }
            try {
                IslandCommands.mainRelease(island);
            } catch (Throwable cleanup) {
                failure = RegionScheduler.publishFatalAndSelectWinner(
                        FailStops.mergeFailure(failure, cleanup));
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }
    }

    TrackingTopologyTransitionReceipt trackingTopologyTransitionReceipt() {
        TrackingTopologyTransitionReceipt receipt = trackingTopologyTransition;
        if (receipt != null
                && trackingTopologyAdmission.getReadHoldCount() == 0
                && !(receipt.owner == Thread.currentThread() && currentThreadHoldsAllClaims())) {
            throw new IllegalStateException("tracking topology receipt observed without routing admission");
        }
        return receipt;
    }

    /** Publish the snapshot/retirement transaction under exact physical-Main all-claims ownership;
     *  the write lock drains pre-publication routers so subsequent routers observe the receipt. */
    private TrackingTopologyTransitionReceipt beginTrackingTopologyTransition() {
        MainAllClaimsOwnership claims = mainAllClaimsOwnership;
        if (claims == null || claims.owner != Thread.currentThread()
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(level.getServer())) {
            throw new IllegalStateException(
                    "tracking topology transition without exact physical-Main all-claims ownership");
        }
        if (trackingTopologyAdmission.getReadHoldCount() != 0) {
            throw new IllegalStateException(
                    "tracking topology transition attempted a read-to-write upgrade");
        }
        trackingTopologyAdmission.writeLock();
        try {
            if (mainAllClaimsOwnership != claims) {
                throw new IllegalStateException("tracking topology transition lost its all-claims receipt");
            }
            if (trackingTopologyTransition != null) {
                throw new IllegalStateException("tracking topology transition already active");
            }
            TrackingTopologyTransitionReceipt receipt = new TrackingTopologyTransitionReceipt(
                    this, claims.receipt, claims.owner,
                    TrackerTopologySnapshot.capture(islandRegistry.islands(), island -> island.pendingEntityUpdates));
            trackingTopologyTransition = receipt;
            return receipt;
        } finally {
            trackingTopologyAdmission.writeUnlock();
        }
    }

    /** Compare-clear after every snapshotted tracker reroutes; write lock drains transition-time routers first. */
    private void completeTrackingTopologyTransition(TrackingTopologyTransitionReceipt receipt) {
        if (receipt == null) {
            throw new IllegalStateException("tracking topology transition completion lost its receipt");
        }
        if (trackingTopologyAdmission.getReadHoldCount() != 0) {
            throw new IllegalStateException("tracking topology completion attempted a read-to-write upgrade");
        }
        trackingTopologyAdmission.writeLock();
        try {
            MainAllClaimsOwnership claims = mainAllClaimsOwnership;
            if (trackingTopologyTransition != receipt
                    || receipt.runtime != this
                    || receipt.owner != Thread.currentThread()
                    || claims == null
                    || claims.owner != receipt.owner
                    || claims.receipt != receipt.allClaimsReceipt) {
                throw new IllegalStateException(
                        "tracking topology transition cleanup refused a stale or foreign receipt");
            }
            trackingTopologyTransition = null;
        } finally {
            trackingTopologyAdmission.writeUnlock();
        }
    }

    /** True if the current thread owns a local (non-global-fence) all-claims window. */
    boolean currentThreadHoldsLocalAllClaims() {
        MainAllClaimsOwnership ownership = mainAllClaimsOwnership;
        return ownership != null && !ownership.globalFence && ownership.owner == Thread.currentThread();
    }

    /** Entity join listeners may fence the world, so they must see this claim as Main's own. */
    static void publishFrozenArrivals(IslandRegistry.PIsland island) {
        if (!IslandCommands.tryMainClaim(island, "frozen-arrival")) return;
        try {
            // A queued Nether transfer still has priority over this publication.
            synchronized (island.unitAdmissionLock) {
                if (NetherPortalTransfers.blocksAutonomousUnit(island)) return;
            }
            CrossDimArrivals.publishIsland(island);
        } finally {
            IslandCommands.mainRelease(island);
        }
    }

    void installGlobalFenceIntent(Object receipt) {
        if (receipt == null) throw new NullPointerException("receipt");
        if (globalFenceIntent != null) {
            throw new IllegalStateException("level already has a global-fence acquisition intent");
        }
        if (mainAllClaimsOwnership != null) {
            throw new IllegalStateException("global-fence intent attempted over an owned all-claims window");
        }
        globalFenceIntent = receipt;
    }

    void clearGlobalFenceIntent(Object receipt) {
        Object current = globalFenceIntent;
        if (current == null) return;
        if (current != receipt) {
            throw new IllegalStateException("global-fence intent cleanup refused a foreign receipt");
        }
        globalFenceIntent = null;
    }

    void publishGlobalAllClaimsOwnership(Object receipt) {
        publishAllClaimsOwnership(receipt, true);
    }

    void clearGlobalAllClaimsOwnership(Object receipt) {
        clearAllClaimsOwnership(receipt, true);
    }

    private void publishLocalAllClaimsOwnership(Object receipt) {
        publishAllClaimsOwnership(receipt, false);
    }

    private void clearLocalAllClaimsOwnership(Object receipt) {
        clearAllClaimsOwnership(receipt, false);
    }

    private void publishAllClaimsOwnership(Object receipt, boolean global) {
        if (receipt == null) throw new NullPointerException("receipt");
        if (mainAllClaimsOwnership != null) {
            throw new IllegalStateException("all-claims ownership already published for level");
        }
        if (global && globalFenceIntent != receipt) {
            throw new IllegalStateException("global all-claims ownership lost its acquisition intent");
        }
        mainAllClaimsOwnership = new MainAllClaimsOwnership(receipt, Thread.currentThread(), global);
    }

    private void clearAllClaimsOwnership(Object receipt, boolean global) {
        MainAllClaimsOwnership ownership = mainAllClaimsOwnership;
        if (ownership == null) return;
        if (ownership.receipt != receipt || ownership.globalFence != global) {
            throw new IllegalStateException("all-claims cleanup refused a foreign receipt");
        }
        if (ownership.owner != Thread.currentThread()) {
            throw new IllegalStateException("all-claims cleanup entered on a non-owner thread");
        }
        mainAllClaimsOwnership = null;
    }

    private long lastQuiesceWarnNanos;

    public boolean quiesceAllIslands() {
        boolean took = false;
        Throwable failure = null;
        long q0 = System.nanoTime();
        // Allocate the ownership receipt before the first claim CAS so OOM is pre-acquisition.
        Object receipt = new Object();
        try {
            took = quiesceAllIslandsInner(receipt);
            long dt = System.nanoTime() - q0;
            if (took && dt > 100_000_000L && q0 - lastQuiesceWarnNanos > 10_000_000_000L) {
                lastQuiesceWarnNanos = q0;
                LOGGER.warn("[async-islands] save/topology quiesce took {} ms on {} — an island's units are long; "
                                + "check /fabrolia regions islands for the overloaded island",
                        dt / 1_000_000, level.dimension().identifier());
            }
        } catch (Throwable primary) {
            failure = RegionScheduler.publishFatalAndSelectWinner(primary);
        }
        if (failure != null) {
            failure = releaseAllIslands(failure);
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
        }
        return took;
    }

    private boolean quiesceAllIslandsInner(Object receipt) {
        // Reentrancy (e.g. save-all inside a command fence): outer window already holds all claims.
        if (mainHoldsAllClaims()) {
            if (!currentThreadHoldsAllClaims()) {
                throw new IllegalStateException("all-island quiesce attempted to borrow a foreign owner");
            }
            return false;
        }
        IslandRegistry.PIsland current = null;
        boolean currentClaimed = false;
        AllIslandClaimIntents intentIslands = null;
        Throwable failure = null;
        try {
            retry:
            while (true) {
                // Fence all islands first so in-flight tails drain in parallel instead of chaining serially.
                intentIslands = publishAllIslandClaimIntents(islandRegistry.islands());
                for (IslandRegistry.PIsland p : intentIslands.islands) {
                    if (IslandCommands.mainHolds(p)) continue;
                    current = p;
                    currentClaimed = false;
                    long spinStart = System.nanoTime();
                    int stuckReports = 0;
                    List<IslandRegistry.PIsland> held = null;
                    while (!p.unitClaim.compareAndSet(false, true)) {
                        if (System.nanoTime() - spinStart > 5_000_000_000L) {
                            spinStart = System.nanoTime();
                            stuckReports++;
                            LOGGER.error("[async-islands] quiesce stuck {}x5s (tasks={} L={} asyncActive={}) — retained-claim forensics: {}",
                                    stuckReports, p.pendingIslandTasks.size(),
                                    p.logicalTick, asyncActive, IslandCommands.claimForensics(p));
                            if (stuckReports >= 3 && !asyncActive && !p.hasRoutedWaiter()) {
                                throw new IllegalStateException(
                                        "island claim remained held after forensic threshold: "
                                                + IslandCommands.claimForensics(p));
                            }
                        }
                        IslandRegistry.PIsland orderPark = p.playerOrderPark();
                        // A unit parked on a routed command keeps its claim until Main runs the batch: release ours,
                        // run it, and retry, since topology and save need the unit to finish, not only to park.
                        if (p.hasRoutedWaiter()
                                || (orderPark != null && IslandCommands.hasRoutedPending())) {
                            Throwable retryFailure = clearAllIslandClaimIntents(intentIslands, null);
                            intentIslands = null;
                            retryFailure = releaseAllIslands(retryFailure);
                            if (retryFailure != null) {
                                FailStops.<RuntimeException>rethrow(
                                        RegionScheduler.publishFatalAndSelectWinner(retryFailure));
                            }
                            IslandCommands.drainRoutedBatch();
                            continue retry;
                        }
                        if (orderPark != null) {
                            // Parked for player order waiting on observers blocked by our intents:
                            // drop intents and claims, let observers progress until the park ends, retry.
                            Throwable retryFailure = clearAllIslandClaimIntents(intentIslands, null);
                            intentIslands = null;
                            retryFailure = releaseAllIslands(retryFailure);
                            if (retryFailure != null) {
                                FailStops.<RuntimeException>rethrow(
                                        RegionScheduler.publishFatalAndSelectWinner(retryFailure));
                            }
                            PlayerTickOrder.awaitParkForMain(orderPark, true);
                            continue retry;
                        }
                        if (held == null) held = quiescedIslands.isEmpty() ? List.of() : List.copyOf(quiescedIslands);
                        // A chunk task may need an island this loop holds already (a raider load or a mod command).
                        IslandCommands.holding(held, IslandCommands::drainMainChunkServices);
                        if (quiescedIslands.size() < held.size()) {
                            Throwable retryFailure = clearAllIslandClaimIntents(intentIslands, null);
                            intentIslands = null;
                            retryFailure = releaseAllIslands(retryFailure);
                            if (retryFailure != null) {
                                FailStops.<RuntimeException>rethrow(
                                        RegionScheduler.publishFatalAndSelectWinner(retryFailure));
                            }
                            continue retry;
                        }
                        LockSupport.parkNanos(20_000L);
                    }
                    currentClaimed = true;
                    p.noteClaim("quiesceAll");
                    quiescedIslands.add(p);
                    currentClaimed = false;
                    current = null;
                }
                Throwable intentCleanupFailure = clearAllIslandClaimIntents(intentIslands, null);
                intentIslands = null;
                if (intentCleanupFailure != null) {
                    FailStops.<RuntimeException>rethrow(
                            RegionScheduler.publishFatalAndSelectWinner(intentCleanupFailure));
                }
                break;
            }
        } catch (Throwable primary) {
            failure = RegionScheduler.publishFatalAndSelectWinner(primary);
        }
        if (failure != null) {
            // Restore intents before releasing the unregistered current claim and the registered list.
            failure = clearAllIslandClaimIntents(intentIslands, failure);
            intentIslands = null;
            if (currentClaimed && current != null) {
                failure = releaseIslandClaim(current, failure);
            }
            failure = releaseAllIslands(failure);
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
        }
        if (localAllClaimsReceipt != null) {
            throw new IllegalStateException("local all-island ownership receipt already active");
        }
        localAllClaimsReceipt = receipt;
        try {
            publishLocalAllClaimsOwnership(receipt);
        } catch (Throwable publicationFailure) {
            localAllClaimsReceipt = null;
            FailStops.<RuntimeException>rethrow(publicationFailure);
        }
        return true;
    }

    private static final class AllIslandClaimIntents {
        final ArrayList<IslandRegistry.PIsland> islands;
        int publishedCount;

        AllIslandClaimIntents(Collection<IslandRegistry.PIsland> islands) {
            this.islands = new ArrayList<>(islands);
        }
    }

    private static AllIslandClaimIntents publishAllIslandClaimIntents(
            Collection<IslandRegistry.PIsland> islands) {
        AllIslandClaimIntents snapshot = new AllIslandClaimIntents(islands);
        try {
            for (int i = 0, n = snapshot.islands.size(); i < n; i++) {
                IslandRegistry.PIsland island = snapshot.islands.get(i);
                island.announceClaimInterest();
                snapshot.publishedCount = i + 1;
            }
            return snapshot;
        } catch (Throwable primary) {
            Throwable failure = RegionScheduler.publishFatalAndSelectWinner(primary);
            failure = clearAllIslandClaimIntents(snapshot, failure);
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
            throw new AssertionError("unreachable");
        }
    }

    /** Idempotent cleanup of published intents; merges cleanup failures behind {@code primary}. */
    private static Throwable clearAllIslandClaimIntents(AllIslandClaimIntents snapshot, Throwable primary) {
        Throwable failure = primary;
        if (snapshot == null) return failure;
        int count = snapshot.publishedCount;
        snapshot.publishedCount = 0;
        for (int i = count - 1; i >= 0; i--) {
            try {
                snapshot.islands.get(i).withdrawClaimInterest();
            } catch (Throwable cleanup) {
                failure = publishCleanupFailure(failure, cleanup);
            }
        }
        return failure;
    }

    public void releaseAllIslands() {
        Throwable failure = releaseAllIslands(null);
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
        }
    }

    public Throwable releaseAllIslands(Throwable primary) {
        Throwable failure = primary != null && RegionScheduler.isActive()
                ? RegionScheduler.publishFatalAndSelectWinner(primary)
                : primary;
        Object receipt = localAllClaimsReceipt;
        if (receipt != null) {
            try {
                // Revoke skip-claim authority before releasing the first physical claim.
                clearLocalAllClaimsOwnership(receipt);
            } catch (Throwable cleanup) {
                failure = publishCleanupFailure(failure, cleanup);
            }
            localAllClaimsReceipt = null;
        }
        for (int i = 0, n = quiescedIslands.size(); i < n; i++) {
            IslandRegistry.PIsland island;
            try {
                island = quiescedIslands.get(i);
            } catch (Throwable cleanup) {
                failure = publishCleanupFailure(failure, cleanup);
                continue;
            }
            failure = releaseIslandClaim(island, failure);
        }
        try {
            quiescedIslands.clear();
        } catch (Throwable cleanup) {
            failure = publishCleanupFailure(failure, cleanup);
        }
        return failure;
    }

    private static Throwable releaseIslandClaim(IslandRegistry.PIsland island, Throwable primary) {
        Throwable failure = primary;
        try {
            island.clearClaim();
        } catch (Throwable cleanup) {
            failure = publishCleanupFailure(failure, cleanup);
        }
        try {
            island.releaseClaim();
        } catch (Throwable cleanup) {
            failure = publishCleanupFailure(failure, cleanup);
        }
        return failure;
    }

    private static Throwable publishCleanupFailure(Throwable primary, Throwable cleanup) {
        return RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailureCapped(primary, cleanup));
    }

    /** Main-thread shutdown boundary: collapse an async level to wall-domain before final worker drain. */
    void prepareForSchedulerStop() {
        if (!asyncActive && !domainsIslandized) return;
        endIslands();
        if (asyncActive || domainsIslandized || mainHoldsAllClaims()) {
            throw new IllegalStateException("async level did not reach the shutdown wall-domain boundary: "
                    + level.dimension().identifier());
        }
    }

    /** Physical Main: stop all island units of this level until a later tick head re-enables async. */
    void endIslands() {
        if (!asyncActive && !domainsIslandized) return;
        // A unit admitted before the stop may still schedule ticks on its island's clock.
        if (asyncActive) switchToWallUnderQuiesce();
        islandsDirty = true;
        rebuildIslandsIfDirty();
    }

    /** Physical Main: this level had a tick head since the last {@link #ticksRemoved}. */
    private boolean tickedSinceCheck;
    /** Physical Main: the server had this level at a check, or before this runtime was made. */
    boolean registered;
    private int ticksRemoved;
    /** Physical Main: the loader announced this level is unloading, with no tick since. */
    boolean unloadAnnounced;

    /** Physical Main, once per server tick: consecutive ticks this level was absent from the server and unticked.
     *  A level that a mod ticks itself, or still prepares, does not count as removed. */
    int ticksRemoved(MinecraftServer server) {
        boolean present = server.getLevel(level.dimension()) == level;
        registered |= present;
        boolean removed = registered && !present && !tickedSinceCheck;
        tickedSinceCheck = false;
        return ticksRemoved = removed ? ticksRemoved + 1 : 0;
    }

    /** Physical Main, for a removed level whose islands ended: true when no worker work remains and the loader
     *  announced the unload or no chunk is loaded. A mod could give a paused level back, and a new runtime would
     *  not know its chunks. */
    boolean disposable() {
        for (IslandRegistry.PIsland island : islandRegistry.identitySnapshot()) {
            if (island.unitClaim.get()) return false;
        }
        for (Region region : regionizer.snapshot()) {
            if (!unloadAnnounced && region.fullChunkCount.get() != 0) return false;
            synchronized (region.admissionLock) {
                if (!region.queue().isEmpty() || region.hasClaimOrDoneSeal()
                        || region.activeClaimTransactions() != 0 || region.claimRebaseClosed()) return false;
            }
        }
        return true;
    }

    /** Domain-scoped liveness backstop run by an idle coordinator waiting on its barrier; sweeps members and
     *  same-domain neighbors (including mid-dispatch fresh cells with stale doneEpoch) via ColorGate. */
    int healIslandBarrier(List<Region> members, EpochDomain d) {
        RegionScheduler.throwWorkerFailureIfAny();
        long epoch = d.epoch;
        if (d.dispatchedEpoch != epoch) return 0;
        for (int i = 0, n = members.size(); i < n; i++) {
            RegionScheduler.throwWorkerFailureIfAny();
            Region r = members.get(i);
            if (r.state() != RegionState.ACTIVE) continue;
            ColorGate.tryMarkDone(r, this);
        }
        ThreadedRegionizer reg = regionizer;
        for (int i = 0, n = members.size(); i < n; i++) {
            RegionScheduler.throwWorkerFailureIfAny();
            Region m = members.get(i);
            int rx = (int) m.gridKey;
            int rz = (int) (m.gridKey >>> 32);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    RegionScheduler.throwWorkerFailureIfAny();
                    if (dx == 0 && dz == 0) continue;
                    Region nb = reg.peekByGridKey(
                            ((rx + dx) & 0xFFFFFFFFL) | (((long) (rz + dz) & 0xFFFFFFFFL) << 32));
                    if (nb != null && nb.domain == d && nb.state() == RegionState.ACTIVE
                            && nb.doneEpoch < epoch) {
                        ColorGate.tryMarkDone(nb, this);
                    }
                }
            }
        }
        return 0;
    }

    /** Identity handle of this level's entity manager (mixin-side matching without a level field). */
    public Object entityManagerHandle() {
        return ((ServerLevelEntityManagerAccessor) level).fabrolia$entityManager();
    }

    /** Destination timeline owner (not execution authority); uses existing Regions or the creation snapshot. */
    public IslandRegistry.PIsland islandOwnerOfChunk(long packedChunkPos) {
        return islandOwnerOfCell(regionizer.grid.keyFor(packedChunkPos));
    }

    public IslandRegistry.PIsland islandOwnerOfCell(long gridKey) {
        Region r = regionizer.peekByGridKey(gridKey);
        if (r != null) {
            EpochDomain d = r.domain;
            return d != null ? d.owner : null;
        }
        var committed = cellDomainSnapshot;
        EpochDomain d = committed == null ? null : committed.get(gridKey);
        IslandRegistry.PIsland owner = d != null ? d.owner : null;
        return owner != null && !owner.retired && owner.domain == d ? owner : null;
    }

    /** Dead tickers collected by island BE passes (workers), drained into {@link #pendingBeSweep} on Main. */
    public final ConcurrentLinkedQueue<TickingBlockEntity> unitRemovedBes = new ConcurrentLinkedQueue<>();

    final Set<TickingBlockEntity> pendingBeSweep = new ReferenceOpenHashSet<>();

    /** Per-cell block-entity index (concurrent map + copy-on-write cell lists); a block entity never changes cell.
     *  Mutators (Main only) replace lists, so an island reads a stale but valid one: removed wrappers are skipped,
     *  late adds tick next unit. Readers sort keys explicitly. */
    volatile Long2ObjectConcurrentHashMap<BlockEntityTickerCell> beCells =
            new Long2ObjectConcurrentHashMap<>();
    final Long2ObjectConcurrentHashMap<Boolean> dirtyBeChunks = new Long2ObjectConcurrentHashMap<>();
    volatile boolean beChunkSkipping = true;
    volatile boolean beSleepSkipping = true;
    /** Registration sequence per live wrapper so cross-cell merges preserve vanilla registration order
     *  (required for same-tick moving-piston pairs straddling a cell seam). Pruned with {@link #beCellOf}. */
    private final Reference2LongOpenHashMap<TickingBlockEntity> beSeqOf = new Reference2LongOpenHashMap<>();
    private final Reference2ObjectOpenHashMap<TickingBlockEntity, LongArrayList> repeatedBeSequences =
            new Reference2ObjectOpenHashMap<>();
    { beSeqOf.defaultReturnValue(-1L); }
    private long beSeqCounter;

    public final Reference2LongOpenHashMap<TickingBlockEntity> beCellOf = new Reference2LongOpenHashMap<>();
    { beCellOf.defaultReturnValue(Long.MAX_VALUE); } // 0 is a real cell key
    private static final int MAX_PENDING_BE_ADDS = 65_536;
    private final BoundedPendingQueue<PendingBeAdd> pendingBeAdds =
            new BoundedPendingQueue<>(MAX_PENDING_BE_ADDS);
    /** False: rebuild the index from vanilla's ticker list, which stays authoritative. */
    public volatile boolean beCellsValid = false;

    record PendingBeAdd(TickingBlockEntity ticker, long cellKey, long admission) {}

    private long nextBeAdmission;
    private long foldedBeAdmission;
    /** Main only: live registrations not yet folded whose cell temporarily has no island. */
    private ArrayList<PendingBeAdd> ownerlessFreshBes;
    /** Rebuild callbacks register against the successor map, not a retiring owner. */
    private ArrayList<PendingBeAdd> topologyFreshBes;

    public long beCellKeyFor(BlockPos pos) {
        return regionizer.grid.keyFor(ChunkPos.pack(pos));
    }

    private static boolean fabroliaIsMainOnlyTicker(TickingBlockEntity t) {
        String type = t.getType();
        return "minecraft:test_block".equals(type) || "minecraft:test_instance_block".equals(type);
    }

    private long beTickerCell(TickingBlockEntity ticker) {
        if (fabroliaIsMainOnlyTicker(ticker)) return Long.MIN_VALUE;
        if (ticker instanceof BlockEntityTickerChunk anchored) {
            long chunk = anchored.fabrolia$tickerChunk();
            // A removed native wrapper may now report ZERO; its original chunk owns disposal.
            if (chunk != BlockEntityTickerChunk.LIVE_POSITION) return regionizer.grid.keyFor(chunk);
        }
        BlockPos pos = RegionScheduler.resolveBlockEntityTickerPosition(ticker);
        return pos == null ? Long.MIN_VALUE : beCellKeyFor(pos);
    }

    /** Any thread under the registration lock: capture position before removal/sleep can rebind the wrapper. */
    public void stashPendingBeAdd(TickingBlockEntity ticker) {
        long cell = beTickerCell(ticker);
        var receipt = new PendingBeAdd(ticker, cell, nextBeAdmission++);
        boolean pendingOverflow = pendingBeAdds.offer(receipt);
        if (pendingOverflow) beCellsValid = false;
        if (!asyncActive || cell == Long.MIN_VALUE) return;
        boolean claimed = currentThreadHoldsAllClaims();
        if (claimed && topologyFreshBes != null) {
            topologyFreshBes.add(receipt);
            return;
        }
        IslandRegistry.PIsland owner = islandOwnerOfCell(cell);
        if (owner == null) return;
        // A command on Main can still be part of the parked owner's current unit.
        if (Thread.currentThread() instanceof RegionWorkerThread worker) {
            Region cur = worker.currentRegion;
            EpochDomain domain = cur != null ? cur.domain : worker.currentDomain;
            if (domain != owner.domain) return;
        } else if (!claimed && !IslandCommands.mainHolds(owner)
                && !IslandCommands.mainFenceOwns(owner)) {
            return;
        }
        synchronized (owner.pendingUnitBes) {
            owner.pendingUnitBes.add(receipt);
        }
    }

    int pendingBeAddCount() {
        return pendingBeAdds.size();
    }

    /** Main, partition start: fold stashed registrations into the cell index (posless -> Long.MIN_VALUE). */
    void drainPendingBeAdds() {
        for (PendingBeAdd p : pendingBeAdds.drain()) {
            beIndexAdd(p.ticker, p.cellKey);
        }
        foldedBeAdmission = nextBeAdmission;
        pruneIndexedOwnerlessBes();
    }

    boolean beRegistrationFolded(PendingBeAdd receipt) {
        return receipt.admission < foldedBeAdmission;
    }

    void discardRemovedBeAdds(Set<TickingBlockEntity> removed) {
        pendingBeAdds.removeIf(p -> removed.contains(p.ticker));
    }

    void forgetBeSequences(TickingBlockEntity ticker) {
        beSeqOf.removeLong(ticker);
        repeatedBeSequences.remove(ticker);
    }

    /** Main, after vanilla BE fallback: drop derived index so removed wrappers are not retained. */
    void releaseBeIndexForVanillaFallback() {
        beCellsValid = false;
        pendingBeAdds.clear();
        ownerlessFreshBes = null;
        BlockEntityIndexRetention.clear(beCells, beSeqOf, beCellOf, pendingBeSweep, unitRemovedBes);
        dirtyBeChunks.clear();
        repeatedBeSequences.clear();
        beSeqCounter = 0;
    }

    /** Cold/frozen path: clear registration backlog when the next live pass will bulk-rebuild. */
    void discardPendingBeAdds() {
        pendingBeAdds.clear();
    }

    private void beIndexAdd(TickingBlockEntity t, long cellKey) {
        // Copy-on-write: sequence and ticker are published together.
        BlockEntityTickerCell list = beCells.get(cellKey);
        long sequence = appendBeSequence(t);
        long chunk = beTickerChunk(t, cellKey);
        BlockEntityTickerCell next = list == null
                ? BlockEntityTickerCell.singleton(chunk, t, sequence) : list.append(chunk, t, sequence);
        beCellOf.put(t, cellKey);
        beCells.put(cellKey, next);
    }

    private static long beTickerChunk(TickingBlockEntity ticker, long cellKey) {
        if (cellKey != Long.MIN_VALUE && ticker instanceof BlockEntityTickerChunk anchored) {
            return anchored.fabrolia$tickerChunk();
        }
        return BlockEntityTickerChunk.LIVE_POSITION;
    }

    void pruneAbsentDirtyBeChunks() {
        if (dirtyBeChunks.isEmpty()) return;
        for (var it = dirtyBeChunks.keySet().iterator(); it.hasNext(); ) {
            long chunk = it.nextLong();
            BlockEntityTickerCell cell = beCells.get(regionizer.grid.keyFor(chunk));
            if (cell == null || !cell.containsChunk(chunk)) dirtyBeChunks.remove(chunk);
        }
    }

    private long appendBeSequence(TickingBlockEntity ticker) {
        long sequence = beSeqCounter++;
        if (beSeqOf.putIfAbsent(ticker, sequence) != -1L) {
            // One wrapper with multiple ordinals cannot carry a deferred visit.
            if (ticker instanceof LithiumBlockEntityTickTime.Verified) beSleepSkipping = false;
            repeatedBeSequences.computeIfAbsent(ticker, ignored -> new LongArrayList(2)).add(sequence);
        }
        return sequence;
    }

    private long rebuildBeSequence(TickingBlockEntity ticker, Reference2IntOpenHashMap<TickingBlockEntity> repeats) {
        if (!beCellOf.containsKey(ticker)) {
            long first = beSeqOf.getLong(ticker);
            return first == -1L ? appendBeSequence(ticker) : first;
        }
        int occurrence = repeats.addTo(ticker, 1);
        LongArrayList earlier = repeatedBeSequences.get(ticker);
        return earlier != null && occurrence < earlier.size() ? earlier.getLong(occurrence) : appendBeSequence(ticker);
    }

    /**
     * Main: rebuild cell index from vanilla's list after pending flush. Resolve positions
     * via the stable registration stamp: a sleeping Lithium wrapper has no position, and filed as positionless it
     * would later tick on Main beside its island. The registration monitor excludes new adds meanwhile.
     */
    void rebuildBeCells(List<TickingBlockEntity> src) {
        var builders = new Long2ObjectOpenHashMap<BlockEntityTickerCell.Builder>();
        var nextCells = new Long2ObjectConcurrentHashMap<BlockEntityTickerCell>();
        var repeats = new Reference2IntOpenHashMap<TickingBlockEntity>();
        beCellOf.clear();
        pendingBeAdds.clear();
        for (int i = 0, m = src.size(); i < m; i++) {
            TickingBlockEntity t = src.get(i);
            long cellKey = beTickerCell(t);
            BlockEntityTickerCell.Builder cell = builders.get(cellKey);
            if (cell == null) {
                cell = new BlockEntityTickerCell.Builder();
                builders.put(cellKey, cell);
            }
            cell.add(beTickerChunk(t, cellKey), t, rebuildBeSequence(t, repeats));
            beCellOf.put(t, cellKey);
        }
        for (var entry : builders.long2ObjectEntrySet()) {
            long key = entry.getLongKey();
            nextCells.put(key, entry.getValue().build(beCells.get(key)));
        }
        beSeqOf.keySet().removeIf(t -> !beCellOf.containsKey(t));
        repeatedBeSequences.keySet().removeIf(t -> !beCellOf.containsKey(t));
        foldedBeAdmission = nextBeAdmission;
        beCells = nextCells;
        beCellsValid = true;
        pruneIndexedOwnerlessBes();
    }

    private void pruneIndexedOwnerlessBes() {
        if (ownerlessFreshBes == null) return;
        ownerlessFreshBes.removeIf(this::beRegistrationFolded);
        if (ownerlessFreshBes.isEmpty()) ownerlessFreshBes = null;
    }

    private void routeFreshBesAfterRebuild() {
        var moved = topologyFreshBes;
        topologyFreshBes = null;
        var orphaned = ownerlessFreshBes;
        ownerlessFreshBes = null;
        if (!asyncActive) return;
        if (orphaned != null) moved.addAll(orphaned);
        // Owner iteration, deferred placements and returning cells can interleave in registration order.
        if (moved.size() > 1) moved.sort((a, b) -> Long.compare(a.admission, b.admission));
        for (var receipt : moved) {
            if (receipt.ticker.isRemoved()) continue;
            IslandRegistry.PIsland owner = islandOwnerOfCell(receipt.cellKey);
            if (owner == null) {
                if (ownerlessFreshBes == null) ownerlessFreshBes = new ArrayList<>();
                ownerlessFreshBes.add(receipt);
            } else {
                synchronized (owner.pendingUnitBes) {
                    owner.pendingUnitBes.add(receipt);
                }
            }
        }
    }

    /** Rebuild-time grid cell -> islandId lookup (Main thread only). */
    public int islandForCell(long gridKey) {
        return gridToIsland.get(gridKey);
    }

    // 50 ms cached region snapshot for Main's liveness backstop (RegionScheduler.healColorGate).
    private List<Region> healSnapshot;
    private long healSnapshotNanos;

    public List<Region> healSnapshot(long now) {
        if (healSnapshot == null || now - healSnapshotNanos > 50_000_000L) {
            healSnapshot = regionizer.snapshot();
            healSnapshotNanos = now;
        }
        return healSnapshot;
    }

    /**
     * Main thread, level-tick head: BFS over populated cells (radius 2) when dirty
     * or lazy drift is due ({@link #LAZY_TOPOLOGY_TICKS}).
     */
    public void rebuildIslandsIfDirty() {
        if (!islandsDirty) {
            if (!lazyTopologyRefreshDue()) return;
            islandsDirty = true;
        }
        // Quiesce whenever units may be in flight (async ON or the ON->OFF collapse pass).
        boolean collapsingToWall = !asyncActive && domainsIslandized;
        boolean trackingTopologyRequired = asyncActive || domainsIslandized;
        boolean quiesced = trackingTopologyRequired && quiesceAllIslands();
        boolean[] committed = new boolean[1];
        TrackingTopologyTransitionReceipt[] trackingTransition = new TrackingTopologyTransitionReceipt[1];
        Throwable failure = null;
        try {
            // Claims give ownership, not protection from a concurrent failure: owner retirement, player handoff and
            // the whole rebuild are one admitted body.
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                if (trackingTopologyRequired) {
                    // Drain old-map tracker routing decisions before snapshotting or retiring owners.
                    trackingTransition[0] = beginTrackingTopologyTransition();
                }
                islandsDirty = false;
                topologyRebuilds++;
                lazyDepopulatedCells.clear();
                if (collapsingToWall) {
                    // Detach A5 players before retiring old island identities so listeners hand off to Main.
                    AsyncIslandPlayerTicks.clearIslands(this);
                }
                if (asyncActive && currentThreadHoldsAllClaims()) {
                    evictIdleGlobalRegionsAtQuiesce();
                }
                topologyFreshBes = new ArrayList<>();
                topologyRebuildInFlight = true;
                try {
                    rebuildIslandsBody();
                    if (topologyBlockEvents != null) IslandBlockEvents.restorePending(this, topologyBlockEvents);
                } finally {
                    topologyBlockEvents = null;
                    topologyRebuildInFlight = false;
                    topologyFreshBes = null;
                }
                lastTopologyRebuildGameTime = level.getGameTime();
                regionCountAtLastRebuild = regionizer.regionCount();
                if (trackingTransition[0] != null) {
                    completeTrackingTopologyTransition(trackingTransition[0]);
                }
                committed[0] = true;
            });
        } catch (Throwable primary) {
            failure = RegionScheduler.publishFatalAndSelectWinner(primary);
        }
        if (quiesced) {
            failure = releaseAllIslands(failure);
        }
        // Arm pacing only after quiesce claims are released and topology actually committed.
        if (failure == null && committed[0]) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
                RegionScheduler.runSuccessBodyIfHealthy(() -> TemporalControl.onTopologyCommitted(this));
            } catch (Throwable completionFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(completionFailure);
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
        }
    }

    private void reportSkippedBacklogs() {
        for (IslandRegistry.PIsland island : islandRegistry.islands()) {
            if (!island.clockRestartWanted || MainClock.ranAhead(island.logicalTick)) continue;
            LOGGER.warn("[async-islands] Can't keep up! Is the server overloaded? Skipping {} ticks of island '{}' in {}",
                    IslandMetrics.ticksBehind(this, island), IslandMetrics.label(this, island),
                    level.dimension().identifier());
        }
    }

    private void rebuildIslandsBody() {
        List<Region> regions = regionizer.snapshot();
        ArrayList<Region> populated = new ArrayList<>(regions.size());
        // Box-free local index of populated regions (single-threaded on Main).
        Long2ObjectOpenHashMap<Region> byGrid = new Long2ObjectOpenHashMap<>(regions.size() * 2);
        for (int i = 0, n = regions.size(); i < n; i++) {
            Region r = regions.get(i);
            if (r.state() == RegionState.ACTIVE && r.fullChunkCount.get() > 0) {
                populated.add(r);
                byGrid.put(r.gridKey, r);
            }
        }
        ArrayList<Island> result = new ArrayList<>();
        HashSet<Region> visited = new HashSet<>(populated.size() * 2);
        ArrayDeque<Region> frontier = new ArrayDeque<>();
        for (int i = 0, n = populated.size(); i < n; i++) {
            Region seed = populated.get(i);
            if (!visited.add(seed)) continue;
            int id = result.size();
            ArrayList<Region> members = new ArrayList<>(8);
            long load = 0;
            frontier.clear();
            frontier.add(seed);
            while (!frontier.isEmpty()) {
                Region cur = frontier.poll();
                members.add(cur);
                load += cur.entityCount.get();
                int rx = (int) cur.gridKey;
                int rz = (int) (cur.gridKey >>> 32);
                for (int dx = -ISLAND_BFS_RADIUS; dx <= ISLAND_BFS_RADIUS; dx++) {
                    for (int dz = -ISLAND_BFS_RADIUS; dz <= ISLAND_BFS_RADIUS; dz++) {
                        if (dx == 0 && dz == 0) continue;
                        long nKey = ((rx + dx) & 0xFFFFFFFFL) | (((long) (rz + dz) & 0xFFFFFFFFL) << 32);
                        Region nb = byGrid.get(nKey);
                        if (nb != null && visited.add(nb)) {
                            frontier.add(nb);
                        }
                    }
                }
            }
            result.add(new Island(id, members, load));
        }
        // Merge coupled islands into one before publishing ids.
        if (CouplingGroups.ENABLED) {
            ArrayList<Island> coupled = CouplingGroups.union(this, level, result);
            if (coupled != result) {
                result.clear();
                result.addAll(coupled);
            }
        }

        // Rebuild gridToIsland: own cells first, then 8-neighbour closure via putIfAbsent.
        gridToIsland.clear();
        for (int ii = 0, in = result.size(); ii < in; ii++) {
            Island isl = result.get(ii);
            List<Region> members = isl.members();
            for (int mi = 0, mn = members.size(); mi < mn; mi++) {
                gridToIsland.put(members.get(mi).gridKey, isl.id());
            }
        }
        for (int ii = 0, in = result.size(); ii < in; ii++) {
            Island isl = result.get(ii);
            List<Region> members = isl.members();
            for (int mi = 0, mn = members.size(); mi < mn; mi++) {
                long gk = members.get(mi).gridKey;
                int rx = (int) gk;
                int rz = (int) (gk >>> 32);
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dz == 0) continue;
                        long nKey = ((rx + dx) & 0xFFFFFFFFL) | (((long) (rz + dz) & 0xFFFFFFFFL) << 32);
                        gridToIsland.putIfAbsent(nKey, isl.id());
                    }
                }
            }
        }
        // Collect per-island carry-state before ownership changes; re-deliver to new owners below.
        // Deferred cross-region ops replay here under the rebuild quiesce rather than the claimless global queue.
        ArrayList<IslandRegistry.PIsland.StampedEvent> unstashedEvs = null;
        ArrayList<Runnable> unstashedOps = null;
        ArrayList<Long> unstashedSnapshotKeys = null;
        ArrayList<ChunkHolder> unstashedBlockUpdates = null;
        TrackingTopologyTransitionReceipt trackerTransition = trackingTopologyTransitionReceipt();
        TrackerTopologySnapshot<IslandTrackedEntityAccess, IslandRegistry.PIsland> trackerCadences =
                trackerTransition == null ? null : trackerTransition.cadences;
        // Snapshot pre-rebuild islands for post-commit arrival carry (applyRebuild removes retired ones).
        ArrayList<IslandRegistry.PIsland> arrivalCarryIslands = null;
        if (asyncActive || domainsIslandized) {
            arrivalCarryIslands = new ArrayList<>(islandRegistry.islands());
            for (IslandRegistry.PIsland p : islandRegistry.islands()) {
                var evs = p.takeAllStampedEvents(level.getGameTime());
                if (evs != null) {
                    if (unstashedEvs == null) unstashedEvs = evs;
                    else unstashedEvs.addAll(evs);
                }
                Runnable op;
                while ((op = p.domain.deferredOps.poll()) != null) {
                    if (unstashedOps == null) unstashedOps = new ArrayList<>();
                    unstashedOps.add(op);
                }
                p.takeFreshBes(topologyFreshBes);
                Long snapKey;
                while ((snapKey = p.pendingChunkSnapshots.poll()) != null) {
                    p.pendingSnapshotKeys.remove(snapKey);
                    if (unstashedSnapshotKeys == null) {
                        unstashedSnapshotKeys = new ArrayList<>();
                    }
                    unstashedSnapshotKeys.add(snapKey);
                }
                if (!p.pendingBlockUpdates.isEmpty()) {
                    if (unstashedBlockUpdates == null) unstashedBlockUpdates = new ArrayList<>();
                    unstashedBlockUpdates.addAll(p.pendingBlockUpdates);
                    p.pendingBlockUpdates.clear();
                }
            }
            if (unstashedEvs != null) {
                if (topologyBlockEvents == null) topologyBlockEvents = unstashedEvs;
                else topologyBlockEvents.addAll(unstashedEvs);
            }
            if (unstashedOps != null) replayIslandOpsUnderQuiesce(unstashedOps);
            for (IslandRegistry.PIsland p : arrivalCarryIslands) reindexBeforeSplit(p);
        }

        ArrayList<Region> topologyRebaseBatch = new ArrayList<>();
        Set<Region> topologyRebaseMembers = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable topologyDomainFailure = null;
        try {
        // Close claim transactions on the union of old and new island/halo cells before publishing. A region
        // creator already past the gate finishes first; a later one is found by the fixed-point passes below.
        regionizer.lockTopologyCreationWrite();
        try {
            List<Region> cutSnapshot = regionizer.snapshot();
            for (int i = 0, n = cutSnapshot.size(); i < n; i++) {
                Region r = cutSnapshot.get(i);
                EpochDomain oldDomain = r.domain;
                boolean oldIslandCell = oldDomain != null && oldDomain.owner != null;
                boolean newIslandCell = asyncActive && gridToIsland.get(r.gridKey) >= 0;
                if (oldIslandCell || newIslandCell) {
                    prepareTopologyCandidateCut(r, topologyRebaseBatch);
                    topologyRebaseMembers.add(r);
                }
            }
        } finally {
            regionizer.unlockTopologyCreationWrite();
        }
        // Release creation WRITE before waiting because a release-successor tail may create another Region.
        awaitPreparedDomainRebaseBatch(topologyRebaseBatch);

        // Only after every affected region transaction has retired.
        islands = result;
        if (domainsIslandized) reportSkippedBacklogs();
        long birthLead = BirthClock.leadTicks(level);
        islandRegistry.applyRebuild(result, level.getGameTime(), birthLead,
                BirthClock.firstDeadline(level, birthLead));

        if (asyncActive) {
            for (int ii = 0, in = result.size(); ii < in; ii++) {
                List<Region> members = result.get(ii).members();
                IslandRegistry.PIsland p = members.isEmpty()
                        ? null : islandRegistry.byCell(members.get(0).gridKey);
                if (p != null) p.bindTickDomain(level);
            }
            // 1-cell frontier halo around each island's core shares its domain so edge mechanics
            // (fluids, fire, pistons) stay in-domain. haloCells tracks all closure cells, present or not: a region
            // born in one later must get the unit's done stamp, or it blocks the core's color eligibility.
            for (IslandRegistry.PIsland p : islandRegistry.islands()) {
                p.haloCells.clear();
            }
            var cellDomains = new Long2ObjectOpenHashMap<EpochDomain>(gridToIsland.size() * 2);
            for (var e : gridToIsland.long2IntEntrySet()) {
                int id = e.getIntValue();
                if (id < 0 || id >= result.size()) continue;
                List<Region> hm = result.get(id).members();
                IslandRegistry.PIsland hp = hm.isEmpty() ? null : islandRegistry.byCell(hm.get(0).gridKey);
                if (hp != null && !hp.cells.contains(e.getLongKey())) {
                    hp.haloCells.add(e.getLongKey());
                }
                if (hp != null) cellDomains.put(e.getLongKey(), hp.domain);
            }
            applyPreparedTopologyTargets(topologyRebaseBatch, 0, cellDomains, true);
            completeTopologyDomainRebaseFixedPoint(topologyRebaseBatch, topologyRebaseMembers, cellDomains, true);
        } else if (domainsIslandized) {
            // ON->OFF collapse: return all regions to globalDomain and rebase scheduled ticks to wall time.
            applyPreparedTopologyTargets(topologyRebaseBatch, 0, null, false);
            completeTopologyDomainRebaseFixedPoint(topologyRebaseBatch, topologyRebaseMembers, null, false);
            for (IslandRegistry.PIsland p : islandRegistry.islands()) {
                p.haloCells.clear();
            }
        }
        } catch (Throwable domainFailure) {
            topologyDomainFailure = RegionScheduler.publishFatalAndSelectWinner(domainFailure);
        }
        topologyDomainFailure = finishDomainRebaseBatch(topologyRebaseBatch, topologyDomainFailure);
        if (topologyDomainFailure != null) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(topologyDomainFailure));
        }
        // Reroute arrivals AFTER applyRebuild sets retired=true and cellDomainSnapshot updates,
        // so racing cross-level routes either enqueue before this drain or observe retired under monitor.
        if (arrivalCarryIslands != null) {
            CommandShards.finishTopology(this, arrivalCarryIslands);
            for (int i = 0, n = arrivalCarryIslands.size(); i < n; i++) {
                CrossDimArrivals.reroute(this, arrivalCarryIslands.get(i));
            }
            RaidIslandDispatch.reassignAfterTopology(this, arrivalCarryIslands);
        }
        if (unstashedSnapshotKeys != null && asyncActive) {
            for (int i = 0, n = unstashedSnapshotKeys.size(); i < n; i++) {
                ChunkDelivery.requeueToCurrentOwner(this, unstashedSnapshotKeys.get(i));
            }
        }
        if (unstashedBlockUpdates != null && asyncActive) {
            for (int i = 0, n = unstashedBlockUpdates.size(); i < n; i++) {
                ChunkHolder holder = unstashedBlockUpdates.get(i);
                IslandRegistry.PIsland owner = islandOwnerOfChunk(holder.getPos().pack());
                if (owner != null && !owner.retired) owner.pendingBlockUpdates.add(holder);
            }
        }
        if (trackerCadences != null) {
            for (int i = 0, n = trackerCadences.size(); i < n; i++) {
                // Always detaches from the retired owner; with async off it does not attach again.
                IslandEntityTracking.reroute(this, trackerCadences.tracker(i));
            }
        }
        if (asyncActive) {
            TemporalControl.remap(this);
        }
        // To the new owner, whose unit of this tick then runs their onLoad.
        if (asyncActive) {
            FreshBlockEntities.carryAtRebuild(this);
        }
        OwedLight.carryAtRebuild(this);
        // Inside the rebuild quiesce so link/anchor writes on this level cannot race completing units; the partner
        // level's islands are touched only under a try-claim. Runs on the OFF collapse too, to drop the links.
        CrossDimLinks.onRebuild(this);
        routeFreshBesAfterRebuild();
    }

    /** A pet that teleported is listed where it came from until its next tick. After a split, both parts would run it. */
    private void reindexBeforeSplit(IslandRegistry.PIsland island) {
        var regions = new ArrayList<Region>();
        // A chunk that has just loaded lies in a halo cell until this rebuild.
        for (var cells = new IslandRegistry.DualLongIterator(island.cells.iterator(), island.haloCells.iterator()); cells.hasNext(); ) {
            Region region = regionizer.peekByGridKey(cells.nextLong());
            if (region != null) regions.add(region);
        }
        if (regions.stream().map(region -> gridToIsland.get(region.gridKey)).distinct().count() < 2) return;
        for (Region region : regions) for (Entity entity : region.entities) reindexMovedTree(entity);
    }

    /** Commit target domains for a drained slice without creation WRITE (migration FIFO may create Regions). */
    private void applyPreparedTopologyTargets(
            ArrayList<Region> batch, int fromIndex,
            Long2ObjectOpenHashMap<EpochDomain> targetCells, boolean islandizedTarget) {
        for (int i = fromIndex, n = batch.size(); i < n; i++) {
            Region r = batch.get(i);
            EpochDomain target = topologyTargetDomain(r.gridKey, targetCells, islandizedTarget);
            if (r.domain != target) {
                commitPreparedDomainRebase(r, target);
            }
            r.islandId = target == globalDomain ? -1 : gridToIsland.get(r.gridKey);
        }
    }

    /**
     * Close/await/commit any Regions created during topology work until a creation-WRITE
     * snapshot finds none; publish {@code cellDomainSnapshot} under that final WRITE lock.
     */
    private void completeTopologyDomainRebaseFixedPoint(
            ArrayList<Region> batch, Set<Region> members,
            Long2ObjectOpenHashMap<EpochDomain> targetCells, boolean islandizedTarget) {
        for (;;) {
            int firstNew = batch.size();
            boolean published = false;
            regionizer.lockTopologyCreationWrite();
            try {
                List<Region> current = regionizer.snapshot();
                for (int i = 0, n = current.size(); i < n; i++) {
                    Region r = current.get(i);
                    if (members.contains(r)) continue;
                    EpochDomain target = topologyTargetDomain(r.gridKey, targetCells, islandizedTarget);
                    EpochDomain old = r.domain;
                    boolean oldIslandCell = old != null && old.owner != null;
                    boolean newIslandCell = target != globalDomain;
                    if (!oldIslandCell && !newIslandCell) continue;
                    prepareTopologyCandidateCut(r, batch);
                    members.add(r);
                }
                if (batch.size() == firstNew) {
                    cellDomainSnapshot = islandizedTarget ? targetCells : null;
                    domainsIslandized = islandizedTarget;
                    published = true;
                }
            } finally {
                regionizer.unlockTopologyCreationWrite();
            }
            if (published) return;

            // Release WRITE before awaiting or running queue bodies (they may call regionForGridKey).
            for (int i = firstNew, n = batch.size(); i < n; i++) {
                awaitClaimTransactionsForDomainRebase(batch.get(i));
            }
            applyPreparedTopologyTargets(batch, firstNew, targetCells, islandizedTarget);
        }
    }

    private EpochDomain topologyTargetDomain(
            long gridKey, Long2ObjectOpenHashMap<EpochDomain> targetCells, boolean islandizedTarget) {
        if (islandizedTarget && targetCells != null) {
            EpochDomain target = targetCells.get(gridKey);
            if (target != null) return target;
        }
        return globalDomain;
    }

    /**
     * Move {@code r} onto timeline {@code d} at a domain safe point (no dispatch or
     * unit in flight in either domain). Its stamps restart as complete for {@code d}'s current epoch.
     */
    private static void assignDomain(Region r, EpochDomain d) {
        if (r.domain == d) return;
        ArrayList<Region> one = new ArrayList<>(1);
        Throwable failure = null;
        try {
            prepareTopologyCandidateCut(r, one);
            awaitClaimTransactionsForDomainRebase(r);
            commitPreparedDomainRebase(r, d);
        } catch (Throwable primary) {
            failure = RegionScheduler.publishFatalAndSelectWinner(primary);
        }
        failure = finishDomainRebaseBatch(one, failure);
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
        }
    }

    /** Phase 1: close every changing region before any publishes its new domain, so no old/new neighbours mix. */
    private static void prepareTopologyCandidateCut(Region r, ArrayList<Region> rebaseBatch) {
        EpochDomain migrationDomain = r.domain;
        synchronized (r.admissionLock) {
            if (!r.tryCloseClaimTransactionsForDomainRebase()) {
                throw new IllegalStateException("concurrent region domain rebase request: "
                        + Long.toHexString(r.gridKey));
            }
        }
        try {
            rebaseBatch.add(r);
        } catch (Throwable publicationFailure) {
            Throwable failure = cleanupFailedDomainRebaseCut(
                    r, RegionScheduler.publishFatalAndSelectWinner(publicationFailure));
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
        }
        if (r.domain != migrationDomain) {
            throw new IllegalStateException("region source domain changed while publishing its rebase cut");
        }
    }

    private static void awaitPreparedDomainRebaseBatch(ArrayList<Region> rebaseBatch) {
        for (int i = 0, n = rebaseBatch.size(); i < n; i++) {
            awaitClaimTransactionsForDomainRebase(rebaseBatch.get(i));
        }
    }

    /** Phase 2: batch is closed and tail-quiescent; drain finite pre-cut FIFO and rebase clocks. */
    private static void commitPreparedDomainRebase(Region r, EpochDomain d) {
        if (r.domain == d) {
            throw new IllegalStateException("prepared domain rebase target became current before commit");
        }
        if (!r.claimTransactionsDrainedForDomainRebase()) {
            throw new IllegalStateException("prepared domain rebase committed before claim-tail terminal");
        }
        EpochDomain migrationDomain = r.domain;
        long migrationEpoch = migrationDomain != null ? migrationDomain.epoch : Long.MIN_VALUE;

        Throwable failure = null;
        try {
            if (r.domain != migrationDomain
                    || (migrationDomain != null && migrationDomain.epoch != migrationEpoch)) {
                throw new IllegalStateException("region source domain changed behind its rebase cut: "
                        + Long.toHexString(r.gridKey));
            }

            // Drain any pre-cut cf-awaited queue items on a global region becoming an island cell;
            // later offers go to the post-cut lane, and a sealed old epoch migrates without running early.
            boolean migrationClaimed = false;
            boolean migrationStamped = false;
            if (d.owner != null && !r.queue().isEmpty()) {
                synchronized (r.admissionLock) {
                    migrationClaimed = r.tryClaimForDomainRebase(
                            Thread.currentThread(), migrationDomain, migrationEpoch);
                }
            }
            if (migrationClaimed) {
                try {
                    r.stampAcquire("migrate-cut");
                    migrationStamped = true;
                    r.queue().drain(Integer.MAX_VALUE);
                } catch (Throwable drainFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(drainFailure);
                } finally {
                    if (migrationStamped) {
                        try {
                            r.stampRelease("migrate-cut");
                        } catch (Throwable cleanupFailure) {
                            failure = RegionScheduler.publishFatalAndSelectWinner(
                                    FailStops.mergeFailureCapped(failure, cleanupFailure));
                        }
                    }
                    try {
                        r.release(Thread.currentThread());
                    } catch (Throwable cleanupFailure) {
                        failure = RegionScheduler.publishFatalAndSelectWinner(
                                FailStops.mergeFailureCapped(failure, cleanupFailure));
                    }
                }
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }

            synchronized (r.admissionLock) {
                if (!r.claimTransactionsDrainedForDomainRebase() || !r.tryBeginDomainRebaseSeal()) {
                    throw new IllegalStateException("domain rebase lost its closed/drained exclusive point: "
                            + Long.toHexString(r.gridKey));
                }
                boolean sealHeld = true;
                try {
                    rebaseScheduledTickClocksUnderSeal(r, d);
                    TimerClocks.rebaseRegion(r, d);
                    carryTickMarks(r, d);
                    RedstoneTorchHistory.rebaseAndCommit(r, d);
                } catch (Throwable commitFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(commitFailure);
                } finally {
                    if (sealHeld) {
                        try {
                            r.releaseDomainRebaseSeal();
                            sealHeld = false;
                        } catch (Throwable releaseFailure) {
                            failure = RegionScheduler.publishFatalAndSelectWinner(
                                    FailStops.mergeFailureCapped(failure, releaseFailure));
                        }
                    }
                }
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }
            return;
        } catch (Throwable primary) {
            failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailureCapped(failure, primary));
        }
        FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
    }

    /** Wait for claim body and release-successor/barrier/ReadyEntry tails to drain. */
    static void awaitClaimTransactionsForDomainRebase(Region r) {
        long warnAt = System.nanoTime() + 5_000_000_000L;
        int warnings = 0;
        while (!r.claimTransactionsDrainedForDomainRebase()) {
            RegionScheduler.throwWorkerFailureIfAny();
            IslandCommands.drainMainChunkServices();
            long now = System.nanoTime();
            if (now >= warnAt) {
                warnAt = now + 5_000_000_000L;
                Thread holder = r.currentWorker();
                LOGGER.error("[async-islands] domain rebase waiting {}x5s on region {} "
                                + "transactions={} holder={} alive={} claimPath={} queue={}",
                        ++warnings, Long.toHexString(r.gridKey),
                        r.activeClaimTransactions(),
                        holder == null ? "<post-release-tail>" : holder.getName(),
                        holder != null && holder.isAlive(), r.claimPath,
                        r.queue().size());
            }
            LockSupport.parkNanos(20_000L);
        }
        RegionScheduler.throwWorkerFailureIfAny();
    }

    private static Throwable cleanupFailedDomainRebaseCut(Region r, Throwable primary) {
        Throwable failure = primary;
        synchronized (r.admissionLock) {
            if (r.claimRebaseClosed() && r.claimTransactionsDrainedForDomainRebase()) {
                try {
                    r.flushDomainRebaseDeferredAdmissions();
                } catch (Throwable cleanupFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(
                            FailStops.mergeFailureCapped(failure, cleanupFailure));
                }
                try {
                    r.reopenClaimTransactionsAfterDomainRebase();
                } catch (Throwable cleanupFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(
                            FailStops.mergeFailureCapped(failure, cleanupFailure));
                }
            }
        }
        return failure;
    }

    /** Reopen the committed topology batch, then publish ready nodes once all members are claimable. */
    private static Throwable finishDomainRebaseBatch(ArrayList<Region> batch, Throwable primary) {
        Throwable failure = primary;
        boolean[] ready = new boolean[batch.size()];
        for (int i = 0, n = batch.size(); i < n; i++) {
            Region r = batch.get(i);
            synchronized (r.admissionLock) {
                try {
                    ready[i] = r.flushDomainRebaseDeferredAdmissions();
                    r.reopenClaimTransactionsAfterDomainRebase();
                } catch (Throwable cleanupFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(
                            FailStops.mergeFailureCapped(failure, cleanupFailure));
                }
            }
        }
        if (failure == null) {
            for (int i = 0, n = batch.size(); i < n; i++) {
                if (!ready[i]) continue;
                Region r = batch.get(i);
                try {
                    RegionScheduler.runSuccessBodyIfHealthy(() -> {
                        RegionScheduler.enqueueReady(r);
                        RegionScheduler.wakeWorkers(1);
                    });
                } catch (Throwable publicationFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(
                            FailStops.mergeFailureCapped(failure, publicationFailure));
                    break;
                }
            }
        }
        batch.clear();
        return failure;
    }

    /**
     * Islands that parted share a token prefix and count on their own. Rejoined one unit apart, the survivor's next
     * token would equal the marks of the absorbed entities and players, and all of them would miss that tick.
     */
    static void carryTickMarks(Region r, EpochDomain d) {
        EpochDomain old = r.domain;
        if (old == null || old.owner == null || d.owner == null) return;
        long from = old.tickToken(), to = d.tickToken();
        long horizonLag = d.tickMarkLagFrom(old);
        if (from == to && horizonLag == 0L) return;
        for (Entity e : r.entities) {
            if (e instanceof ServerPlayer player) {
                if (from != to) {
                    ((RegionKeyed) e).fabrolia$carryRegionTickMark(from, to);
                    AsyncIslandPlayerTicks.state(player).session.carryTerminal(from, to);
                }
            } else {
                EpochDomain.carryTickMark((RegionKeyed) e, from, to, horizonLag);
            }
        }
    }

    private static void rebaseScheduledTickClocksUnderSeal(Region r, EpochDomain d) {
        // Pending triggers are in the old domain's clock. Shift them by (new now - old now), or they would fire
        // overdue in one burst or freeze. Each container shifts from its own tag, not from the region's old domain:
        // freshly loaded chunks may differ. Both domains are quiescent, so getGameTime() is the raw counter.
        long newNow = d.owner != null ? d.owner.logicalTick : r.level.getGameTime();
        long targetId = d.owner != null ? d.owner.id : FabroliaTickDomain.WALL;
        long targetGen = d.owner != null ? d.owner.gen : -1;
        LevelTicksIslandAccess<?> blocks = (LevelTicksIslandAccess<?>) r.level.getBlockTicks();
        LevelTicksIslandAccess<?> fluids = (LevelTicksIslandAccess<?>) r.level.getFluidTicks();
        LongIterator itc = r.fullChunks.iterator();
        while (itc.hasNext()) {
            long chunkKey = itc.nextLong();
            Object bc = blocks.fabrolia$allContainers().get(chunkKey);
            if (bc instanceof LevelChunkTicks<?> c) {
                TickDomains.rebaseTo(r.level, c, targetId, targetGen, newNow);
            }
            Object fc = fluids.fabrolia$allContainers().get(chunkKey);
            if (fc instanceof LevelChunkTicks<?> c) {
                TickDomains.rebaseTo(r.level, c, targetId, targetGen, newNow);
            }
        }
    }

    /** Publish one coherent domain baseline under {@link Region#admissionLock} at a safe point. */
    static void rebaseDomainEpochAtSafePoint(Region r, EpochDomain d) {
        Throwable failure = null;
        synchronized (r.admissionLock) {
            if (r.claimRebaseClosed() || r.activeClaimTransactions() != 0 || !r.tryBeginDomainRebaseSeal()) {
                throw new IllegalStateException("region domain rebase encountered a live claim/tail/seal: "
                        + Long.toHexString(r.gridKey) + " transactions=" + r.activeClaimTransactions());
            }
            try {
                r.commitDomainRebaseSeal(d, d.epoch - 1);
            } catch (Throwable commitFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(commitFailure);
            }
            try {
                r.releaseDomainRebaseSeal();
            } catch (Throwable releaseFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(
                        FailStops.mergeFailureCapped(failure, releaseFailure));
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    private long evictedTotal;
    private long lastEvictLogGameTime = Long.MIN_VALUE;

    /** Queue a cross-region effect routed by target position to its owning timeline (worker-safe). */
    public void deferCrossRegion(Runnable op, BlockPos target) {
        Region r = regionizer.peekByGridKey(regionizer.grid.keyFor(target.getX() >> 4, target.getZ() >> 4));
        EpochDomain d = r != null && r.domain != null ? r.domain : globalDomain;
        d.deferredOps.add(op);
    }

    /** Replay and migration callbacks must not enqueue against a half-published map. */
    boolean captureTopologyBlockEvent(BlockEventData event) {
        if (!currentThreadHoldsAllClaims() || !topologyRebuildInFlight) return false;
        if (topologyBlockEvents == null) topologyBlockEvents = new ArrayList<>();
        topologyBlockEvents.add(new IslandRegistry.PIsland.StampedEvent(event, level.getGameTime()));
        return true;
    }

    /** Replay collected island deferred effects while Main holds every island claim for a rebuild. */
    private void replayIslandOpsUnderQuiesce(List<Runnable> ops) {
        if (!currentThreadHoldsAllClaims()) {
            throw new IllegalStateException("island deferred effects replayed without the rebuild quiesce");
        }
        for (Runnable op : ops) RegionScheduler.runSuccessBodyIfHealthy(op);
    }

    /** Replay global-domain deferred effects on Main after the region barrier. */
    public void drainDeferredCrossRegion() {
        drainDeferredOps(globalDomain);
    }

    static void drainDeferredOps(EpochDomain d) {
        while (RegionScheduler.callSuccessBooleanIfHealthy(() -> {
            // Poll and execute in one admission so a peer failure cannot strand a polled item.
            Runnable op = d.deferredOps.poll();
            if (op == null) return false;
            op.run();
            return true;
        })) {
            // Stop on failure observed at permit terminal.
        }
    }

    /** Reclaim idle regions at level-tick head in wall/sync mode only (async reclaims under rebuild quiesce). */
    public void evictIdleRegions() {
        if (FabroliaConfig.disabled) {
            return;
        }
        // An async island unit may index-move an entity into an idle region without taking admissionLock.
        if (asyncActive || domainsIslandized) {
            return;
        }
        afterEviction(regionizer.evictIdle(this, null, level.getGameTime()));
    }

    /** Reclaim idle global-domain regions while Main holds every island claim for a rebuild. */
    private void evictIdleGlobalRegionsAtQuiesce() {
        if (FabroliaConfig.disabled) {
            return;
        }
        if (!asyncActive || !currentThreadHoldsAllClaims()) {
            throw new IllegalStateException("async region reclamation outside the all-island topology quiesce");
        }
        afterEviction(regionizer.evictIdle(this, globalDomain, level.getGameTime()));
    }

    private void afterEviction(int removed) {
        if (removed <= 0) return;
        // Evicting a blocker may have re-armed higher-color dependents, on which the chunk phase's await can park.
        RegionScheduler.wakeWorkers();
        evictedTotal += removed;
        long now = level.getGameTime();
        if (lastEvictLogGameTime == Long.MIN_VALUE || now - lastEvictLogGameTime >= 1200L) {
            lastEvictLogGameTime = now;
            LOGGER.info("[region-evict] {} reclaimed this pass, {} total, {} live ({})",
                    removed, evictedTotal, regionizer.regionCount(),
                    level.dimension().identifier());
        }
    }

    public Region regionFor(ChunkPos pos) {
        return regionizer.regionForChunk(pos);
    }

    /** Pure ownership predicate without creating a region. */
    boolean regionMatches(Region region, ChunkPos pos) {
        return region != null && region.gridKey == regionizer.grid.keyFor(pos);
    }

    public List<Region> snapshot() {
        return regionizer.snapshot();
    }

    /** Cold generation start on Main: seed copper tracking from entity section storage. */
    void seedTrackedCopper() {
        var storage = ((ServerLevelEntityManagerAccessor) level).fabrolia$entityManager().sectionStorage;
        for (var chunks = storage.getAllChunksWithExistingSections().iterator(); chunks.hasNext();) {
            storage.getExistingSectionsInChunk(chunks.nextLong()).forEach(section ->
                    ((CopperSectionAccess) section).fabrolia$seedTrackedCopper(this));
        }
    }

    /** A stop can clear active while an entered worker still moves an entity: keep publishing to its generation until
     *  its claims retire. Removal never creates one. */
    public static RegionizedServer copperSectionRuntime(ServerLevel level, boolean entering) {
        var runtime = RegionScheduler.publishedForLevel(level);
        return runtime != null || !entering ? runtime : RegionScheduler.forLevel(level);
    }

    public void updateCopperSection(long chunkKey, CopperGolem golem, boolean accessible) {
        long key = regionizer.grid.keyFor(chunkKey);
        if (accessible) copperContainers.add(key, golem);
        else copperContainers.remove(key, golem);
    }

    void indexAdd(Entity e) {
        long key = regionizer.grid.keyFor(e.chunkPosition().pack());
        Region r = regionizer.admitEntity(key, e);
        ((RegionKeyed) e).fabrolia$setRegionKey(key);
        // Mark births during an active non-queue-only region claim, except cross-dim arrivals
        // (which keep same-epoch admission) and queue-only joins (births precede the entity snapshot).
        EpochDomain domain = r.domain;
        if (r.currentWorker() != null && domain != null
                && !isQueueOnlyEntityEpoch(domain, domain.epoch)
                && !CrossDimArrivals.PUBLISHING.get()) {
            ((RegionKeyed) e).fabrolia$tryMarkRegionTick(domain.tickToken());
        }
    }

    void indexRemove(Entity e) {
        RegionKeyed keyed = (RegionKeyed) e;
        long key = keyed.fabrolia$getRegionKey();
        if (key == RegionKeyed.NO_REGION) return;
        Region r = regionizer.peekByGridKey(key);
        if (r != null) removeFromIndex(r, e);
        keyed.fabrolia$setRegionKey(RegionKeyed.NO_REGION);
    }

    /** Main holding source and destination: re-key the tree and carry its tick mark so it is not re-ticked. */
    void reindexMovedTree(Entity e) {
        if (!e.isRemoved() && e.level() == level) {
            long stored = ((RegionKeyed) e).fabrolia$getRegionKey();
            long current = regionizer.grid.keyFor(e.chunkPosition().pack());
            if (stored != RegionKeyed.NO_REGION && stored != current) {
                Region from = regionizer.peekByGridKey(stored);
                if (from != null) indexMove(e, from, current, true);
            }
        }
        for (Entity passenger : e.getPassengers()) reindexMovedTree(passenger);
    }

    /** {@link #reindexMovedTree} for a same-level teleport under all claims (skips cross-dim moves). */
    void reindexTeleportedTree(Entity e) {
        if (!e.isRemoved() && e.level() == level) {
            long stored = ((RegionKeyed) e).fabrolia$getRegionKey();
            long current = regionizer.grid.keyFor(e.chunkPosition().pack());
            if (stored != RegionKeyed.NO_REGION && stored != current) {
                Region from = regionizer.peekByGridKey(stored);
                if (from != null && from.entities.contains(e)) indexMove(e, from, current, true);
            }
        }
        for (Entity passenger : e.getPassengers()) reindexTeleportedTree(passenger);
    }

    private void indexMove(Entity e, Region from, long newKey) {
        indexMove(e, from, newKey, false);
    }

    /** {@code fenced}: both endpoints are held and the entity may land on an island with its own clock. */
    private void indexMove(Entity e, Region from, long newKey, boolean fenced) {
        removeFromIndex(from, e);
        Region to = regionizer.admitEntity(newKey, e);
        ((RegionKeyed) e).fabrolia$setRegionKey(newKey);
        // Carry the tick mark so the target does not repeat a consumed phase. A5 counts a player's turns.
        EpochDomain source = from.domain, target = to.domain;
        if (source != null && target != null && source != target) {
            RegionKeyed keyed = (RegionKeyed) e;
            long fromToken = source.tickToken(), toToken = target.tickToken();
            if (fenced && !(e instanceof ServerPlayer)) {
                long lag = target.tickMarkLagFrom(source);
                EpochDomain.carryTickMark(keyed, fromToken, toToken, lag);
                MobTurn.forget(e);
            } else {
                keyed.fabrolia$carryRegionTickMark(fromToken, toToken);
            }
        }
    }

    private void dropFromRegion(Region r, Entity e) {
        // Keep a reserved portal departure indexed so a refused transition can resume it.
        if (e.getRemovalReason() == null && NetherPortalTransfers.isSourceMutationBlocked(e)) return;
        removeFromIndex(r, e);
    }

    private void removeFromIndex(Region r, Entity e) {
        if (r.entities.remove(e)) r.entityCount.decrementAndGet();
    }

    /** Frozen (region, load) pair for TimSort (live entity counts mutate concurrently). */
    private record RegionLoad(Region region, long count) {}

    private record EntityDispatchPlan(
            long epoch,
            ArrayList<RegionLoad> active,
            CompletableFuture<Void> result,
            ArrayList<Runnable> roots,
            EpochDomain.EntityDispatchPublication publication) {}

    /** Ownership ledger for the runtime-wide half of one strict sprint fence. */
    private static final class GlobalSprintRuntimeFence {
        private final RegionizedServer[] runtimes;
        private int installed;

        private GlobalSprintRuntimeFence() {
            ArrayList<RegionizedServer> snapshot = new ArrayList<>(RegionScheduler.allLevels());
            runtimes = snapshot.toArray(RegionizedServer[]::new);
        }

        void install() {
            if (installed != 0) {
                throw new IllegalStateException("global sprint runtime fence was installed twice");
            }
            for (int i = 0; i < runtimes.length; i++) {
                RegionizedServer runtime = runtimes[i];
                if (runtime.globalSprintAdmissionFenced || runtime.globalSprintAdmissionFenceOwner != null) {
                    throw new IllegalStateException("global sprint runtime fence overlapped for "
                            + runtime.level.dimension().identifier());
                }
                // Record ownership before either state write for async-Throwable cleanup safety.
                installed = i + 1;
                runtime.globalSprintAdmissionFenceOwner = this;
                runtime.globalSprintAdmissionFenced = true;
            }
        }

        void clearSuccess() {
            for (int i = installed - 1; i >= 0; i--) {
                RegionizedServer runtime = runtimes[i];
                if (!runtime.globalSprintAdmissionFenced || runtime.globalSprintAdmissionFenceOwner != this) {
                    throw new IllegalStateException("global sprint runtime fence lost ownership for "
                            + runtime.level.dimension().identifier());
                }
                runtime.globalSprintAdmissionFenced = false;
                runtime.globalSprintAdmissionFenceOwner = null;
            }
            installed = 0;
        }

        Throwable clearAfterFailure(Throwable primary) {
            Throwable failure = primary;
            for (int i = installed - 1; i >= 0; i--) {
                try {
                    RegionizedServer runtime = runtimes[i];
                    if (runtime.globalSprintAdmissionFenceOwner == this) {
                        runtime.globalSprintAdmissionFenced = false;
                        runtime.globalSprintAdmissionFenceOwner = null;
                    } else if (runtime.globalSprintAdmissionFenceOwner != null || runtime.globalSprintAdmissionFenced) {
                        failure = RegionScheduler.publishFatalAndSelectWinner(
                                FailStops.mergeFailureCapped(failure, new IllegalStateException(
                                        "global sprint failure cleanup refused a foreign runtime fence for "
                                                + runtime.level.dimension().identifier())));
                    }
                } catch (Throwable cleanupFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(
                            FailStops.mergeFailureCapped(failure, cleanupFailure));
                }
            }
            installed = 0;
            return failure;
        }
    }

    // Physical Main only; stays true on failed dispatch/join so admission remains closed for that generation.
    boolean globalPreEntityWorkPending;

    void armGlobalPreEntityWork() {
        if (globalPreEntityWorkPending) throw new IllegalStateException("overlapping global entity phases");
        globalPreEntityWorkPending = true;
        if ((Object) level.getChunkSource() instanceof SpawnFutureTaker chunks) {
            RegionScheduler.runSuccessBodyIfHealthy(chunks::fabrolia$armDeferredChunkWork);
        }
    }

    public void joinGlobalPreEntityWork(CompletableFuture<Void> regionAll) {
        if (!globalPreEntityWorkPending) throw new IllegalStateException("no global entity phase to join");
        if ((Object) level.getChunkSource() instanceof SpawnFutureTaker chunks) {
            CompletableFuture<Void> spawn = chunks.fabrolia$takeSpawnFuture();
            CompletableFuture<Void> blocks = chunks.fabrolia$takeBlockTicksFuture();
            if (spawn != null) regionAll = CompletableFuture.allOf(regionAll, spawn);
            if (blocks != null) regionAll = CompletableFuture.allOf(regionAll, blocks);
        }
        try {
            ParallelProcessor.pumpUntilDone(regionAll);
        } catch (Throwable failure) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
            return;
        }
        globalPreEntityWorkPending = false;
    }

    /** Canonical Main pass over the global remainder after its queue-only join. */
    public void tickGlobalEntitiesInVanillaOrder(Consumer<Entity> consumer) {
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(level.getServer())
                || globalPreEntityWorkPending
                || !isQueueOnlyEntityEpoch(globalDomain, globalDomain.epoch)
                || !globalDomain.entityDispatchPublication.isAccepted()) {
            throw new IllegalStateException("global ordered entity pass outside its Main queue boundary");
        }
        // Skip copying the level entity list when no global-domain region has entities (frozen still walks all).
        // Safe because an entity joins its region's set before its region key is published.
        boolean frozen = asyncActive && !level.tickRateManager().runsNormally();
        if (!frozen && !hasGlobalDomainEntities()) return;
        List<Entity> snapshot = ((EntityTickListSnapshotAccess) level.entityTickList).fabrolia$snapshotEntities();
        var regionsByKey = new Long2ObjectOpenHashMap<Region>();
        var foreignKeys = new LongOpenHashSet();
        for (Entity entity : snapshot) {
            if (frozen) {
                tickWhileFrozen(entity, consumer);
                continue;
            }
            if (waitsForNetherSide(entity)) continue;
            long key = ((RegionKeyed) entity).fabrolia$getRegionKey();
            Region region = regionsByKey.get(key);
            if (region == null) {
                if (foreignKeys.contains(key)) continue;
                region = regionizer.peekByGridKey(key);
                if (region == null || region.domain != globalDomain || region.state() != RegionState.ACTIVE) {
                    foreignKeys.add(key);
                    continue;
                }
                regionsByKey.put(key, region);
            }
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                reindexGlobalEntityIfMoved(entity, key);
                if (((RegionKeyed) entity).fabrolia$tryMarkRegionTick(globalDomain.tickToken())
                        && !(entity instanceof ServerPlayer player && AsyncIslandPlayerTicks.deferGlobalPassPlayerTick(player))) {
                    if (asyncActive && ParallelProcessor.containsCopperGolemTree(entity)) {
                        AsyncIslandPlayerTicks.runFencedMainMutation("global copper entity tick", () -> {
                            if (entity.level() == level && !entity.isRemoved()) consumer.accept(entity);
                            reindexMovedTree(entity);
                        });
                    } else {
                        consumer.accept(entity);
                    }
                    NetherPortalTransfers.completeTickLocalDeparture(entity);
                }
            });
        }
    }

    /**
     * Left in an earlier tick: in vanilla it is in the Nether, and another tick here would
     * run alongside it. A player on foot keeps ticks for the other side; a rider has none.
     */
    private static boolean waitsForNetherSide(Entity entity) {
        return !(entity instanceof ServerPlayer) && isPortalPending(entity) || isPortalPending(entity.getVehicle());
    }

    private static boolean isPortalPending(Entity entity) {
        return entity instanceof ParallelProcessor.TickGuard guard && guard.fabrolia$isPortalPending();
    }

    /**
     * /tick freeze: vanilla still ticks players and their vehicles ({@code isEntityFrozen}).
     * Main runs them in list order with their island's claim.
     */
    void tickWhileFrozen(Entity entity, Consumer<Entity> consumer) {
        if (entity.isRemoved() || level.tickRateManager().isEntityFrozen(entity) || waitsForNetherSide(entity)
                || entity instanceof ServerPlayer player
                && AsyncIslandPlayerTicks.deferFrozenPassPlayerTick(player)) return;
        Runnable tick = () -> RegionScheduler.runPlayerTickWithMainClaim(entity, () -> {
            reindexGlobalEntityIfMoved(entity, ((RegionKeyed) entity).fabrolia$getRegionKey());
            consumer.accept(entity);
            NetherPortalTransfers.completeTickLocalDeparture(entity);
        }, () -> entity.isRemoved() || entity.level() != level, PlayerRemoteState.FENCE_ENTITY_TICK);
        if (ParallelProcessor.containsCopperGolemTree(entity)) {
            AsyncIslandPlayerTicks.runFencedMainMutation("frozen copper entity tick", tick);
        } else {
            tick.run();
        }
    }

    private void reindexGlobalEntityIfMoved(Entity entity, long indexedKey) {
        if (indexedKey == RegionKeyed.NO_REGION || entity.isRemoved() || entity.level() != level) return;
        long current = regionizer.grid.keyFor(entity.chunkPosition().pack());
        if (current != indexedKey) {
            Region old = regionizer.peekByGridKey(indexedKey);
            if (old != null) indexMove(entity, old, current);
        }
    }

    private boolean hasGlobalDomainEntities() {
        boolean[] found = new boolean[1];
        regionizer.forEachRegion(region -> {
            if (!found[0] && region.domain == globalDomain && region.entityCount.get() > 0L) {
                found[0] = true;
            }
        });
        return found[0];
    }

    /**
     * One global {@code /tick sprint} frame across every current island: fence ordinary
     * publication, drain pre-existing Main/routed work at a claim boundary, run one
     * strict unit per island, and drain their Main/routed children before releasing fences.
     */
    private void runGlobalSprintIslandFrame(ArrayList<IslandRegistry.PIsland> due) {
        IslandTickUnit.GlobalSprintRequest[] requests = null;
        int[] installedFences = null;
        AtomicReference<GlobalSprintRuntimeFence> runtimeFenceOwner = null;
        boolean quiesced = false;
        Throwable failure = null;
        try {
            IslandTickUnit.GlobalSprintRequest[] frameRequests = new IslandTickUnit.GlobalSprintRequest[due.size()];
            requests = frameRequests;
            int[] frameFenceCount = new int[1];
            installedFences = frameFenceCount;
            AtomicReference<GlobalSprintRuntimeFence> frameRuntimeFence = new AtomicReference<>();
            runtimeFenceOwner = frameRuntimeFence;
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                // Publish cleanup ownership before the first runtime flag write.
                GlobalSprintRuntimeFence prepared = new GlobalSprintRuntimeFence();
                frameRuntimeFence.set(prepared);
                prepared.install();
            });
            for (int i = 0, n = due.size(); i < n; i++) {
                IslandRegistry.PIsland island = due.get(i);
                int installedCount = i + 1;
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    IslandTickUnit.installGlobalSprintFence(this, island);
                    // Cleanup visibility must happen inside the admitted body in case a peer fails before return.
                    frameFenceCount[0] = installedCount;
                });
            }

            // Quiesce each level one at a time (never hold two levels' claim sets at once)
            // so no ordinary unit in another dimension can enqueue a late MAIN_SYNC body.
            drainPreexistingServerSprintUnits(frameRuntimeFence.get());

            quiesced = quiesceAllIslands();
            if (!quiesced || !currentThreadHoldsAllClaims()) {
                throw new IllegalStateException("global sprint entered without its all-island claim boundary");
            }

            // Drain older MAIN_SYNC bodies and any routed commands they produce to a fixed point before capturing
            // fromL.
            while (true) {
                RegionScheduler.runSuccessBodyIfHealthy(this::drainPreSprintAcceptedMainBodies);
                if (!IslandCommands.hasRoutedPending()) break;

                Throwable routedReleaseFailure = releaseAllIslands(null);
                quiesced = false;
                if (routedReleaseFailure != null) {
                    FailStops.<RuntimeException>rethrow(routedReleaseFailure);
                }
                IslandCommands.drainRoutedBatch();
                quiesced = quiesceAllIslands();
                if (!quiesced || !currentThreadHoldsAllClaims()) {
                    throw new IllegalStateException(
                            "global sprint lost its all-island claim boundary after routed drain");
                }
            }
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                awaitFencedOrdinaryUnitPublications(due);
                for (int i = 0, n = due.size(); i < n; i++) {
                    frameRequests[i] = IslandTickUnit.prepareGlobalSprintRequest(this, due.get(i));
                }
            });

            Throwable releaseFailure = releaseAllIslands(null);
            quiesced = false;
            if (releaseFailure != null) {
                FailStops.<RuntimeException>rethrow(releaseFailure);
            }

            for (IslandTickUnit.GlobalSprintRequest request : frameRequests) {
                request.start();
            }
            for (IslandTickUnit.GlobalSprintRequest request : frameRequests) {
                // Main owns no claims here; service routed commands in this same sprint frame.
                ParallelProcessor.pumpUntilDone(request.receipt, true);
            }

            // Reacquire every claim and drain MAIN_SYNC children (plus routed descendants) before opening sprint
            // fences.
            quiesced = quiesceAllIslands();
            if (!quiesced || !currentThreadHoldsAllClaims()) {
                throw new IllegalStateException("global sprint could not fence its terminal Main children");
            }
            while (true) {
                RegionScheduler.runSuccessBodyIfHealthy(this::drainPreSprintAcceptedMainBodies);
                if (!IslandCommands.hasRoutedPending()) break;

                Throwable routedReleaseFailure = releaseAllIslands(null);
                quiesced = false;
                if (routedReleaseFailure != null) {
                    FailStops.<RuntimeException>rethrow(routedReleaseFailure);
                }
                IslandCommands.drainRoutedBatch();
                quiesced = quiesceAllIslands();
                if (!quiesced || !currentThreadHoldsAllClaims()) {
                    throw new IllegalStateException(
                            "global sprint lost its terminal-child claim boundary after routed drain");
                }
            }
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                for (IslandTickUnit.GlobalSprintRequest request : frameRequests) {
                    IslandTickUnit.closeGlobalSprintRequest(request);
                }
            });

            Throwable terminalReleaseFailure = releaseAllIslands(null);
            quiesced = false;
            if (terminalReleaseFailure != null) {
                FailStops.<RuntimeException>rethrow(terminalReleaseFailure);
            }
            GlobalSprintRuntimeFence completedRuntimeFence = frameRuntimeFence.get();
            RegionScheduler.runSuccessBodyIfHealthy(completedRuntimeFence::clearSuccess);
            frameRuntimeFence.set(null);
            return;
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }

        // Release claims before cancelling requests so a running publication can reach its own finally.
        if (quiesced) {
            failure = releaseAllIslands(failure);
            quiesced = false;
        }
        if (requests != null) {
            for (int i = requests.length - 1; i >= 0; i--) {
                IslandTickUnit.GlobalSprintRequest request = requests[i];
                if (request != null) {
                    failure = IslandTickUnit.cancelGlobalSprintRequest(request, failure);
                }
            }
        }
        if (installedFences != null) {
            for (int i = installedFences[0] - 1; i >= 0; i--) {
                failure = IslandTickUnit.clearGlobalSprintFence(due.get(i), failure);
            }
        }
        if (runtimeFenceOwner != null) {
            GlobalSprintRuntimeFence ownedRuntimeFence = runtimeFenceOwner.get();
            if (ownedRuntimeFence != null) {
                failure = ownedRuntimeFence.clearAfterFailure(failure);
            }
        }
        FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
    }

    /** Retire pre-fence ordinary units across all levels without holding two levels' claims at once. */
    private void drainPreexistingServerSprintUnits(GlobalSprintRuntimeFence runtimeFence) {
        if (runtimeFence == null) {
            throw new IllegalStateException("global sprint lost its runtime-fence ownership");
        }
        for (RegionizedServer runtime : runtimeFence.runtimes) {
            boolean held = false;
            Throwable failure = null;
            try {
                held = runtime.quiesceAllIslands();
                if (!held || !runtime.currentThreadHoldsAllClaims()) {
                    throw new IllegalStateException("global sprint could not quiesce server level "
                            + runtime.level.dimension().identifier());
                }
                ArrayList<IslandRegistry.PIsland> current = new ArrayList<>(runtime.islandRegistry.islands());
                runtime.awaitFencedOrdinaryUnitPublications(current);
            } catch (Throwable boundaryFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(boundaryFailure);
            } finally {
                if (held) failure = runtime.releaseAllIslands(failure);
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
            }
        }
    }

    private void drainPreSprintAcceptedMainBodies() {
        while (RegionScheduler.drainMainSyncTicks()) {
            RegionScheduler.throwWorkerFailureIfAny();
        }
        RegionScheduler.throwWorkerFailureIfAny();
    }

    private static final long FENCED_PUBLICATION_WARN_NANOS = 5_000_000_000L;
    private static final long FENCED_PUBLICATION_TIMEOUT_NANOS = 3 * FENCED_PUBLICATION_WARN_NANOS;

    private void awaitFencedOrdinaryUnitPublications(ArrayList<IslandRegistry.PIsland> due) {
        awaitFencedOrdinaryUnitPublications(due, System::nanoTime);
    }

    /** Main owns every unitClaim; wait for any pre-fence reservation to retire. */
    void awaitFencedOrdinaryUnitPublications(ArrayList<IslandRegistry.PIsland> due, LongSupplier clock) {
        for (int i = 0, n = due.size(); i < n; i++) {
            IslandRegistry.PIsland island = due.get(i);
            // Acquiring unitAdmissionLock after the volatile fence write drains any publisher
            // that read false before the write and had not yet CAS'd submitQueued.
            synchronized (island.unitAdmissionLock) {
                if (!currentThreadHoldsAllClaims() || !island.unitClaim.get()
                        || (!island.globalSprintFenced && !globalSprintAdmissionFenced)
                        || island.globalSprintRequest != null) {
                    throw new IllegalStateException(
                            "global sprint ordinary-publication boundary lost its claim/fence");
                }
            }
            if (island.submitQueued.get()) awaitFencedOrdinaryPublication(island, clock);
            RegionScheduler.throwWorkerFailureIfAny();
        }
    }

    private void awaitFencedOrdinaryPublication(IslandRegistry.PIsland island, LongSupplier clock) {
        long waitStart = clock.getAsLong();
        long nextWarning = FENCED_PUBLICATION_WARN_NANOS;
        while (island.submitQueued.get()) {
            RegionScheduler.throwWorkerFailureIfAny();
            if (!RegionScheduler.poolRunning() || !currentThreadHoldsAllClaims()
                    || !island.unitClaim.get() || island.globalSprintRequest != null
                    || !(island.globalSprintFenced || globalSprintAdmissionFenced)) {
                throw new IllegalStateException(
                        "global sprint lost its pool or claim boundary while draining its fence");
            }
            IslandCommands.drainMainChunkServices();
            long waited = clock.getAsLong() - waitStart;
            if (!island.submitQueued.get()) return;
            long remaining = FENCED_PUBLICATION_TIMEOUT_NANOS - waited;
            if (remaining <= 0L) {
                FailStops.<RuntimeException>rethrow(
                        RegionScheduler.publishFatalAndSelectWinner(new IllegalStateException(
                                "global sprint ordinary publication did not drain: "
                                        + IslandCommands.claimForensics(island))));
            }
            if (waited >= nextWarning) {
                nextWarning = waited + FENCED_PUBLICATION_WARN_NANOS;
                LOGGER.warn("[async-islands] global sprint waiting for fenced ordinary publication: {}",
                        IslandCommands.claimForensics(island));
            }
            LockSupport.parkNanos(Math.min(20_000L, remaining));
        }
    }

    /**
     * Dispatch pre-entity chunk/spawn/random queue work (leaving entity bodies to
     * the canonical EntityTickList passes).
     */
    public CompletableFuture<Void> dispatchPreEntityWork() {
        RegionScheduler.commitSuccessIfHealthy(() -> {});
        // Publish global-lane cross-dimension arrival cohorts before any dispatch.
        CrossDimArrivals.publishGlobal(this);
        RegionScheduler.runSuccessBodyIfHealthy(() -> TpsHud.tick(level.getServer(), level));
        if (asyncActive) {
            // Drain routed commands at a claimless boundary (may keep a one-island lease),
            // then adopt freshly populated regions before global dispatch: beside an island they must not tick in
            // the global lane, since the color gate ignores neighbours of another domain.
            IslandCommands.drainRoutedBatch(true);
            rebuildIslandsIfDirty();
            if (Level.OVERWORLD.equals(level.dimension())) {
                RegionScheduler.runSuccessBodyIfHealthy(TemporalControl::tickAcks);
                RegionScheduler.runSuccessBodyIfHealthy(CrossDimLinks::mainTick);
                if (level.getGameTime() % 20 == 0) {
                    RegionScheduler.runSuccessBodyIfHealthy(ChunkDelivery::liveness);
                    RegionScheduler.runSuccessBodyIfHealthy(ChunkDelivery::pruneDeadSnapshots);
                }
            }
            // Main is quiescent here: the one legal window outside the BE slot to change the BE index.
            RegionScheduler.runSuccessBodyIfHealthy(() -> IslandBlockEntityTicks.preUnitMaintenance(level, this));

            // Outside sprint this only seeds missing pacer tickets; Main never awaits an ordinary unit.
            AtomicReference<ArrayList<IslandRegistry.PIsland>> dueRef = new AtomicReference<>();
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                ArrayList<IslandRegistry.PIsland> prepared = new ArrayList<>(islandRegistry.islands());
                // Freeze sort key: completing units update costNanos concurrently.
                for (int di = 0, dn = prepared.size(); di < dn; di++) {
                    IslandRegistry.PIsland p = prepared.get(di);
                    p.driveSortCost = p.costNanos;
                }
                prepared.sort((a, b) -> Long.compare(b.driveSortCost, a.driveSortCost));
                dueRef.set(prepared);
            });
            ArrayList<IslandRegistry.PIsland> due = dueRef.get();
            // Global /tick sprint lockstep: every island runs one complete unit per sprint tick.
            var manager = level.getServer().tickRateManager();
            if (manager.runsNormally() && (manager.isFrozen() || manager.isSprinting())) {
                runGlobalSprintIslandFrame(due);
                // Only now: the frame above settled the Main bodies its islands handed off.
                armGlobalPreEntityWork();
                AtomicReference<ArrayList<Region>> sprintGlobalsRef = new AtomicReference<>();
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    List<Region> sprintRegions = regionizer.snapshotAtEntityDispatchCut(globalDomain);
                    ArrayList<Region> sprintGlobals = new ArrayList<>(8);
                    for (int i = 0, n = sprintRegions.size(); i < n; i++) {
                        Region r = sprintRegions.get(i);
                        if (r.domain == globalDomain) sprintGlobals.add(r);
                    }
                    sprintGlobalsRef.set(sprintGlobals);
                });
                return dispatchEntityPhase(globalDomain, sprintGlobalsRef.get());
            }
            for (int i = 0, n = due.size(); i < n; i++) {
                IslandRegistry.PIsland p = due.get(i);
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    // /tick freeze: vanilla still applies command mutations at once. Units are gated and the claim is
                    // free, so Main delivers pending cross-dim arrivals.
                    if (!level.getServer().tickRateManager().runsNormally()) {
                        if (!p.pendingArrivals.isEmpty()) publishFrozenArrivals(p);
                        return;
                    }
                    // Local sprint chains at completion; kick-start if stalled without double-driving.
                    if (TemporalControl.isSprinting(this, p)) {
                        if (!p.unitClaim.get()) {
                            IslandTickUnit.submitUnit(this, p);
                        }
                        return;
                    }
                    // Coherence pin: at most one unit per wall tick, never ahead of gameTime.
                    if (TemporalControl.isCoherent(this, p)) {
                        if (p.logicalTick < level.getGameTime() && !p.unitClaim.get()) {
                            IslandTickUnit.submitUnit(this, p);
                        }
                        return;
                    }
                    TemporalControl.ensurePaced(this, p);
                });
            }
            // Global remainder lane: gap regions and regions born global since the rebuild.
            armGlobalPreEntityWork();
            List<Region> regions = regionizer.snapshotAtEntityDispatchCut(globalDomain);
            ArrayList<Region> globals = new ArrayList<>(Math.max(8, regions.size() / 4));
            for (int i = 0, n = regions.size(); i < n; i++) {
                Region r = regions.get(i);
                if (r.domain == globalDomain) {
                    globals.add(r);
                } else if (r.state() == RegionState.ACTIVE
                        && (r.domain == null || r.domain.owner == null || r.domain.owner.retired)) {
                    // No live island reaches a region of a retired/ownerless domain: without adoption nobody ticks it.
                    RegionScheduler.runSuccessBodyIfHealthy(() -> {
                        if (r.state() != RegionState.ACTIVE) return;
                        if (r.domain == globalDomain) {
                            globals.add(r);
                            return;
                        }
                        if (r.domain != null && r.domain.owner != null && !r.domain.owner.retired) return;
                        assignDomain(r, globalDomain);
                        globals.add(r);
                    });
                }
            }
            return dispatchEntityPhase(globalDomain, globals);
        }
        armGlobalPreEntityWork();
        return dispatchEntityPhase(globalDomain, regionizer.snapshotAtEntityDispatchCut(globalDomain));
    }

    /**
     * A2 core: dispatch one entity phase (queue-only pre-entity) for {@code regions} on timeline {@code d}.
     * Caller must have bumped {@code d.epoch} and published {@code regions} and
     * {@link EpochDomain#entityDispatchCutEpoch} under the creation WRITE cut; every
     * member has {@code r.domain == d}.
     */
    CompletableFuture<Void> dispatchEntityPhase(EpochDomain d, List<Region> regions) {
        AtomicReference<EntityDispatchPlan> planRef = new AtomicReference<>();
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (d.entityDispatchCutEpoch != d.epoch) {
                throw new IllegalStateException(
                        "entity dispatch started without an exact region-creation cut");
            }
            planRef.set(prepareEntityDispatchPlan(d, regions));
        });
        EntityDispatchPlan plan = planRef.get();
        final long epoch = plan.epoch;
        ArrayList<RegionLoad> active = plan.active;
        CompletableFuture<Void> result = plan.result;
        ArrayList<Runnable> roots = plan.roots;
        EpochDomain.EntityDispatchPublication publication = plan.publication;

        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> d.entityDispatchPublication = publication);
            // Offer roots while consumers are fenced on OFFERING.
            if (roots != null) {
                for (int i = 0, n = roots.size(); i < n; i++) {
                    RegionScheduler.enqueueOwnedGroup(roots.get(i));
                }
            }

            if (!active.isEmpty()) {
                RegionScheduler.wakeWorkers(Integer.MAX_VALUE);
            }
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                if (d == globalDomain) queueOnlyEntityEpoch = epoch;
                else {
                    d.queueOnlyEntityEpoch = epoch;
                    d.islandEntityQueueBarrier = result;
                    d.islandEntityQueueEpoch = epoch;
                }
                for (int i = 0, n = active.size(); i < n; i++) {
                    active.get(i).region.groupedEpoch = epoch;
                }
                // Publish healScope before dispatchedEpoch so readers see the member list.
                d.healScope = regions;
                d.dispatchedEpoch = epoch;
                if (FabroliaConfig.useRegionColorGate()) {
                    for (int i = 0, n = regions.size(); i < n; i++) {
                        Region region = regions.get(i);
                        if (region.state() != RegionState.ACTIVE) continue;
                        ColorGate.tryMarkDoneWithoutPush(region, this);
                    }
                }
            });
            RegionScheduler.commitSuccessIfHealthy(publication::accept);
            return result;
        } catch (Throwable dispatchFailure) {
            Throwable failure = RegionScheduler.publishFatalAndSelectWinner(dispatchFailure);
            try {
                publication.cancel();
            } catch (Throwable cleanupFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(
                        FailStops.mergeFailureCapped(failure, cleanupFailure));
            }
            if (roots != null) {
                for (int i = 0, n = roots.size(); i < n; i++) {
                    Runnable root = roots.get(i);
                    if (root instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
                        try {
                            cancellable.cancelQueuedBeforeStartWithFailure(failure);
                        } catch (Throwable cleanupFailure) {
                            failure = RegionScheduler.publishFatalAndSelectWinner(
                                    FailStops.mergeFailureCapped(failure, cleanupFailure));
                        }
                    }
                }
            }
            FailStops.<RuntimeException>rethrow(failure);
            return result;
        }
    }

    /** Greedily bin-pack active regions by EWMA/entity load weight into color-ordered groups. */
    private EntityDispatchPlan prepareEntityDispatchPlan(EpochDomain d, List<Region> regions) {
        RegionScheduler.resetHealBackoff();
        ArrayList<RegionLoad> active = new ArrayList<>(regions.size());
        for (int i = 0, n = regions.size(); i < n; i++) {
            Region r = regions.get(i);
            if (r.state() == RegionState.ACTIVE && hasEntityDispatchWork(r, false)) {
                long ema = r.emaPhaseNanos;
                boolean hasQueuedWork = !r.queue().isEmpty();
                long weight = ema > 0
                        ? ema / 10_000L + (hasQueuedWork ? 96 : 0)
                        : r.entityCount.get() + (hasQueuedWork ? 96 : 0);
                active.add(new RegionLoad(r, weight));
            }
        }
        final long epoch = d.epoch;
        if (d != globalDomain && d.owner == null) {
            throw new IllegalStateException("queue-only entity dispatch requires an owned domain");
        }

        CompletableFuture<Void> result;
        ArrayList<Runnable> roots = null;
        EpochDomain.EntityDispatchPublication publication = new EpochDomain.EntityDispatchPublication();

        if (active.isEmpty()) {
            result = CompletableFuture.completedFuture(null);
        } else {
            active.sort((a, b) -> Long.compare(b.count, a.count));
            int groupCount = Math.max(1, Math.min(RegionScheduler.workerCount() * 3, active.size()));
            ArrayList<ArrayList<Region>> groups = new ArrayList<>(groupCount);
            long[] groupLoad = new long[groupCount];
            int created = 0;
            for (int i = 0, n = active.size(); i < n; i++) {
                Region r = active.get(i).region;
                long count = active.get(i).count;
                if (created < groupCount) {
                    ArrayList<Region> group = new ArrayList<>(8);
                    group.add(r);
                    groups.add(group);
                    groupLoad[created++] = count;
                    continue;
                }
                int best = 0;
                for (int gi = 1; gi < created; gi++) {
                    if (groupLoad[gi] < groupLoad[best]) best = gi;
                }
                groups.get(best).add(r);
                groupLoad[best] += count;
            }
            ArrayList<CompletableFuture<Void>> futures = new ArrayList<>(groups.size());
            roots = new ArrayList<>(groups.size());
            for (int gi = 0, gn = groups.size(); gi < gn; gi++) {
                ArrayList<Region> group = groups.get(gi);
                CompletableFuture<Void> future = new CompletableFuture<>();
                futures.add(future);
                group.sort((left, right) -> Integer.compare(left.color, right.color));
                roots.add(cancellableGroupRoot(group, 0, future, publication));
            }
            result = CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]));
        }
        return new EntityDispatchPlan(epoch, active, result, roots, publication);
    }

    static boolean hasEntityDispatchWork(Region region, boolean tickEntities) {
        return (tickEntities && !region.entities.isEmpty())
                || !region.queue().isEmpty();
    }

    /**
     * Gated group processing: eligible regions are claimed and drained;
     * regions whose lower-color neighbors are still running are skipped and
     * re-enqueued as a continuation so no worker ever parks inside a group.
     */
    private void processGroup(ArrayList<Region> group, int depth, CompletableFuture<Void> cf,
                              EpochDomain.EntityDispatchPublication publication) {
        RegionWorkerThread me = (RegionWorkerThread) Thread.currentThread();
        ArrayList<Region> deferred = null;
        try {
            for (int ri = 0, rn = group.size(); ri < rn; ri++) {
                RegionScheduler.throwWorkerFailureIfAny();
                Region r = group.get(ri);
                EpochDomain claimDomain = r.domain;
                long claimEpoch = claimDomain != null ? claimDomain.epoch : Long.MIN_VALUE;
                boolean claimEligible = ColorGate.eligible(r, this);
                // Token mismatch retires this old group obligation so it cannot spin on a replacement domain.
                if (r.domain != claimDomain || claimDomain == null
                        || claimDomain.entityDispatchPublication != publication
                        || claimDomain.epoch != claimEpoch) {
                    continue;
                }
                if (!claimEligible) {
                    EpochDomain currentDomain = r.domain;
                    if (currentDomain == null || !r.hasSealedDone(currentDomain.epoch)) {
                        if (deferred == null) deferred = new ArrayList<>(rn - ri);
                        deferred.add(r);
                    }
                    continue;
                }
                // Spin-claim with backoff: park in 10µs slices for slow spawn drains;
                // no hold-and-wait because each region is released before the next iteration.
                int spins = 0;
                me.currentRegion = r; // publish BEFORE claim
                boolean claimed = false;
                boolean staleGeneration = false;
                while (!(claimed = r.tryClaim(me, claimDomain, claimEpoch))) {
                    if (r.claimRebaseClosed()
                            || r.domain != claimDomain
                            || (claimDomain != null && claimDomain.epoch != claimEpoch)) {
                        staleGeneration = true;
                        break;
                    }
                    if (!ColorGate.eligible(r, this)) break;
                    if (++spins > 500) {
                        LockSupport.parkNanos(10_000L);
                    } else {
                        Thread.onSpinWait();
                    }
                }
                if (!claimed) {
                    me.currentRegion = null;
                    if (staleGeneration) continue;
                    EpochDomain currentDomain = r.domain;
                    if (currentDomain == null || !r.hasSealedDone(currentDomain.epoch)) {
                        if (deferred == null) deferred = new ArrayList<>(rn - ri);
                        deferred.add(r);
                    }
                    continue;
                }
                boolean claimStamped = false;
                Throwable regionFailure = null;
                try {
                    RegionScheduler.throwWorkerFailureIfAny();
                    // Post-CAS half of DONE_SEAL: re-check eligibility before entering body.
                    if (ColorGate.eligible(r, this)) {
                        r.stampAcquire("group");
                        claimStamped = true;
                        r.queue().drain(Integer.MAX_VALUE); // spawn/random FIFO
                    }
                } catch (Throwable thrown) {
                    regionFailure = RegionScheduler.publishFatalAndSelectWinner(thrown);
                } finally {
                    if (claimStamped) {
                        try {
                            r.stampRelease("group");
                        } catch (Throwable cleanupFailure) {
                            regionFailure = RegionScheduler.publishFatalAndSelectWinner(
                                    FailStops.mergeFailureCapped(regionFailure, cleanupFailure));
                        }
                    }
                    try {
                        r.release(me);
                    } catch (Throwable cleanupFailure) {
                        regionFailure = RegionScheduler.publishFatalAndSelectWinner(
                                FailStops.mergeFailureCapped(regionFailure, cleanupFailure));
                    } finally {
                        me.currentRegion = null; // unpublish AFTER release attempt
                    }
                    if (regionFailure == null) {
                        regionFailure = RegionScheduler.workerFailureOrNull();
                    }
                    if (regionFailure == null) {
                        try {
                            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                                if (!r.queue().isEmpty()) {
                                    RegionScheduler.enqueueReady(r);
                                }
                                ColorGate.tryMarkDone(r, this);
                            });
                        } catch (Throwable completionFailure) {
                            regionFailure = RegionScheduler.publishFatalAndSelectWinner(
                                    FailStops.mergeFailureCapped(regionFailure, completionFailure));
                        }
                    }
                    try {
                        // Transaction spans the release-to-ColorGate tail so domain migration waits for it.
                        r.finishClaimTransaction();
                    } catch (Throwable cleanupFailure) {
                        regionFailure = RegionScheduler.publishFatalAndSelectWinner(
                                FailStops.mergeFailureCapped(regionFailure, cleanupFailure));
                    }
                }
                if (regionFailure != null) {
                    FailStops.<RuntimeException>rethrow(regionFailure);
                }
                // Keep join outstanding until this publication is sealed (a ready worker may have arrived).
                if (!r.hasSealedDone(claimEpoch)
                        && r.domain == claimDomain && claimDomain.epoch == claimEpoch
                        && claimDomain.entityDispatchPublication == publication) {
                    if (deferred == null) deferred = new ArrayList<>(rn - ri);
                    deferred.add(r);
                }
            }
        } catch (Throwable t) {
            // Publish fatal winner before completing future so no unrelated queued root starts after observation.
            Throwable winner = RegionScheduler.publishFatalAndSelectWinner(t);
            completeExceptionallyAndRethrow(cf, winner);
        }
        Runnable successor = null;
        try {
            // The group-local body may have returned normally while a sibling failed.
            RegionScheduler.throwWorkerFailureIfAny();
            if (deferred == null) {
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    if (!cf.complete(null)) {
                        throw new IllegalStateException("region group future completed more than once");
                    }
                });
            } else {
                final ArrayList<Region> rest = deferred;
                if (rest.size() == group.size()) {
                    // Zero progress: steal one region task or pause 20µs to bound requeue churn.
                    RegionScheduler.throwWorkerFailureIfAny();
                    if (!RegionScheduler.stealOneRegionTask()) {
                        LockSupport.parkNanos(20_000L);
                    }
                    RegionScheduler.throwWorkerFailureIfAny();
                    if (depth > 0 && depth % 50_000 == 0) {
                        LOGGER.error("[color-gate] group stalled {} passes; {}",
                                depth, ColorGate.diagnose(rest.get(0), this));
                    }
                }
                RegionScheduler.throwWorkerFailureIfAny();
                successor = cancellableGroupRoot(rest, depth + 1, cf, publication);
                RegionScheduler.enqueueOwnedGroup(successor);
            }
        } catch (Throwable terminalFailure) {
            Throwable winner = RegionScheduler.publishFatalAndSelectWinner(terminalFailure);
            if (successor instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
                try {
                    cancellable.cancelQueuedBeforeStartWithFailure(winner);
                } catch (Throwable cleanupFailure) {
                    winner = FailStops.publishMergedFailure(winner, cleanupFailure);
                }
            }
            completeExceptionallyAndRethrow(cf, winner);
        }
    }

    private Runnable cancellableGroupRoot(ArrayList<Region> group, int depth,
                                          CompletableFuture<Void> future,
                                          EpochDomain.EntityDispatchPublication publication) {
        Runnable root = RegionScheduler.cancellableRoot(
                () -> {
                    try {
                        if (!publication.awaitAccepted()) {
                            RegionScheduler.throwWorkerFailureIfAny();
                            return;
                        }
                        processGroup(group, depth, future, publication);
                    } finally {
                        publication.closeGroupReceipt();
                    }
                },
                failure -> {
                    try {
                        future.completeExceptionally(failure);
                    } finally {
                        publication.closeGroupReceipt();
                    }
                });
        publication.openGroupReceipt();
        return root;
    }

    /** Future notification cannot replace the phase primary failure. */
    private static void completeExceptionallyAndRethrow(CompletableFuture<Void> future, Throwable primary) {
        Throwable failure = primary;
        try {
            future.completeExceptionally(primary);
        } catch (Throwable notificationFailure) {
            failure = FailStops.mergeFailureCapped(failure, notificationFailure);
        } finally {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    /**
     * After the queue-only join, serially visit one finite cut of the linked
     * EntityTickList ({@link #collectIslandCut}) filtered to this island's domain.
     */
    void tickIslandEntitiesInVanillaOrder(IslandRegistry.PIsland island, boolean parallelCalculations) {
        RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
        EpochDomain domain = island.domain;
        var visits = IslandVisits.take(worker);
        var phases = visits.ordered;
        Throwable failure = null;
        try (visits; IslandEntityPhaseScope serial = IslandEntityPhaseScope.enter(this, island)) {
            serial.parallelCalculations = parallelCalculations;
            RegionScheduler.runSuccessBodyIfHealthy(() -> collectIslandCut(domain, visits));
            try {
                // Keep mod-facing region hooks and spatial APIs under real region claims as well as the unit claim.
                for (IslandEntityRegionPhase phase : phases) {
                    RegionScheduler.runSuccessBodyIfHealthy(() -> {
                        serial.selectRegion(phase.region);
                        claimAfterQueueJoin(phase.region, worker, domain);
                        phase.claimed = true;
                        phase.region.stampAcquire("island-entities");
                        phase.stamped = true;
                        RegionTickHooks.firePre(phase.region);
                    });
                }
                TickRateManager tickRate = level.tickRateManager();
                DistanceManager distance = level.getChunkSource().chunkMap.getDistanceManager();
                LongPredicate readTickingRange = packed -> distance.inEntityTickingRange(packed);
                boolean parallelMobs = CrowdRandom.ENABLED && visits.size > 0;
                var turns = new SerialTurns(visits, serial, domain, tickRate, readTickingRange, parallelMobs);
                if (parallelMobs) new MobPass(visits, serial, turns, tickRate, readTickingRange).tick();
                turns.until(visits.size);
                for (IslandEntityRegionPhase phase : phases) {
                    serial.selectRegion(phase.region);
                    RegionScheduler.runSuccessBodyIfHealthy(() -> RegionTickHooks.firePost(phase.region));
                    RegionScheduler.commitSuccessIfHealthy(() -> {
                        phase.region.stagedPhaseNanos = phase.nanos;
                        commitEntityPhase(phase.region);
                    });
                }
            } catch (Throwable thrown) {
                failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            } finally {
                for (IslandEntityRegionPhase phase : phases) {
                    if (!phase.claimed) continue;
                    serial.selectRegion(phase.region);
                    if (phase.stamped) {
                        try {
                            phase.region.stampRelease("island-entities");
                        } catch (Throwable cleanup) {
                            failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailureCapped(failure, cleanup));
                        }
                    }
                    try {
                        phase.region.release(worker);
                    } catch (Throwable cleanup) {
                        failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailureCapped(failure, cleanup));
                    }
                    try {
                        phase.region.finishClaimTransaction();
                    } catch (Throwable cleanup) {
                        failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailureCapped(failure, cleanup));
                    }
                }
                serial.selectRegion(null);
            }
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailureCapped(failure, thrown));
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        RegionScheduler.throwWorkerFailureIfAny();
    }

    private static void claimAfterQueueJoin(Region region, RegionWorkerThread worker, EpochDomain domain) {
        long epoch = domain.epoch;
        int spins = 0;
        while (!region.tryClaimIslandEntityPhase(worker, domain, epoch)) {
            if (!region.transientJoinedClaim(worker, epoch) || region.claimRebaseClosed()
                    || region.domain != domain || domain.epoch != epoch) {
                throw new IllegalStateException("joined island entity region still has a claimant");
            }
            RegionScheduler.throwWorkerFailureIfAny();
            if (++spins < 64) Thread.onSpinWait();
            else LockSupport.parkNanos(10_000L);
        }
    }

    /**
     * Collect this island's EntityTickList cut in list order by scanning only its
     * ACTIVE regions' indexes and sorting by {@link TickListMember} sequence.
     * An entity is in its region's index before its key is published, so none is missed.
     * Phases keep their order of first appearance for claims and pre/post hooks.
     */
    private void collectIslandCut(EpochDomain domain, IslandVisits visits) {
        Object list = level.entityTickList;
        var ownership = cellDomainSnapshot;
        var phaseByKey = visits.byKey;
        Consumer<Region> collect = region -> {
            if (region.domain != domain || region.state() != RegionState.ACTIVE) return;
            long key = region.gridKey;
            if (ownership != null && ownership.get(key) != domain) return;
            if (regionizer.peekByGridKey(key) != region) return;
            IslandEntityRegionPhase phase = null;
            for (Entity entity : region.entities) {
                // An entity can linger in an old region's index; its key names one region.
                if (((RegionKeyed) entity).fabrolia$getRegionKey() != key) continue;
                long seq = TickListMember.seq(entity, list);
                if (seq == 0L) continue;
                if (phase == null) {
                    phase = new IslandEntityRegionPhase(region, new EntityChunkGate(regionizer.grid.shift, key));
                    phaseByKey.put(key, phase);
                }
                visits.add(entity, phase, seq);
            }
        };
        IslandRegistry.PIsland island = domain.owner;
        if (ownership == null || island == null) {
            regionizer.forEachRegion(collect);
        } else {
            var own = new IslandRegistry.DualLongIterator(island.cells.iterator(), island.haloCells.iterator());
            while (own.hasNext()) {
                Region region = regionizer.peekByGridKey(own.nextLong());
                if (region != null) collect.accept(region);
            }
        }
        visits.sortByListOrder();
    }

    /** The owner's own turns: everything without a mark of the mob pass, in list order. */
    private final class SerialTurns {
        private final IslandVisits visits;
        private final IslandEntityPhaseScope serial;
        private final EpochDomain domain;
        private final TickRateManager tickRate;
        private final LongPredicate range;
        private final boolean marked;
        private int next;
        private long spent;

        SerialTurns(IslandVisits visits, IslandEntityPhaseScope serial, EpochDomain domain,
                    TickRateManager tickRate, LongPredicate range, boolean marked) {
            this.visits = visits;
            this.serial = serial;
            this.domain = domain;
            this.tickRate = tickRate;
            this.range = range;
            this.marked = marked;
        }

        void until(int end) {
            // One nanoTime read per region switch (macOS nanoTime contends on a JVM-wide word).
            IslandEntityRegionPhase timed = null;
            long mark = 0L, start = 0L;
            for (; next < end; next++) {
                if (marked && visits.seqs[next] != 0) continue;
                IslandEntityRegionPhase phase = visits.phases[next];
                Entity entity = visits.entities[next];
                if (!owns(entity, phase)) continue;
                serial.selectRegion(phase.region);
                if (phase != timed) {
                    long now = System.nanoTime();
                    if (timed == null) start = now;
                    else timed.nanos += now - mark;
                    timed = phase;
                    mark = now;
                }
                tickTurn(phase, entity, tickRate, range);
            }
            if (timed == null) return;
            long now = System.nanoTime();
            timed.nanos += now - mark;
            spent += now - start;
        }

        /** A fenced callback may have re-keyed a later entity to another island; do not spend its token. */
        boolean owns(Entity entity, IslandEntityRegionPhase phase) {
            long key = ((RegionKeyed) entity).fabrolia$getRegionKey();
            if (key == phase.region.gridKey) return true;
            if (key == RegionKeyed.NO_REGION) return false;
            Region destination = regionizer.peekByGridKey(key);
            return destination != null && destination.domain == domain;
        }
    }

    /** The tick-list order array is scratch after sorting. It then holds the marks of the turns up to the current one. */
    private final class MobPass implements MobBatch.Turns {
        private static final long SHARED = 1, HELD = 2, ALONE = 3;
        private final IslandVisits visits;
        private final IslandEntityPhaseScope serial;
        private final SerialTurns others;
        private final TickRateManager tickRate;
        private final LongPredicate range;
        private final CrowdRandom.Phase streams;
        private final int activationTick = level.getServer().getTickCount();
        private final int[] ranks = new int[MobBatch.WAVE];
        private Object waveIdentity;
        private int count, shared;
        private double rush;
        private final Long2BooleanOpenHashMap triggers = new Long2BooleanOpenHashMap();

        MobPass(IslandVisits visits, IslandEntityPhaseScope serial, SerialTurns others,
                TickRateManager tickRate, LongPredicate range) {
            this.visits = visits;
            this.serial = serial;
            this.others = others;
            this.tickRate = tickRate;
            this.range = range;
            this.streams = CrowdRandom.begin(level, visits.entities[0].getId());
        }

        void tick() {
            for (int i = 0; i < visits.size; i++) {
                Entity actor = visits.entities[i];
                long mark = mark(actor);
                if (mark == ALONE) {
                    if (count > 0) wave();
                    mark = 0;
                }
                visits.seqs[i] = mark;
                if (mark == 0) continue;
                if (count == 0) others.until(i);
                var phase = visits.phases[i];
                long packed = actor.chunkPosition().pack();
                long key = ((RegionKeyed) actor).fabrolia$getRegionKey();
                if (actor.isRemoved() || key != phase.region.gridKey || actor.isPassenger()) {
                    visits.seqs[i] = 0;
                    if (!actor.isRemoved() && !actor.isPassenger()) MobTurn.ordered("handoff");
                    continue;
                }
                if (asyncActive && ParallelProcessor.containsCopperGolemTree(actor)) {
                    // The owner alone can prove the container window, including claims made for open chests.
                    serial.selectRegion(phase.region);
                    if (CopperIslandClaims.treeNeedsMain(RegionizedServer.this, phase.region.domain.owner, actor)) {
                        visits.seqs[i] = 0;
                        MobTurn.ordered("copper-window");
                        continue;
                    }
                }
                long current = regionizer.grid.keyFor(packed);
                if (current != key) indexMove(actor, phase.region, current);
                if (!phase.gate.permits(packed, current, range) || tickRate.isEntityFrozen(actor)) {
                    visits.seqs[i] = 0;
                    continue;
                }
                ranks[count++] = i;
                if (visits.seqs[i] == SHARED) shared++;
                if (actor instanceof VehicleEntity) rush = Math.max(rush, actor.getDeltaMovement().horizontalDistance());
                if (count == MobBatch.WAVE) wave();
            }
            if (count > 0) wave();
        }

        /** 0 is a turn of the owner that no mob notices, ALONE one that no later mob may run ahead of. */
        private long mark(Entity root) {
            if (root.isPassenger() || root instanceof ServerPlayer) return 0;
            boolean tree = root.isVehicle();
            boolean mob = root instanceof Mob || tree && root.getSelfAndPassengers().anyMatch(Mob.class::isInstance);
            if (tree && ParallelProcessor.containsServerPlayerTick(root)) {
                if (mob) MobTurn.ordered("player");
                return ALONE;
            }
            if (tree ? root.getSelfAndPassengers().anyMatch(this::disturbs) : disturbs(root)) {
                if (mob) MobTurn.ordered("alone");
                return ALONE;
            }
            if (mob && vanillaTree(root)) return SHARED;
            if (mob) MobTurn.ordered("modded");
            // Vehicles, armor stands and mannequins push mobs or are pushed by them, so they keep their place among them.
            return mob || root instanceof VehicleEntity
                    || root instanceof LivingEntity && !(root instanceof ArmorStand stand && stand.isMarker()) ? HELD : 0;
        }

        /** True if this turn can hit, push or stop mobs beyond the contacts. */
        private boolean disturbs(Entity entity) {
            // In a crushed heap of minecarts the speed has no bound. Such a path is too long to search.
            if (entity.getDeltaMovement().lengthSqr() > 64) return true;
            return switch (entity) {
                case Creeper creeper -> creeper.isIgnited() || creeper.getSwellDir() > 0 && creeper.getSwelling(1) >= 1;
                case Ravager ravager -> ravager.getRoarTick() == 11;
                case PrimedTnt tnt -> tnt.getFuse() <= 1;
                // Without a lit fuse, a crash or a deep fall sets it off.
                case MinecartTNT cart -> cart.isPrimed() && cart.getFuse() <= 1 || cart.getDeltaMovement().lengthSqr() >= .005;
                case MinecartCommandBlock _ -> true;
                case AbstractArrow arrow -> arrow.getDeltaMovement().lengthSqr() > 0;
                case FallingBlockEntity block -> lands(block);
                // The pickup gate looks two blocks out. Leave one block for acceleration before the move.
                case ItemEntity item -> item.getDeltaMovement().lengthSqr() > 1;
                case LivingEntity _, VehicleEntity _, ExperienceOrb _, BlockAttachedEntity _,
                     Display _, Interaction _, Marker _ -> false;
                default -> true;
            } || triggers(entity);
        }

        /** A plate, tripwire or detector rail can open or close the way of a later mob at once. */
        private boolean triggers(Entity entity) {
            if (entity instanceof BlockAttachedEntity || entity.isIgnoringBlockTriggers()) return false;
            AABB box = entity.getBoundingBox().expandTowards(entity.getDeltaMovement()).inflate(.25, 0, .25);
            int minX = SectionPos.blockToSectionCoord(box.minX), maxX = SectionPos.blockToSectionCoord(box.maxX);
            int minY = SectionPos.blockToSectionCoord(box.minY), maxY = SectionPos.blockToSectionCoord(box.maxY);
            int minZ = SectionPos.blockToSectionCoord(box.minZ), maxZ = SectionPos.blockToSectionCoord(box.maxZ);
            boolean near = false;
            for (int x = minX; x <= maxX && !near; x++) {
                for (int z = minZ; z <= maxZ && !near; z++) {
                    for (int y = minY; y <= maxY && !near; y++) near = triggers.computeIfAbsent(SectionPos.asLong(x, y, z), this::hasTrigger);
                }
            }
            if (!near) return false;
            for (BlockPos pos : BlockPos.betweenClosed(box)) {
                BlockState state = level.getBlockState(pos);
                if (isTrigger(state) && (entity instanceof VehicleEntity || !state.is(Blocks.DETECTOR_RAIL))) return true;
            }
            return false;
        }

        private boolean hasTrigger(long section) {
            ChunkHolder holder = level.getChunkSource().getVisibleChunkIfPresent(
                    ChunkPos.pack(SectionPos.x(section), SectionPos.z(section)));
            ChunkAccess chunk = holder == null ? null : holder.getChunkIfPresent(ChunkStatus.FULL);
            int index = level.getSectionIndexFromSectionY(SectionPos.y(section));
            return chunk != null && index >= 0 && index < chunk.getSectionsCount()
                    && chunk.getSection(index).maybeHas(MobPass::isTrigger);
        }

        /** Only the first contact changes the block. */
        private static boolean isTrigger(BlockState state) {
            return state.getBlock() instanceof BasePressurePlateBlock
                    ? !state.getValueOrElse(BlockStateProperties.POWERED, false) && state.getValueOrElse(BlockStateProperties.POWER, 0) == 0
                    : (state.is(Blocks.TRIPWIRE) || state.is(Blocks.DETECTOR_RAIL)) && !state.getValue(BlockStateProperties.POWERED);
        }

        /** A landing block stands in the way of every later mob. An anvil also hurts what it falls through. */
        private static boolean lands(FallingBlockEntity block) {
            BlockState state = block.getBlockState();
            return state.is(BlockTags.ANVIL) || state.getBlock() instanceof ConcretePowderBlock
                    || !block.level().noCollision(block, block.getBoundingBox()
                            .expandTowards(block.getDeltaMovement().subtract(0, block.getGravity(), 0)));
        }

        private boolean vanillaTree(Entity entity) {
            if (!entity.getClass().getName().startsWith("net.minecraft.")
                    || !EntityType.getKey(entity.getType()).getNamespace().equals("minecraft")) return false;
            for (Entity rider : entity.getPassengers()) if (!vanillaTree(rider)) return false;
            return true;
        }

        @Override public MobContacts contacts() { return visits.contacts; }

        private void wave() {
            if (shared == 0) {
                for (int i = 0; i < count; i++) visits.seqs[ranks[i]] = 0;
                count = 0;
                rush = 0;
                return;
            }
            long begin = System.nanoTime() - others.spent;
            if (visits.turns == null) {
                visits.turns = new MobTurn[MobBatch.WAVE];
                visits.contacts = new MobContacts();
            }
            waveIdentity = new Object();
            try {
                if (!visits.worker.tryReadInParts(count, 32, this::publish)) publish(0, count);
                visits.contacts.plan(visits.turns, count);
                visits.worker.runMobTurns(count, this);
                long elapsed = System.nanoTime() - others.spent - begin;
                visits.phases[ranks[0]].nanos += elapsed % count;
                long share = elapsed / count;
                for (int i = 0; i < count; i++) {
                    visits.phases[ranks[i]].nanos += share;
                    streams.advance(visits.turns[i].draws);
                }
            } finally {
                for (int i = 0; i < count; i++) if (visits.turns[i] != null) visits.turns[i].clear();
                count = shared = 0;
                rush = 0;
            }
        }

        private void publish(int from, int to) {
            for (int i = from; i < to; i++) {
                MobTurn turn = visits.turns[i];
                if (turn == null) visits.turns[i] = turn = new MobTurn();
                int rank = ranks[i];
                turn.wave = waveIdentity;
                turn.rush = rush;
                if (visits.seqs[rank] == HELD) turn.hold(visits.entities[rank]);
                else if (!turn.publish(visits.entities[rank], activationTick)) visits.seqs[rank] = 0;
            }
        }

        @Override public void run(int index, Consumer<String> gate) {
            var worker = (RegionWorkerThread) Thread.currentThread();
            int rank = ranks[index];
            if (visits.seqs[rank] == 0) return;
            var phase = visits.phases[rank];
            MobTurn turn = visits.turns[index];
            Object causal = worker.causalStep;
            if (causal == null) worker.causalStep = visits.worker.causalStep;
            worker.unitRuntime = RegionizedServer.this;
            worker.currentDomain = phase.region.domain;
            worker.currentRegion = phase.region;
            worker.islandDispatchInFlight = true;
            turn.enter(worker, visits.worker, gate);
            CrowdRandom random = worker.enterVisit(streams, rank);
            try {
                turn.contact.apply();
                tickTurn(phase, visits.entities[rank], tickRate, range);
            } finally {
                try {
                    turn.draws = random.leave();
                    turn.leave(worker);
                } finally {
                    worker.currentRegion = null;
                    worker.currentDomain = null;
                    worker.unitRuntime = null;
                    worker.islandDispatchInFlight = false;
                    worker.causalStep = causal;
                    if (causal == null) {
                        worker.chunkCache.clear();
                        worker.clearReadMemos();
                    }
                }
            }
        }

        @Override public boolean settled(int index) { return !visits.turns[index].changedSection(); }

        @Override public void apply(int index, String reason) {
            MobTurn turn = visits.turns[index];
            int rank = ranks[index];
            others.until(rank);
            if (reason == null && !turn.contact.blocked() && !turn.hasEffects()) return;
            RegionScheduler.throwWorkerFailureIfAny();
            var phase = visits.phases[rank];
            serial.selectRegion(phase.region);
            if (!turn.contact.blocked()) {
                turn.apply(visits.entities[rank]);
                return;
            }
            // Only now have all earlier contacts moved and pushed.
            if (!others.owns(visits.entities[rank], phase)) return;
            if (visits.seqs[rank] == SHARED) MobTurn.ordered("contact");
            CrowdRandom random = visits.worker.enterVisit(streams, rank);
            try {
                tickTurn(phase, visits.entities[rank], tickRate, range);
            } finally {
                turn.draws = random.leave();
            }
        }
    }

    private void tickTurn(IslandEntityRegionPhase phase, Entity actor, TickRateManager tickRate, LongPredicate range) {
        tickOne(phase.region, actor, level, tickRate, range, phase.gate);
    }

    /** Ordered (entity, phase at the cut) pairs. Only the idle frame is worker-reachable. */
    static final class IslandVisits implements AutoCloseable {
        // Bound idle memory, not gameplay: an oversized cut still grows normally.
        private static final int MAX_RETAINED = 4096;
        private static final Entity[] NO_ENTITIES = new Entity[0];
        private static final IslandEntityRegionPhase[] NO_PHASES = new IslandEntityRegionPhase[0];

        private final RegionWorkerThread worker;
        private final ArrayList<IslandEntityRegionPhase> ordered = new ArrayList<>();
        private final Long2ObjectOpenHashMap<IslandEntityRegionPhase> byKey = new Long2ObjectOpenHashMap<>();
        private Entity[] entities = NO_ENTITIES;
        private IslandEntityRegionPhase[] phases = NO_PHASES;
        /** EntityTickList numbers of {@link #entities} until {@link #sortByListOrder}. */
        private long[] seqs = LongArrays.EMPTY_ARRAY;
        private MobTurn[] turns;
        private MobContacts contacts;
        // Keep the last in-budget arrays while a larger cut is active.
        private Entity[] retainedEntities;
        private IslandEntityRegionPhase[] retainedPhases;
        private long[] retainedSeqs;
        private int size;

        private IslandVisits(RegionWorkerThread worker) {
            this.worker = worker;
        }

        private static IslandVisits take(RegionWorkerThread worker) {
            IslandVisits visits = worker.idleIslandVisits;
            if (visits == null) return new IslandVisits(worker);
            worker.idleIslandVisits = null;
            return visits;
        }

        private void add(Entity entity, IslandEntityRegionPhase phase, long seq) {
            if (size == entities.length) {
                // Keep old arrays intact if any allocation fails.
                Entity[] grown = grow(entities);
                IslandEntityRegionPhase[] grownPhases = grow(phases);
                long[] grownSeqs = Arrays.copyOf(seqs, grown.length);
                if (size == MAX_RETAINED) {
                    retainedEntities = entities;
                    retainedPhases = phases;
                    retainedSeqs = seqs;
                }
                entities = grown;
                phases = grownPhases;
                seqs = grownSeqs;
            }
            entities[size] = entity;
            phases[size] = phase;
            seqs[size] = seq;
            size++;
        }

        /** Sort cut in EntityTickList order; phases are listed at first appearance. */
        private void sortByListOrder() {
            long[] s = seqs;
            Entity[] e = entities;
            IslandEntityRegionPhase[] p = phases;
            it.unimi.dsi.fastutil.Arrays.quickSort(0, size, (a, b) -> Long.compare(s[a], s[b]), (a, b) -> {
                long seq = s[a]; s[a] = s[b]; s[b] = seq;
                Entity entity = e[a]; e[a] = e[b]; e[b] = entity;
                IslandEntityRegionPhase phase = p[a]; p[a] = p[b]; p[b] = phase;
            });
            for (int i = 0; i < size; i++) {
                IslandEntityRegionPhase phase = p[i];
                if (!phase.listed) {
                    phase.listed = true;
                    ordered.add(phase);
                }
            }
        }

        private static <T> T[] grow(T[] slots) {
            int n = slots.length;
            if (n < MAX_RETAINED && n + (n >> 1) > MAX_RETAINED) {
                return Arrays.copyOf(slots, MAX_RETAINED);
            }
            return ObjectArrays.grow(slots, Math.max(16, n + 1));
        }

        @Override public void close() {
            boolean keep = byKey.size() <= 1024;
            ordered.clear();
            byKey.clear();
            if (retainedEntities != null) {
                entities = retainedEntities;
                phases = retainedPhases;
                seqs = retainedSeqs;
                retainedEntities = null;
                retainedPhases = null;
                retainedSeqs = null;
                size = entities.length;
            }
            Arrays.fill(entities, 0, size, null);
            Arrays.fill(phases, 0, size, null);
            size = 0;
            // A nested pass may already have returned a usable frame.
            if (keep && (worker.idleIslandVisits == null || entities.length >= worker.idleIslandVisits.entities.length)) {
                worker.idleIslandVisits = this;
            }
        }
    }

    private static final class IslandEntityRegionPhase {
        final Region region;
        final EntityChunkGate gate;
        boolean listed;
        boolean claimed;
        boolean stamped;
        long nanos;

        IslandEntityRegionPhase(Region region, EntityChunkGate gate) {
            this.region = region;
            this.gate = gate;
        }
    }

    private void tickOne(Region region, Entity e, ServerLevel lvl, TickRateManager trm,
                         LongPredicate readTickingRange, EntityChunkGate gate) {
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> tickOneAdmitted(region, e, lvl, trm, readTickingRange, gate));
    }

    private boolean fabrolia$fishingOwnerIsRemote(Region region, ServerPlayer owner) {
        if (owner.level() != level) return true;
        IslandRegistry.PIsland hookIsland = region.domain == null ? null : region.domain.owner;
        return hookIsland == null || hookIsland.retired
                || islandOwnerOfChunk(owner.chunkPosition().pack()) != hookIsland;
    }

    /** Only this fence reason can be satisfied by a pair of claims. Keep the original source until admission. */
    record PetLanding(RegionizedServer runtime, IslandRegistry.PIsland source, Entity pet) implements BooleanSupplier {
        @Override public boolean getAsBoolean() {
            return runtime.fabrolia$admitFencedTick(pet, runtime.level);
        }
    }

    /** Re-check live ticking admission with the source held. The chunk pump may have moved either endpoint. */
    private boolean fabrolia$admitFencedTick(Entity entity, ServerLevel sourceLevel) {
        ServerChunkCache source = sourceLevel.getChunkSource();
        while (source.mainThreadProcessor.pollTask()) {
            // drain queued main-thread chunk work before re-checking admission
        }
        if (entity.level() != sourceLevel || entity.isRemoved()
                || sourceLevel.getEntity(entity.getId()) != entity) return false;
        long chunkKey = entity.chunkPosition().pack();
        return source.chunkMap.getDistanceManager().inEntityTickingRange(chunkKey)
                && fabrolia$ownChunkFull(source, chunkKey);
    }

    /**
     * Vanilla invariant: a ticked entity's own chunk is FULL. Under c2me / deferred
     * status transitions, an entity can remain in the region list after its holder
     * drops below FULL; ticking it would bridge-load its own detached chunk while
     * holding the island claim that Main's fence waits on. Live read (never memoized),
     * and not {@code getTickingChunk()} which c2me can flap.
     */
    static boolean fabrolia$ownChunkFull(ServerChunkCache source, long packed) {
        ChunkHolder h = source.getVisibleChunkIfPresent(packed);
        return h != null && h.getChunkIfPresent(ChunkStatus.FULL) != null;
    }

    private static final long OWN_CHUNK_GATE_LOG_INTERVAL_NANOS = 10_000_000_000L;
    private static final LongAdder OWN_CHUNK_GATE_SKIPS = new LongAdder();
    private static final AtomicLong OWN_CHUNK_GATE_LOG_NANOS = new AtomicLong();
    private static final AtomicLong OWN_CHUNK_GATE_REPORTED = new AtomicLong();

    private static void noteOwnChunkGateSkip(ServerLevel level, Entity e, long packed) {
        OWN_CHUNK_GATE_SKIPS.increment();
        long now = System.nanoTime();
        long last = OWN_CHUNK_GATE_LOG_NANOS.get();
        if (last != 0L && now - last < OWN_CHUNK_GATE_LOG_INTERVAL_NANOS) return;
        if (!OWN_CHUNK_GATE_LOG_NANOS.compareAndSet(last, now)) return;
        long total = OWN_CHUNK_GATE_SKIPS.sum();
        long sinceLast = Math.max(0L, total - OWN_CHUNK_GATE_REPORTED.getAndSet(total));
        LOGGER.warn("[region-tick] own-chunk gate skipped {} entity tick(s) since last report (total={}); "
                        + "latest {} #{} in {} chunk [{},{}] whose holder is below FULL while the ticket view says entity-ticking",
                sinceLast, total, e.getType(), e.getId(), level.dimension().identifier(),
                ChunkPos.getX(packed), ChunkPos.getZ(packed));
    }

    /** Run vanilla admission and tick for one entity; tick token deduplicates migrations. */
    private void tickOneAdmitted(Region region, Entity e, ServerLevel lvl, TickRateManager trm,
                                 LongPredicate readTickingRange, EntityChunkGate gate) {
        if (e == null) return;
        if (e.isRemoved()) {
            dropFromRegion(region, e);
            return;
        }
        long packed = e.chunkPosition().pack();
        long curKey = regionizer.grid.keyFor(packed);
        RegionKeyed keyed = (RegionKeyed) e;
        if (curKey != region.gridKey && keyed.fabrolia$getRegionKey() != curKey) {
            indexMove(e, region, curKey);
        }
        if (!keyed.fabrolia$tryMarkRegionTick(region.domain.tickToken())) return;
        if (trm.isEntityFrozen(e)) return;
        if (((ParallelProcessor.TickGuard) e).fabrolia$tickLease().isArrivalPending()) return;
        // A queued portal transfer has already left this side.
        if (keyed instanceof ParallelProcessor.TickGuard tg && tg.fabrolia$isPortalPending()) return;
        boolean directPlayer = e instanceof ServerPlayer;
        boolean containsPlayerTick = ParallelProcessor.containsServerPlayerTick(e);
        // Memoize ticket-view eligibility per chunk so entities in the same chunk agree.
        if (!directPlayer && !gate.permits(packed, curKey, readTickingRange)) {
            // Vanilla runs checkDespawn before the range gate; only the tick is range-gated. Without it far mobs
            // would never despawn and fill the mob cap. Per-tick functions run for such entities too.
            e.checkDespawn();
            IslandFunctionHead.entityTicked((FunctionPassMark) e);
            return;
        }
        // Detached chunk: absent from vanilla's tick list (neither tick nor checkDespawn).
        if (!directPlayer && !fabrolia$ownChunkFull(lvl.getChunkSource(), packed)) {
            noteOwnChunkGateSkip(lvl, e, packed);
            return;
        }

        Entity vehicle = e.getVehicle();
        if (vehicle != null) {
            // A portal-pending vehicle reads as removed. Skip its passengers instead of dismounting them: Main's
            // deferred teleport takes them along and seats them again.
            if (vehicle instanceof ParallelProcessor.TickGuard vg && vg.fabrolia$isPortalPending()) {
                return;
            }
            if (!vehicle.isRemoved() && vehicle.hasPassenger(e)) {
                // Vanilla runs checkDespawn for every tick-list entity before skipping riders; it also resets
                // noActionTime, without which a rider could no longer join a raid.
                if (!directPlayer) {
                    e.checkDespawn();
                    if (e.isRemoved()) dropFromRegion(region, e);
                }
                return;
            }
            e.stopRiding();
        }

        // A supported direct player runs on its island, after vanilla's checkDespawn. Unsupported subclasses, vehicle
        // trees and session transitions fall through to the MAIN_SYNC lane.
        if (directPlayer) {
            e.checkDespawn();
            if (e.isRemoved()) {
                dropFromRegion(region, e);
                return;
            }
            if (AsyncIslandPlayerTicks.tryRunEarly(region, (ServerPlayer) e)) {
                return;
            }
        }

        // A moved or new golem can need another island that this unit did not claim at admission.
        if (asyncActive && CopperIslandClaims.treeNeedsMain(this, region.domain.owner, e)) {
            RegionScheduler.queueMainSyncJoinedTick(e, () -> fabrolia$admitFencedTick(e, lvl), null);
            return;
        }
        if (e instanceof FishingHook hook
                && hook.getPlayerOwner() instanceof ServerPlayer serverOwner
                && fabrolia$fishingOwnerIsRemote(region, serverOwner)) {
            RegionScheduler.queueMainSyncFencedTick(e, () -> fabrolia$admitFencedTick(e, lvl), null);
            return;
        }
        // Vanilla's tick reads and writes the bed: its island must be quiescent too, hence the global fence.
        if (ParallelProcessor.sleepsOutsideIsland(e, this, region.domain.owner)) {
            RegionScheduler.queueMainSyncFencedTick(e, () -> fabrolia$admitFencedTick(e, lvl), null);
            return;
        }
        // A pet may teleport to its owner within its own tick, into another island.
        boolean distantPet = ParallelProcessor.teleportsToOwnerOutsideIsland(e, this, region.domain.owner);
        if (distantPet && !RegionScheduler.petWillMiss(e, this)) {
            RegionScheduler.queueMainSyncFencedTick(e, new PetLanding(this, region.domain.owner, e), null);
            return;
        }
        if (ParallelProcessor.leashedOutsideIsland(e, this, region.domain.owner)) {
            RegionScheduler.queueMainSyncFencedTick(e, () -> fabrolia$admitFencedTick(e, lvl), null);
            return;
        }
        if (e instanceof PrimedTnt tnt && TntExplosionFootprint.requiresGlobalFence(this, region, tnt)) {
            RegionScheduler.queueMainSyncFencedTick(e, () -> fabrolia$admitFencedTick(e, lvl), null);
            return;
        }
        if (TntExplosionFootprint.explosiveTreeLeavesIsland(this, region, e)) {
            RegionScheduler.queueMainSyncFencedTick(e, () -> fabrolia$admitFencedTick(e, lvl), null);
            return;
        }
        if (ParallelProcessor.usesDistantPortal(e)) {
            RegionScheduler.queueMainSyncFencedTick(e, () -> fabrolia$admitFencedTick(e, lvl), null);
            return;
        }
        if (ParallelProcessor.leadsSpectatorsThroughPortal(e)) {
            RegionScheduler.queueMainSyncFencedTick(e, () -> fabrolia$admitFencedTick(e, lvl), null);
            return;
        }
        if (ParallelProcessor.exitsTheEnd(e)) {
            RegionScheduler.queueMainSyncFencedTick(e, () -> fabrolia$admitFencedTick(e, lvl), null);
            return;
        }
        // The checks above know only a portal the entity stands in; a projectile enters and uses one in one tick.
        if (EntityStepReach.needsFence(this, region, e)) {
            RegionScheduler.queueMainSyncFencedTick(e, () -> fabrolia$admitFencedTick(e, lvl), null);
            return;
        }
        // A tree that carries a player ticks on Main at this place of the serial pass, not after the unit.
        if (containsPlayerTick && !directPlayer && !ParallelProcessor.requiresMainThreadBesidesPlayers(e)
                && RegionScheduler.tryTickRiddenTreeInOrder(this, region, e)) {
            return;
        }
        if (containsPlayerTick || ParallelProcessor.requiresMainThread(e)) {
            RegionScheduler.queueMainSyncTick(e);
            return;
        }

        e.checkDespawn();
        if (e.isRemoved()) {
            dropFromRegion(region, e);
            return;
        }
        if (distantPet) {
            var worker = (RegionWorkerThread) Thread.currentThread();
            var previous = worker.petWithoutLanding;
            worker.petWithoutLanding = e;
            try {
                ParallelProcessor.tickEntity(lvl, e, true);
            } finally {
                worker.petWithoutLanding = previous;
            }
        } else ParallelProcessor.tickEntity(lvl, e, true);
    }
}
