package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.entity.ProjectileOwnerAccessor;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor;
import com.axalotl.fabrolia.common.parallelised.utils.LoadedPearlIndexAccess;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.feature.EndPlatformFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Atomic cross-dimension arrival cohorts.
 *
 * <p>Destination-side teleport effects (platform regen, entity insertion) are staged on the source
 * domain while the source tick runs vanilla-exact. At source-phase end the stage seals into one
 * ordered cohort routed to the destination owner (island arrivals queue or level global queue),
 * which publishes the whole batch at its next phase head before scheduled ticks and entities.
 * This prevents racing the destination's entity iteration and avoids splitting cohorts or running
 * duplicate platform regens against stale blocks.
 */
public final class CrossDimArrivals {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-XDim");

    /**
     * Destination keeps vanilla radius-3 PORTAL semantics; frozen source handoff uses radius 1 (loading only, no
     * ENTITY_TICKING).
     */
    static final int DESTINATION_LEASE_RADIUS = 3;
    static final int PENDING_SOURCE_LEASE_RADIUS = 1;

    /**
     * One staged destination-side op in vanilla order. {@code sourceTick} is only comparable within the
     * same {@code sourceDomain} (island gen, or 0 for wall clock; -1 delivers immediately).
     * {@code entity} is non-null only for {@code kind=="entity"} and is read by {@link EndPlatformHandoff}.
     */
    public record StagedOp(ServerLevel dest, long chunkKey, Runnable op, String kind,
                           long sourceTick, long sourceDomain, Entity entity,
                           RouteReceipt routeReceipt, BlockPos regenPos, boolean regenDrops) {
        public StagedOp {
            if (routeReceipt == null) routeReceipt = RouteReceipt.ACCEPTED_RECEIPT;
        }

        public StagedOp(ServerLevel dest, long chunkKey, Runnable op, String kind,
                        long sourceTick, long sourceDomain, Entity entity, RouteReceipt receipt) {
            this(dest, chunkKey, op, kind, sourceTick, sourceDomain, entity, receipt, null, false);
        }

        public StagedOp(ServerLevel dest, long chunkKey, Runnable op, String kind,
                        long sourceTick, long sourceDomain, Entity entity) {
            this(dest, chunkKey, op, kind, sourceTick, sourceDomain, entity, RouteReceipt.ACCEPTED_RECEIPT);
        }

        public StagedOp(ServerLevel dest, long chunkKey, Runnable op, String kind,
                        long sourceTick, long sourceDomain) {
            this(dest, chunkKey, op, kind, sourceTick, sourceDomain, null, RouteReceipt.ACCEPTED_RECEIPT);
        }

        StagedOp withRouteReceipt(RouteReceipt receipt) {
            return new StagedOp(dest, chunkKey, op, kind, sourceTick, sourceDomain, entity, receipt, regenPos, regenDrops);
        }
    }

    /** Visibility receipt shared by every destination bucket of one seal. */
    static final class RouteReceipt {
        private static final int OFFERING = 0;
        private static final int ACCEPTED = 1;
        private static final int CANCELLED = 2;
        private static final RouteReceipt ACCEPTED_RECEIPT = new RouteReceipt(ACCEPTED);

        private final AtomicInteger state;

        private RouteReceipt() {
            this(OFFERING);
        }

        private RouteReceipt(int initial) {
            state = new AtomicInteger(initial);
        }

        void accept() {
            if (!state.compareAndSet(OFFERING, ACCEPTED)) {
                throw new IllegalStateException("cross-dimension route was already decided");
            }
        }

        void cancel() {
            state.compareAndSet(OFFERING, CANCELLED);
        }

        boolean awaitAccepted() {
            int observed;
            while ((observed = state.get()) == OFFERING) {
                Thread.onSpinWait();
            }
            return observed == ACCEPTED;
        }
    }

    /**
     * Offered cohort whose queue nodes wait on {@code receipt} until {@link #commit()};
     * {@link #cancel} logically removes all unentered buckets even after a partial offer.
     */
    static final class PreparedSeal {
        private static final PreparedSeal EMPTY = new PreparedSeal(null);

        private final RouteReceipt receipt;
        private NetherSourceCohorts.Prepared<?> nether;

        private PreparedSeal(RouteReceipt receipt) {
            this.receipt = receipt;
        }

        void commit() {
            if (nether != null) nether.commit();
            if (receipt == null) return;
            receipt.accept();
        }

        Throwable cancel(Throwable primary) {
            Throwable failure = selectFailure(primary);
            if (nether != null) failure = nether.cancel(failure);
            if (receipt != null) {
                try {
                    receipt.cancel();
                } catch (Throwable cleanup) {
                    failure = selectFailure(FailStops.mergeFailure(failure, cleanup));
                }
            }
            return failure;
        }
    }

    /** Re-entrancy latch: staging mixins pass through to vanilla while publishing. */
    public static final ThreadLocal<Boolean> PUBLISHING = ThreadLocal.withInitial(() -> false);

    /**
     * Discards a destination-refused arrival (duplicate UUID or cancelled join event) so any
     * {@link EndPlatformHandoff} tracker waiting for its landing settles instead of waiting forever.
     */
    public static void discardRejectedArrival(ServerLevel destination, Entity entity) {
        LOGGER.warn("[cross-dim] {} refused staged arrival {} {}; dropped as vanilla does",
                destination == null ? "?" : destination.dimension().identifier(),
                entity.getType(), entity.getUUID());
        entity.discard();
    }

    /** Source {epoch, clock domain} carried across a between-unit Nether transfer body. */
    public static final ThreadLocal<long[]> CARRIED_SOURCE = new ThreadLocal<>();

    private CrossDimArrivals() {}

    /**
     * Registers pending cross-dim pearl copies (queued or published-but-unticked) on {@code owner}
     * before logout save, since cross-level {@code setOwner} cannot register them until their first tick.
     * Caller holds the all-level island fence; does not publish or reorder queues.
     */
    public static int registerPendingPearls(ServerPlayer owner) {
        int[] registered = new int[1];
        RegionScheduler.runSuccessBodyIfHealthy(() -> registered[0] = fabrolia$registerPendingPearlsEntered(owner));
        return registered[0];
    }

    private static int fabrolia$registerPendingPearlsEntered(ServerPlayer owner) {
        UUID ownerUuid = owner.getUUID();
        IdentityHashMap<ThrownEnderpearl, Boolean> seen = new IdentityHashMap<>();
        for (RegionizedServer rs : new ArrayList<>(RegionScheduler.allLevels())) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                Object manager = ((ServerLevelEntityManagerAccessor) rs.level).fabrolia$entityManager();
                ((LoadedPearlIndexAccess) manager).fabrolia$forEachResidentPearl(
                        pearl -> fabrolia$registerPearlIfHealthy(pearl, owner, ownerUuid, seen));
            });
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> fabrolia$registerPendingPearls(rs.globalDomain.crossDimStage, owner, ownerUuid, seen));
            for (IslandRegistry.PIsland island : rs.islandRegistry.islands()) {
                RegionScheduler.runSuccessBodyIfHealthy(
                        () -> fabrolia$registerPendingPearls(island.domain.crossDimStage, owner, ownerUuid, seen));
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    synchronized (island.pendingArrivals) {
                        fabrolia$registerPendingPearls(island.pendingArrivals, owner, ownerUuid, seen);
                    }
                });
            }
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                synchronized (rs.globalArrivalsLock) {
                    fabrolia$registerPendingPearls(rs.globalArrivals, owner, ownerUuid, seen);
                }
            });
        }
        return seen.size();
    }

    private static void fabrolia$registerPendingPearls(
            Iterable<StagedOp> ops, ServerPlayer owner, UUID ownerUuid,
            IdentityHashMap<ThrownEnderpearl, Boolean> seen) {
        for (StagedOp op : ops) {
            if (op.entity() instanceof ThrownEnderpearl pearl) {
                fabrolia$registerPearlIfHealthy(pearl, owner, ownerUuid, seen);
            }
        }
    }

    private static void fabrolia$registerPearlIfHealthy(
            ThrownEnderpearl pearl, ServerPlayer owner, UUID ownerUuid,
            IdentityHashMap<ThrownEnderpearl, Boolean> seen) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> fabrolia$registerPearl(pearl, owner, ownerUuid, seen));
    }

    private static void fabrolia$registerPearl(
            ThrownEnderpearl pearl, ServerPlayer owner, UUID ownerUuid,
            IdentityHashMap<ThrownEnderpearl, Boolean> seen) {
        if (pearl.isRemoved() || seen.containsKey(pearl)) {
            return;
        }
        EntityReference<Entity> reference = ((ProjectileOwnerAccessor) (Object) pearl).fabrolia$getOwnerReference();
        if (reference == null || !ownerUuid.equals(reference.getUUID())) {
            return;
        }
        seen.put(pearl, Boolean.TRUE);
        owner.registerEnderPearl(pearl);
    }

    public static boolean islandOwnedDestination(RegionizedServer destRs, long chunkKey) {
        return destRs.islandOwnerOfChunk(chunkKey) != null;
    }

    /**
     * Physical Main: inserts immediately if {@code chunkKey} is unowned or Main holds its owning island,
     * unless an earlier staged op (e.g. an End platform) is still pending in the same source domain.
     */
    public static boolean mainInsertsAtOnce(RegionizedServer destRs, long chunkKey) {
        IslandRegistry.PIsland owner = destRs.islandOwnerOfChunk(chunkKey);
        if (owner == null) return true;
        if (!IslandCommands.fenceWindowHeld() && !IslandCommands.mainHolds(owner)
                && !IslandCommands.mainFenceOwns(owner)) return false;
        EpochDomain source = currentSourceDomain();
        return source == null || source.crossDimStage.isEmpty();
    }

    /** Seals global stages that did not run an entity batch (e.g. empty End or frozen game). Main post-tick. */
    static void sealAtPostTickBoundary() {
        for (RegionizedServer rs : RegionScheduler.publishedLevels()) {
            if (!rs.globalDomain.crossDimStage.isEmpty()) {
                RegionScheduler.runSuccessBodyIfHealthy(rs::sealGlobalStage);
            }
        }
    }

    /** Stages a destination op on the current execution domain's buffer, preserving order. */
    public static void stage(ServerLevel dest, long chunkKey, Runnable op, String kind, Entity entity) {
        stage(dest, chunkKey, op, kind, entity, null, false);
    }

    public static void stagePlatform(ServerLevel dest, BlockPos pos, boolean dropResources) {
        var immutable = pos.immutable();
        long chunk = ChunkPos.containing(immutable).pack();
        stage(dest, chunk, () -> EndPlatformFeature.createEndPlatform(dest, immutable, dropResources),
                "regen", null, immutable, dropResources);
    }

    private static void stage(ServerLevel dest, long chunkKey, Runnable op, String kind,
                              Entity entity, BlockPos regenPos, boolean regenDrops) {
        EpochDomain d = currentSourceDomain();
        if (d == null) {
            if (EndArrivalSavedData.stageFallback(dest, chunkKey, op, kind, entity, regenPos, regenDrops)) return;
            // Outside scheduler context (boot, datagen, foreign thread): run vanilla path inline.
            runPublished(op);
            return;
        }
        long[] carried = CARRIED_SOURCE.get();
        long srcTick;
        long srcDomain;
        if (carried != null) {
            // Preserve the source island tick for main-deferred portal teleports instead of collapsing to wall time.
            srcTick = carried[0];
            srcDomain = carried[1];
        } else {
            srcTick = IslandClock.contextTime();
            srcDomain = domainKeyOf(d);
            if (srcTick < 0) {
                srcTick = IslandClock.wallTime(dest);
                srcDomain = 0;
            }
        }
        d.crossDimStage.add(new StagedOp(dest, chunkKey, op, kind, srcTick, srcDomain,
                entity, RouteReceipt.ACCEPTED_RECEIPT, regenPos, regenDrops));
    }

    /** Clock-domain key: owning island's gen (unique per incarnation), or 0 for wall/global. */
    public static long domainKeyOf(EpochDomain d) {
        return d != null && d.owner != null ? d.owner.gen : 0L;
    }

    private static EpochDomain currentSourceDomain() {
        Thread t = Thread.currentThread();
        if (t instanceof RegionWorkerThread w) {
            Region cur = w.currentRegion;
            if (cur != null && cur.domain != null) return cur.domain;
            return w.currentDomain;
        }
        var server = RegionScheduler.getServer();
        if (server != null && server.isSameThread()) {
            ServerLevel src = RegionScheduler.mainCurrentLevel;
            if (src != null) {
                RegionizedServer rs = RegionScheduler.forLevel(src);
                if (rs != null) return rs.globalDomain;
            }
        }
        return null;
    }

    /** Seals and routes {@code d}'s open stage as one cohort. Called only from a healthy source-phase tail. */
    public static void seal(EpochDomain d) {
        PreparedSeal prepared = prepareSeal(d);
        commitPreparedSeal(prepared);
    }

    /** Offers every bucket while keeping it non-executable until {@link PreparedSeal#commit()}. */
    static PreparedSeal prepareSeal(EpochDomain d) {
        NetherSourceCohorts.Prepared<?> nether = NetherPortalTransfers.prepareSeal(d);
        if ((d == null || d.crossDimStage.isEmpty()) && nether.isEmpty()) return PreparedSeal.EMPTY;
        PreparedSeal prepared = null;
        try {
            ArrayList<StagedOp> batch = new ArrayList<>(8);
            if (d != null) {
                StagedOp op;
                while ((op = d.crossDimStage.poll()) != null) batch.add(op);
            }
            prepared = batch.isEmpty() ? new PreparedSeal(null) : prepareRoute(batch);
            prepared.nether = nether;
            return prepared;
        } catch (Throwable thrown) {
            Throwable failure = selectFailure(thrown);
            if (prepared != null) failure = prepared.cancel(failure);
            failure = nether.cancel(failure);
            FailStops.<RuntimeException>rethrow(failure);
            return PreparedSeal.EMPTY;
        }
    }

    /** Commits the cohort in the scheduler's success cut; cancels the OFFERING receipt on failure. */
    private static void commitPreparedSeal(PreparedSeal prepared) {
        Throwable failure = null;
        try {
            if (RegionScheduler.isActive()) {
                RegionScheduler.commitSuccessIfHealthy(prepared::commit);
            } else {
                prepared.commit();
            }
            return;
        } catch (Throwable thrown) {
            failure = selectFailure(thrown);
        }
        failure = prepared.cancel(failure);
        FailStops.<RuntimeException>rethrow(selectFailure(failure));
    }

    private record RouteTarget(IslandRegistry.PIsland owner, ArrayList<StagedOp> ops) {}

    private static PreparedSeal prepareRoute(ArrayList<StagedOp> batch) {
        RouteReceipt receipt = new RouteReceipt();
        try {
            ArrayList<StagedOp> offered = new ArrayList<>(batch.size());
            for (StagedOp op : batch) offered.add(op.withRouteReceipt(receipt));
            ArrayList<StagedOp> inline = offerRoutes(offered, false);
            // Queued destinations stay OFFERING until all inline work succeeds.
            if (inline != null) {
                for (StagedOp op : inline) {
                    RegionScheduler.runSuccessBodyIfHealthy(() -> runPublished(op.op()));
                }
            }
            return new PreparedSeal(receipt);
        } catch (Throwable failure) {
            Throwable winner = selectFailure(failure);
            try {
                receipt.cancel();
            } catch (Throwable cleanup) {
                winner = selectFailure(FailStops.mergeFailure(winner, cleanup));
            }
            FailStops.<RuntimeException>rethrow(winner);
            return PreparedSeal.EMPTY;
        }
    }

    /**
     * Re-resolves each destination batch under topology routing admission. A foreign router seeing
     * an in-progress rebuild retains the batch on Main instead of waiting while holding a source claim.
     */
    private static ArrayList<StagedOp> offerRoutes(ArrayList<StagedOp> ordered, boolean prepend) {
        IdentityHashMap<ServerLevel, RegionizedServer> destinations = new IdentityHashMap<>();
        IdentityHashMap<RegionizedServer, ArrayList<StagedOp>> batches = new IdentityHashMap<>();
        ArrayList<StagedOp> inline = null;
        for (StagedOp op : ordered) {
            if (!destinations.containsKey(op.dest())) {
                destinations.put(op.dest(), RegionScheduler.forLevel(op.dest()));
            }
            RegionizedServer destination = destinations.get(op.dest());
            if (destination == null) {
                if (inline == null) inline = new ArrayList<>();
                inline.add(op);
            } else {
                batches.computeIfAbsent(destination, rs -> new ArrayList<>()).add(op);
            }
        }
        for (var entry : batches.entrySet()) {
            RegionizedServer destination = entry.getKey();
            destination.enterTrackingTopologyRouting();
            try {
                synchronized (destination.globalArrivalsLock) {
                    var transition = destination.trackingTopologyTransitionReceipt();
                    // Follow any retained global prefix so fresh offers cannot overtake older traffic.
                    var current = (transition != null && transition.owner != Thread.currentThread())
                            || (!prepend && !destination.globalArrivals.isEmpty())
                            ? null : currentTargets(destination, entry.getValue());
                    ArrayList<StagedOp> global = current == null
                            ? entry.getValue() : offerCurrentTargets(current, prepend);
                    if (global != null) {
                        if (prepend) {
                            prependGlobalLane(destination.globalArrivals, destination.globalArrivalsLock, global);
                        } else {
                            appendGlobalLane(destination.globalArrivals, destination.globalArrivalsLock, global);
                        }
                    }
                }
            } finally {
                destination.exitTrackingTopologyRouting();
            }
        }
        return inline;
    }

    /** Caller holds routing admission and {@code globalArrivalsLock}. */
    private static ArrayList<RouteTarget> currentTargets(RegionizedServer destination, ArrayList<StagedOp> ordered) {
        var snapshot = destination.arrivalOwnerSnapshot();
        IdentityHashMap<IslandRegistry.PIsland, ArrayList<StagedOp>> buckets = new IdentityHashMap<>();
        for (StagedOp op : ordered) {
            EpochDomain domain = snapshot == null ? null
                    : snapshot.get(destination.regionizer().grid.keyFor(op.chunkKey()));
            IslandRegistry.PIsland owner = domain == null ? null : domain.owner;
            // Retirement-to-snapshot gap is not global ownership; retain the whole batch.
            if (owner != null && owner.retired) return null;
            buckets.computeIfAbsent(owner, p -> new ArrayList<>()).add(op);
        }
        if (destination.arrivalOwnerSnapshot() != snapshot) return null;
        ArrayList<RouteTarget> targets = new ArrayList<>(buckets.size());
        for (var entry : buckets.entrySet()) {
            targets.add(new RouteTarget(entry.getKey(), entry.getValue()));
        }
        return targets;
    }

    /** No receipt waits or destination callbacks under either routing monitor. */
    private static ArrayList<StagedOp> offerCurrentTargets(ArrayList<RouteTarget> targets, boolean prepend) {
        ArrayList<StagedOp> global = null;
        for (RouteTarget target : targets) {
            IslandRegistry.PIsland owner = target.owner();
            if (owner == null) {
                global = target.ops();
            } else {
                synchronized (owner.pendingArrivals) {
                    if (prepend) owner.pendingArrivals.addAll(0, target.ops());
                    else if (!enqueueUnlessRetired(owner, target.ops())) {
                        throw new IllegalStateException("arrival owner retired inside topology admission");
                    }
                }
            }
        }
        return global;
    }

    /**
     * Checks {@code owner.retired} inside {@code pendingArrivals}'s monitor (same lock as {@link #reroute})
     * so ops cannot land in a retired island after reroute drained it.
     */
    static boolean enqueueUnlessRetired(IslandRegistry.PIsland owner, List<StagedOp> ops) {
        synchronized (owner.pendingArrivals) {
            if (owner.retired) {
                return false;
            }
            owner.pendingArrivals.addAll(ops);
            return true;
        }
    }

    private static int fabrolia$eligiblePrefix(List<StagedOp> ops) {
        return ArrivalReleaseRule.prefix(new ArrivalReleaseRule.Queue() {
            @Override public int size() { return ops.size(); }
            @Override public long sourceDomain(int i) { return ops.get(i).sourceDomain(); }
            @Override public long sourceTick(int i) { return ops.get(i).sourceTick(); }
        });
    }

    private static EndPlatformHandoff.Ops fabrolia$gateView(List<StagedOp> ops, int take) {
        return new EndPlatformHandoff.Ops() {
            @Override public int size() { return take; }
            @Override public long sourceDomain(int i) { return ops.get(i).sourceDomain(); }
            @Override public long sourceTick(int i) { return ops.get(i).sourceTick(); }
            @Override public long chunkKey(int i) { return ops.get(i).chunkKey(); }
            @Override public boolean isRegen(int i) { return "regen".equals(ops.get(i).kind()); }
            @Override public Object landingHandle(int i) {
                StagedOp op = ops.get(i);
                return op.entity() instanceof FallingBlockEntity ? op.entity() : null;
            }
        };
    }

    /**
     * Extracts the publishable part of the prefix under {@link EndPlatformHandoff}; held ops stay at
     * the front of {@code pending} in order. Caller holds the queue's ordering monitor.
     */
    private static ArrayList<StagedOp> fabrolia$gatedExtract(List<StagedOp> pending, int take,
                                                             EndPlatformHandoff.Tracker tracker) {
        if (tracker == null) {
            ArrayList<StagedOp> ops = new ArrayList<>(pending.subList(0, take));
            pending.subList(0, take).clear();
            return ops;
        }
        boolean[] release = EndPlatformHandoff.selectReleasable(fabrolia$gateView(pending, take), tracker);
        ArrayList<StagedOp> released = new ArrayList<>(take);
        ArrayList<StagedOp> held = null;
        for (int i = 0; i < take; i++) {
            if (release[i]) {
                released.add(pending.get(i));
            } else {
                if (held == null) held = new ArrayList<>(take - i);
                held.add(pending.get(i));
            }
        }
        pending.subList(0, take).clear();
        if (held != null) pending.addAll(0, held);
        return released.isEmpty() ? null : released;
    }

    /**
     * Publishes eligible arrivals for {@code island} at unit head under the unit claim (before scheduled ticks and
     * entities).
     */
    public static void publishIsland(IslandRegistry.PIsland island) {
        // Detachment and publication share one admitted body so a peer failure cannot strand a detached suffix.
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            ArrayList<StagedOp> ops = null;
            int capturedSize = -1;
            for (;;) {
                RouteReceipt offering;
                synchronized (island.pendingArrivals) {
                    if (capturedSize < 0) capturedSize = island.pendingArrivals.size();
                    // The unit claim excludes other consumers; concurrent producer appends belong to the next head.
                    List<StagedOp> prefix = island.pendingArrivals.subList(0, capturedSize);
                    offering = firstOffering(prefix);
                    if (offering == null) {
                        discardCancelledRoutes(prefix);
                        if (!prefix.isEmpty()) {
                            int take = fabrolia$eligiblePrefix(prefix);
                            if (take > 0) {
                                RegionizedServer destRs = RegionScheduler.forLevel(island.domainLevel());
                                ops = fabrolia$gatedExtract(prefix, take, destRs != null ? destRs.platformHandoff : null);
                            }
                        }
                        break;
                    }
                }
                // Release queue monitor before waiting: the producer's remaining buckets may need this monitor.
                offering.awaitAccepted();
            }
            publishEntered(ops);
        });
    }

    static ArrayList<StagedOp> extractForSave(List<StagedOp> pending, EndPlatformHandoff.Tracker tracker) {
        return fabrolia$gatedExtract(pending, pending.size(), tracker);
    }

    static void publishRecovered(ArrayList<StagedOp> released) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> publishEntered(released));
    }

    /** Caller owns the destination's save cut; do not wait under queue locks. */
    static ArrayList<StagedOp> snapshotPending(RegionizedServer rs) {
        ArrayList<StagedOp> result = new ArrayList<>();
        for (var island : rs.islandRegistry.islands()) {
            synchronized (island.pendingArrivals) { result.addAll(island.pendingArrivals); }
        }
        synchronized (rs.globalArrivalsLock) { result.addAll(rs.globalArrivals); }
        result.removeIf(op -> !op.routeReceipt().awaitAccepted());
        return result;
    }

    /** Atomic global-lane append under {@code lock} so concurrent batches do not interleave or overtake a held head. */
    static void appendGlobalLane(ConcurrentLinkedQueue<StagedOp> lane, Object lock, List<StagedOp> ops) {
        synchronized (lock) {
            lane.addAll(ops);
        }
    }

    private static void prependGlobalLane(ConcurrentLinkedQueue<StagedOp> lane, Object lock, List<StagedOp> ops) {
        if (ops.isEmpty()) return;
        synchronized (lock) {
            ArrayList<StagedOp> tail = new ArrayList<>(lane);
            lane.clear();
            lane.addAll(ops);
            lane.addAll(tail);
        }
    }

    private static RouteReceipt firstOffering(List<StagedOp> ops) {
        for (StagedOp op : ops) {
            if (op.routeReceipt().state.get() == RouteReceipt.OFFERING) return op.routeReceipt();
        }
        return null;
    }

    /** Runtime-free global-lane take (used by unit tests without island ownership resolution). */
    static ArrayList<StagedOp> takeGlobalBatch(
            ConcurrentLinkedQueue<StagedOp> lane, Object lock, EndPlatformHandoff.Tracker tracker) {
        return takeGlobalBatch(lane, lock, tracker, null);
    }

    /**
     * Captures the global-lane prefix under {@code lock}, awaits receipts outside {@code lock}, then
     * routes island-owned ops to their island queues before gating and returning global ops.
     */
    private static ArrayList<StagedOp> takeGlobalBatch(
            ConcurrentLinkedQueue<StagedOp> lane, Object lock,
            EndPlatformHandoff.Tracker tracker, RegionizedServer rs) {
        ArrayList<StagedOp> pending;
        synchronized (lock) {
            if (lane.isEmpty()) return null;
            pending = new ArrayList<>(lane);
        }
        int capturedSize = pending.size();
        discardCancelledRoutes(pending);
        if (rs != null) rs.enterTrackingTopologyRouting();
        try {
            synchronized (lock) {
                ArrayList<RouteTarget> targets = null;
                if (rs != null) {
                    var transition = rs.trackingTopologyTransitionReceipt();
                    if (transition != null && transition.owner != Thread.currentThread()) return null;
                    targets = currentTargets(rs, pending);
                    if (targets == null) return null;
                }
                for (int i = 0; i < capturedSize; i++) lane.remove();
                ArrayList<StagedOp> global = targets == null ? pending : offerCurrentTargets(targets, false);
                if (global == null || global.isEmpty()) return null;
                int take = fabrolia$eligiblePrefix(global);
                ArrayList<StagedOp> released = take > 0 ? fabrolia$gatedExtract(global, take, tracker) : null;
                prependGlobalLane(lane, lock, global);
                return released;
            }
        } finally {
            if (rs != null) rs.exitTrackingTopologyRouting();
        }
    }

    /** Publishes global arrivals on Main before dispatch. */
    public static void publishGlobal(RegionizedServer rs) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            ArrayList<StagedOp> ops = takeGlobalBatch(rs.globalArrivals, rs.globalArrivalsLock, rs.platformHandoff, rs);
            publishEntered(ops);
        });
    }

    /** Caller owns the admission covering detachment and the whole cohort (do not add a nested gate). */
    private static int publishEntered(ArrayList<StagedOp> ops) {
        if (ops == null || ops.isEmpty()) return 0;
        int published = 0;
        for (StagedOp op : ops) {
            if (!op.routeReceipt().awaitAccepted()) continue;
            runPublished(op.op());
            published++;
        }
        return published;
    }

    private static void discardCancelledRoutes(List<StagedOp> ops) {
        var it = ops.iterator();
        while (it.hasNext()) {
            if (!it.next().routeReceipt().awaitAccepted()) it.remove();
        }
    }

    /** Saves and restores {@link #PUBLISHING} so nested publishes do not clear the outer caller's flag. */
    static void runPublished(Runnable op) {
        Boolean prevPublishing = null;
        boolean previousRead = false;
        Throwable failure = null;
        try {
            prevPublishing = PUBLISHING.get();
            previousRead = true;
            PUBLISHING.set(Boolean.TRUE);
            op.run();
        } catch (Throwable thrown) {
            failure = selectFailure(thrown);
        }
        if (previousRead) {
            try {
                PUBLISHING.set(prevPublishing);
            } catch (Throwable cleanup) {
                failure = selectFailure(FailStops.mergeFailure(failure, cleanup));
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    private static Throwable selectFailure(Throwable candidate) {
        return RegionScheduler.isActive() ? RegionScheduler.publishFatalAndSelectWinner(candidate) : candidate;
    }

    /**
     * Reroutes a retiring island's queued arrivals after topology rebuild commits (retired flags set and
     * snapshot republished), prepending them ahead of arrivals offered against the new topology.
     * Main holds affected claims; releases {@code pendingArrivals} before routing admission (lock order).
     */
    public static void reroute(RegionizedServer rs, IslandRegistry.PIsland retiring) {
        ArrayList<StagedOp> ops;
        synchronized (retiring.pendingArrivals) {
            if (retiring.pendingArrivals.isEmpty()) return;
            for (StagedOp op : retiring.pendingArrivals) {
                if (RegionScheduler.forLevel(op.dest()) != rs) {
                    throw new IllegalStateException("arrival carry lost its destination runtime");
                }
            }
            ops = new ArrayList<>(retiring.pendingArrivals);
            retiring.pendingArrivals.clear();
        }
        // Release old queue before acquiring routing admission / globalArrivalsLock (opposite of producer order).
        offerRoutes(ops, true);
    }

    /**
     * Re-arms PORTAL tickets on Main each tick for in-flight destinations (radius 3) and pending Nether
     * source chunks (radius 1, loading only) so wall-timed ticket expiry cannot unload endpoints under
     * lagging queues.
     */
    public static void rearmPendingLeases(RegionizedServer rs) {
        EndArrivalSavedData.rearmRestoredLeases(rs.level, rs.platformHandoff);
        RegionScheduler.runSuccessBodyIfHealthy(() -> fabrolia$rearmPendingLeasesEntered(rs));
    }

    private static void fabrolia$rearmPendingLeasesEntered(RegionizedServer rs) {
        // Sweep unconditionally so settled trackers are not retained across an async ON->OFF flip.
        rs.platformHandoff.sweep();
        if (!rs.asyncActive) return;
        Long2ByteOpenHashMap armedRadius = new Long2ByteOpenHashMap(8);
        armedRadius.defaultReturnValue((byte) -1);
        for (IslandRegistry.PIsland p : rs.islandRegistry.islands()) {
            ArrayList<StagedOp> pend = p.pendingArrivals;
            ArrayList<StagedOp> pendingSnapshot;
            synchronized (pend) {
                if (pend.isEmpty()) continue;
                pendingSnapshot = new ArrayList<>(pend);
            }
            for (StagedOp op : pendingSnapshot) {
                RegionScheduler.runSuccessBodyIfHealthy(() -> fabrolia$rearmLease(
                        armedRadius, op.dest(), op.chunkKey(), DESTINATION_LEASE_RADIUS));
            }
        }
        for (StagedOp op : rs.globalArrivals) {
            if (op.dest() == rs.level) {
                RegionScheduler.runSuccessBodyIfHealthy(() -> fabrolia$rearmLease(
                        armedRadius, rs.level, op.chunkKey(), DESTINATION_LEASE_RADIUS));
            }
        }
        RegionScheduler.runSuccessBodyIfHealthy(() ->
                NetherPortalTransfers.forEachPendingSourceChunk(rs.level, key -> {
                    RegionScheduler.runSuccessBodyIfHealthy(() ->
                            fabrolia$rearmLease(armedRadius, rs.level, key, PENDING_SOURCE_LEASE_RADIUS));
                }));
    }

    private static void fabrolia$rearmLease(
            Long2ByteOpenHashMap armedRadius, ServerLevel level, long chunkKey, int radius) {
        int previousRadius = armedRadius.get(chunkKey);
        if (previousRadius >= radius) return;
        armedRadius.put(chunkKey, (byte) radius);
        level.getChunkSource().addTicketWithRadius(
                TicketType.PORTAL, new ChunkPos(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey)), radius);
    }

    /**
     * Seals all source domains and publishes eligible arrivals across {@code levels} in two passes
     * (order-independent). Gate-held End cohorts stay queued for {@link EndArrivalSavedData}.
     * Caller must hold exclusive ownership of every level (all claims held or workers stopped);
     * {@code levels} is passed explicitly because {@code RegionScheduler.allLevels()} is empty during stop().
     */
    public static void flushAll(Collection<RegionizedServer> levels) {
        long[] flushed = new long[1];
        for (RegionizedServer rs : levels) {
            seal(rs.globalDomain);
            for (IslandRegistry.PIsland p : rs.islandRegistry.islands()) {
                seal(p.domain);
            }
        }
        for (RegionizedServer rs : levels) {
            publishLevelPending(rs, flushed);
        }
        if (flushed[0] > 0) {
            LOGGER.info("Published {} in-flight cross-dimension arrival(s) across {} level(s) at "
                    + "shutdown/teardown", flushed[0], levels.size());
        }
    }

    public static void flushForServerSave() {
        flushAll(RegionScheduler.allLevels());
    }

    /**
     * Per-level save flush: seals only {@code rs}'s source domains (no cross-thread destination writes)
     * and publishes only {@code rs}'s eligible destination arrivals. Caller holds {@code rs}'s quiesce.
     */
    public static void flushLevel(RegionizedServer rs) {
        seal(rs.globalDomain);
        for (IslandRegistry.PIsland p : rs.islandRegistry.islands()) {
            seal(p.domain);
        }
        publishLevelPending(rs, null);
    }

    /** Publishes releasable arrivals for quiesced {@code rs}; callers seal first. */
    private static void publishLevelPending(RegionizedServer rs, long[] flushedOut) {
        for (IslandRegistry.PIsland p : rs.islandRegistry.islands()) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                ArrayList<StagedOp> ops;
                synchronized (p.pendingArrivals) {
                    discardCancelledRoutes(p.pendingArrivals);
                    ops = extractForSave(p.pendingArrivals, rs.platformHandoff);
                }
                int n = publishEntered(ops);
                if (flushedOut != null) flushedOut[0] += n;
            });
        }
        // Ignore pacing at save cut, keep landing gate; hold globalArrivalsLock across requeue.
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            ArrayList<StagedOp> released;
            synchronized (rs.globalArrivalsLock) {
                ArrayList<StagedOp> pending = new ArrayList<>(rs.globalArrivals);
                rs.globalArrivals.clear();
                discardCancelledRoutes(pending);
                released = extractForSave(pending, rs.platformHandoff);
                rs.globalArrivals.addAll(pending);
            }
            int n = publishEntered(released);
            if (flushedOut != null) flushedOut[0] += n;
        });
    }
}
