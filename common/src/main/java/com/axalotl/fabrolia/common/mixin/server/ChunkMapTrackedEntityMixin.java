package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.parallelised.utils.ConcurrentIdentitySet;
import com.axalotl.fabrolia.common.regions.IslandEntityTracking;
import com.axalotl.fabrolia.common.regions.IslandPairingQueue;
import com.axalotl.fabrolia.common.regions.IslandPendingPairing;
import com.axalotl.fabrolia.common.regions.IslandPendingPairing.Removal;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.IslandTrackedEntityAccess;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.ServerEntityTrackerAccess;
import com.axalotl.fabrolia.common.regions.TrackedEntityPassAccess;
import com.axalotl.fabrolia.common.regions.TrackingViewerPass;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

@Mixin(value = ChunkMap.TrackedEntity.class)
public abstract class ChunkMapTrackedEntityMixin
        implements IslandTrackedEntityAccess, TrackedEntityPassAccess, ConcurrentIdentitySet.Keyed {

    @Unique private ConcurrentIdentitySet.IdentityKey<?> fabrolia$identityKey;

    @Override
    public ConcurrentIdentitySet.IdentityKey<?> fabrolia$identityKey() {
        return this.fabrolia$identityKey;
    }

    /** Written under tracker monitor (ACTIVE -> RETIRED); volatile for lock-free tracker tick and range checks. */
    @Unique private volatile int fabrolia$islandTrackingState;

    /** Written under tracker monitor; volatile for lock-free reads. */
    @Unique private volatile IslandRegistry.PIsland fabrolia$islandTrackingOwner;

    /** True while bulk refresh, pending pairings, or an in-flight commit can still change seenBy. */
    @Unique private volatile boolean fabrolia$stagedMembershipWork;

    @Unique private int fabrolia$membershipCommitDepth;

    /** Tracker-tick snapshot; written by the pre-pass, read after its join. */
    @Unique private Vec3 fabrolia$passPreviousPos;
    @Unique private Vec3 fabrolia$passPos;
    @Unique private boolean fabrolia$passMoved;
    @Unique private int fabrolia$passRange;

    /** Position + 1 in the VMP tracker's dense area-index mirror (0 = absent); guarded by the tracker index lock. */
    @Unique private int fabrolia$denseSlot;

    /** Set on entering VMP's removeEntityTracker so a concurrent/queued insert cannot resurrect this tracker. */
    @Unique private volatile boolean fabrolia$vmpRemoved;

    @Unique private boolean fabrolia$mainTrackingScheduled;
    @Unique private long fabrolia$mainTrackingScheduleSequence;
    @Unique private long fabrolia$mainTrackingScheduleToken;
    /** Request order under the tracker monitor; zero means no bulk refresh. */
    @Unique private long fabrolia$pendingBulkPairingRefresh;
    @Unique private long fabrolia$bulkCommitOrder;
    @Unique private long fabrolia$pairingSequence;
    @Unique private int fabrolia$lastMainTrackingServerTick;
    @Unique private long fabrolia$islandTrackingPublicationGeneration;

    /** One obligation per listener; a respawn changes the wanted viewer, not the pending removal. */
    @Unique private IslandPairingQueue<ServerGamePacketListenerImpl, IslandPendingPairing> fabrolia$pendingIslandPairings;

    @Shadow
    private final Set<ServerGamePacketListenerImpl> seenBy = ConcurrentHashMap.newKeySet();

    @Shadow @Final public Entity entity;
    @Shadow @Final private ServerEntity serverEntity;
    @Shadow public abstract void updatePlayer(ServerPlayer player);
    @Shadow public abstract void removePlayer(ServerPlayer player);
    @Shadow public abstract void updatePlayers(List<ServerPlayer> players);
    @Shadow @Final private int range;
    @Shadow private SectionPos lastSectionPos;
    @Shadow private boolean sectionPosChanged;

    @Shadow
    private int getEffectiveRange() {
        throw new AssertionError("shadow");
    }

    @Shadow
    private int scaledRange(int range) {
        throw new AssertionError("shadow");
    }

    /** Mixin does not merge {@code @Unique} field initializers into the target ctor, so initialize them here. */
    @Inject(
            method = "<init>(Lnet/minecraft/server/level/ChunkMap;"
                    + "Lnet/minecraft/world/entity/Entity;ILnet/minecraft/world/entity/UpdateInterval;Z)V",
            at = @At("RETURN"),
            require = 1)
    private void fabrolia$initializeIslandTrackingState(CallbackInfo ci) {
        this.fabrolia$islandTrackingState = IslandTrackedEntityAccess.TRACKING_ACTIVE;
        this.fabrolia$lastMainTrackingServerTick = Integer.MIN_VALUE;
        this.fabrolia$pendingIslandPairings = new IslandPairingQueue<>(2);
        this.fabrolia$identityKey = new ConcurrentIdentitySet.IdentityKey<>(this);
        ((ServerEntityTrackerAccess) this.serverEntity).fabrolia$bindTracker(this);
        IslandEntityTracking.registerPlayerTracker(this);
    }

    /** Caller holds this tracker's monitor. */
    @Unique
    private void fabrolia$publishStagedMembershipWork() {
        boolean busy = this.fabrolia$pendingBulkPairingRefresh != 0 || this.fabrolia$membershipCommitDepth != 0
                || !this.fabrolia$pendingIslandPairings.isEmpty();
        if (this.fabrolia$stagedMembershipWork != busy) this.fabrolia$stagedMembershipWork = busy;
    }

    @Override
    public Entity fabrolia$trackedEntity() {
        return this.entity;
    }

    @Override
    public synchronized int fabrolia$islandTrackingState() {
        return this.fabrolia$islandTrackingState;
    }

    @Override
    public synchronized boolean fabrolia$hasIslandTrackingViewers() {
        return !this.seenBy.isEmpty();
    }

    @Override
    public synchronized boolean fabrolia$hasPendingIslandPairings() {
        return this.fabrolia$pendingBulkPairingRefresh != 0 || !this.fabrolia$pendingIslandPairings.isEmpty();
    }

    @Override
    public synchronized boolean fabrolia$queueIslandBulkPairingRefresh() {
        if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED) return false;
        this.fabrolia$pendingBulkPairingRefresh = ++this.fabrolia$pairingSequence;
        this.fabrolia$publishStagedMembershipWork();
        return true;
    }

    @Override
    public synchronized boolean fabrolia$queueIslandPairing(ServerPlayer player) {
        if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED
                || player == null || player == this.entity || player.connection == null) return false;
        var present = IslandPendingPairing.present(player);
        var staged = this.fabrolia$pendingIslandPairings.putIfAbsent(present.listener(), present);
        if (staged == null) {
            if (this.fabrolia$pendingIslandPairings.size() == 1) this.fabrolia$publishStagedMembershipWork();
        } else if (staged instanceof Removal removal) {
            removal.wanted = present;
        } else if (!staged.matchesExactly(player)) {
            this.fabrolia$pendingIslandPairings.putAndMoveToLast(present.listener(), present);
        }
        return true;
    }

    @Override
    public synchronized boolean fabrolia$queueIslandRemoval(ServerPlayer player) {
        var listener = player == null ? null : player.connection;
        if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED
                || listener == null) return false;
        if (this.fabrolia$pendingIslandPairings.get(listener) instanceof Removal removal) {
            removal.wanted = null;
            removal.order = ++this.fabrolia$pairingSequence;
            this.fabrolia$pendingIslandPairings.getAndMoveToLast(listener);
        } else if (this.seenBy.contains(listener) || this.fabrolia$pendingBulkPairingRefresh != 0) {
            this.fabrolia$pendingIslandPairings.putAndMoveToLast(listener,
                    new Removal(player, listener, ++this.fabrolia$pairingSequence));
        } else {
            this.fabrolia$pendingIslandPairings.remove(listener);
        }
        this.fabrolia$publishStagedMembershipWork();
        return true;
    }

    @Override
    public synchronized void fabrolia$cancelIslandPairing(ServerPlayer player) {
        this.fabrolia$pendingIslandPairings.remove(player.connection);
        this.fabrolia$publishStagedMembershipWork();
    }

    @Override
    public void fabrolia$commitStagedPairingNow(ServerPlayer viewer) {
        if (!this.fabrolia$stagedMembershipWork) return;
        synchronized (this) {
            var listener = viewer.connection;
            if (this.fabrolia$pendingIslandPairings.get(listener) instanceof Removal removal) {
                this.fabrolia$settleRemoval(removal, false);
            }
            // Do not carry a pairing or a removal retry into the configuration protocol.
            this.fabrolia$pendingIslandPairings.remove(listener);
            this.fabrolia$publishStagedMembershipWork();
            this.fabrolia$detachIdlePlayer();
        }
    }

    @Override
    public synchronized void fabrolia$commitIslandPairings() {
        if (this.fabrolia$pendingBulkPairingRefresh == 0 && this.fabrolia$pendingIslandPairings.isEmpty()) return;
        this.fabrolia$membershipCommitDepth++;
        this.fabrolia$publishStagedMembershipWork();
        try {
            if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED) {
                this.fabrolia$pendingBulkPairingRefresh = 0;
                this.fabrolia$pendingIslandPairings.clear();
                return;
            }
            long drain = ++this.fabrolia$pairingSequence;
            long bulk = this.fabrolia$pendingBulkPairingRefresh;
            if (bulk != 0 && this.entity.level() instanceof ServerLevel level) {
                ArrayList<Removal> removals = null;
                for (IslandPendingPairing pairing : this.fabrolia$pendingIslandPairings.values()) {
                    if (pairing instanceof Removal removal && removal.order < bulk) {
                        if (removals == null) removals = new ArrayList<>(2);
                        removals.add(removal);
                    }
                }
                if (removals != null) {
                    for (Removal removal : removals) {
                        // An earlier removal's callback may have changed this viewer's request.
                        if (this.fabrolia$pendingIslandPairings.get(removal.listener()) != removal
                                || removal.order >= bulk) continue;
                        RegionScheduler.runSuccessBodyIfHealthy(() -> {
                            removal.triedInDrain = drain;
                            this.fabrolia$settleRemoval(removal, true);
                        });
                    }
                }
                this.fabrolia$bulkCommitOrder = bulk;
                try {
                    IslandEntityTracking.commitBulkPairingRefresh(this, () -> this.updatePlayers(level.players()));
                } finally {
                    this.fabrolia$bulkCommitOrder = 0;
                }
                if (this.fabrolia$pendingBulkPairingRefresh == bulk) this.fabrolia$pendingBulkPairingRefresh = 0;
            }
            int attempts = this.fabrolia$pendingIslandPairings.beginDrain();
            for (int attempt = 0; attempt < attempts && !this.fabrolia$pendingIslandPairings.isEmpty(); attempt++) {
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    var pending = this.fabrolia$pendingIslandPairings.peekFirst();
                    IslandPendingPairing wanted;
                    if (pending instanceof Removal removal) {
                        var listener = removal.listener();
                        if (removal.triedInDrain == drain || removal.removing) {
                            this.fabrolia$pendingIslandPairings.getAndMoveToLast(listener);
                            return;
                        }
                        removal.triedInDrain = drain;
                        if (!this.fabrolia$settleRemoval(removal, true)) return;
                        wanted = this.fabrolia$pendingIslandPairings.remove(listener);
                    } else {
                        wanted = this.fabrolia$pendingIslandPairings.removeFirst();
                    }
                    if (wanted != null && wanted.matchesExactly(wanted.player())
                            && this.fabrolia$currentViewer(wanted.player())) {
                        IslandEntityTracking.commitPairingInAdmittedBody(
                                this, wanted, () -> this.updatePlayer(wanted.player()));
                    }
                });
            }
            this.fabrolia$detachIdlePlayer();
        } finally {
            this.fabrolia$membershipCommitDepth--;
            this.fabrolia$publishStagedMembershipWork();
        }
    }

    @Unique
    private void fabrolia$detachIdlePlayer() {
        if (this.entity instanceof ServerPlayer && this.seenBy.isEmpty()
                && this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_ACTIVE
                && !this.fabrolia$hasPendingIslandPairings()) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> IslandEntityTracking.unregisterIfIdle(this));
        }
    }

    /** Keep the captured removal indexed through callbacks so later requests can only change its wanted viewer. */
    @Unique
    private boolean fabrolia$settleRemoval(Removal removal, boolean ownerCommit) {
        if (removal.removing) return false;
        if (this.seenBy.contains(removal.listener())) {
            removal.removing = true;
            removal.enterNative = true;
            try {
                if (ownerCommit) {
                    IslandEntityTracking.commitPairingInAdmittedBody(
                            this, removal, () -> this.fabrolia$removeCapturedPairing(removal));
                } else {
                    this.fabrolia$removeCapturedPairing(removal);
                }
            } finally {
                removal.enterNative = false;
                removal.removing = false;
            }
        }
        return this.fabrolia$finishRemoval(removal);
    }

    @Unique
    private boolean fabrolia$finishRemoval(Removal removal) {
        var listener = removal.listener();
        if (this.fabrolia$pendingIslandPairings.get(listener) != removal) return false;
        if (this.seenBy.contains(listener)) {
            RegionScheduler.runSuccessBodyIfHealthy(() -> this.fabrolia$pendingIslandPairings.getAndMoveToLast(listener));
            return false;
        }
        if (removal.wanted == null) this.fabrolia$pendingIslandPairings.remove(listener);
        else this.fabrolia$pendingIslandPairings.put(listener, removal.wanted);
        return true;
    }

    /** Uses vanilla removePlayer if the listener is still bound, otherwise removes the old listener directly. */
    @Unique
    private void fabrolia$removeCapturedPairing(IslandPendingPairing pending) {
        if (pending.player().connection == pending.listener()) {
            this.removePlayer(pending.player());
            return;
        }
        this.fabrolia$removeCapturedPairingDirect(pending);
    }

    @Unique
    private void fabrolia$removeCapturedPairingDirect(IslandPendingPairing pending) {
        if (!this.seenBy.remove(pending.listener())) return;
        // Vanilla's order: if the callback throws, no packet follows.
        this.entity.stopSeenByPlayer(pending.player());
        pending.listener().send(new ClientboundRemoveEntitiesPacket(this.entity.getId()));
        if (this.seenBy.isEmpty() && this.entity.level() instanceof ServerLevel level) {
            level.debugSynchronizers().dropEntity(this.entity);
        }
    }

    @Override
    public synchronized IslandRegistry.PIsland fabrolia$islandTrackingOwner() {
        return this.fabrolia$islandTrackingOwner;
    }

    @Override
    public synchronized void fabrolia$setIslandTrackingOwner(IslandRegistry.PIsland island) {
        this.fabrolia$islandTrackingOwner = island;
    }

    @Override
    public synchronized void fabrolia$deactivateIslandTracking() {
        this.fabrolia$islandTrackingState = IslandTrackedEntityAccess.TRACKING_RETIRED;
        this.fabrolia$mainTrackingScheduled = false;
        this.fabrolia$mainTrackingScheduleToken = 0L;
        this.fabrolia$pendingBulkPairingRefresh = 0;
        this.fabrolia$pendingIslandPairings.clear();
        this.fabrolia$publishStagedMembershipWork();
    }

    @Override
    public synchronized long fabrolia$tryScheduleMainTracking() {
        if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED
                || this.fabrolia$mainTrackingScheduled) return 0L;
        long token = ++this.fabrolia$mainTrackingScheduleSequence;
        if (token == 0L) token = ++this.fabrolia$mainTrackingScheduleSequence;
        this.fabrolia$mainTrackingScheduleToken = token;
        this.fabrolia$mainTrackingScheduled = true;
        return token;
    }

    @Override
    public synchronized void fabrolia$finishMainTrackingSchedule(long token) {
        if (token == 0L || this.fabrolia$mainTrackingScheduleToken != token) return;
        this.fabrolia$mainTrackingScheduleToken = 0L;
        this.fabrolia$mainTrackingScheduled = false;
    }

    @Override
    public synchronized boolean fabrolia$tryBeginMainTrackingPublication(int serverTick) {
        if (this.fabrolia$lastMainTrackingServerTick == serverTick) return false;
        this.fabrolia$lastMainTrackingServerTick = serverTick;
        return true;
    }

    @Override
    public synchronized long fabrolia$islandTrackingPublicationGeneration() {
        return this.fabrolia$islandTrackingPublicationGeneration;
    }

    @Override
    public synchronized void fabrolia$markIslandTrackingPublished() {
        this.fabrolia$islandTrackingPublicationGeneration++;
    }

    /**
     * Lock-free fast-path before vanilla's range lookup: reads owner then state and returns
     * false when an island publishes this tracker. Trackers attached concurrently are still
     * filtered by {@link #fabrolia$skipIslandPublishedTracker}.
     */
    @WrapOperation(method = "sendChanges()V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap$DistanceManager;inEntityTickingRange(J)Z"),
            require = 1)
    private boolean fabrolia$islandPublishedBeforeRangeRead(@Coerce Object distanceManager,
                                                           long chunk, Operation<Boolean> original) {
        IslandRegistry.PIsland owner = this.fabrolia$islandTrackingOwner;
        if (owner != null && IslandEntityTracking.ownerPublishesForMainPass(
                owner, this.fabrolia$islandTrackingState, this.entity)) return false;
        return original.call(distanceManager, chunk);
    }

    /** Skips Main's {@code ServerEntity.sendChanges} when an island owns publication while still letting
     *  {@code sectionPosChanged} clear. */
    @WrapOperation(method = "sendChanges()V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerEntity;sendChanges()V"),
            require = 1)
    private void fabrolia$skipIslandPublishedTracker(ServerEntity serverEntity, Operation<Void> original) {
        if (IslandEntityTracking.islandPublishesForMainPass(this, this.entity)) return;
        original.call(serverEntity);
    }

    @Override
    public synchronized boolean fabrolia$sendIslandChanges() {
        if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED) return false;
        long before = this.fabrolia$islandTrackingPublicationGeneration;
        this.serverEntity.sendChanges();
        return this.fabrolia$islandTrackingPublicationGeneration != before;
    }

    @Override
    public boolean fabrolia$passSnapshot(boolean areaChunkChanged) {
        Entity tracked = this.entity;
        Vec3 pos = tracked.position();
        Vec3 previous = this.fabrolia$passPreviousPos;
        // Re-indexed trackers count as moved even if pos matches because area chunk was read earlier.
        boolean moved = areaChunkChanged || previous == null || pos.x != previous.x
                || pos.y != previous.y || pos.z != previous.z;
        this.fabrolia$passPreviousPos = pos;
        this.fabrolia$passPos = pos;
        this.fabrolia$passMoved = moved;
        this.fabrolia$passRange = tracked.getPassengers().isEmpty()
                ? this.scaledRange(this.range) : this.getEffectiveRange();
        BlockPos block = tracked.blockPosition();
        int sectionX = SectionPos.blockToSectionCoord(block.getX());
        int sectionY = SectionPos.blockToSectionCoord(block.getY());
        int sectionZ = SectionPos.blockToSectionCoord(block.getZ());
        SectionPos last = this.lastSectionPos;
        if (last == null || last.x() != sectionX || last.y() != sectionY || last.z() != sectionZ) {
            this.lastSectionPos = SectionPos.of(sectionX, sectionY, sectionZ);
            this.sectionPosChanged = true;
        }
        return moved;
    }

    @Override
    public boolean fabrolia$passMoved() {
        return this.fabrolia$passMoved;
    }

    /** Vanilla visibility check on this tick's snapshots (VMP redirects isChunkTracked to true). A later move of
     *  either side counts as a move next tick. */
    @Override
    public boolean fabrolia$passPairingCurrent(ServerPlayer viewer, Vec3 viewerPos, int viewDistance) {
        if (this.fabrolia$islandTrackingState != IslandTrackedEntityAccess.TRACKING_ACTIVE
                || this.fabrolia$stagedMembershipWork) return false;
        Entity tracked = this.entity;
        if (viewer == tracked) return true;
        ServerGamePacketListenerImpl connection = viewer.connection;
        Vec3 pos = this.fabrolia$passPos;
        if (pos == null || connection == null || connection.player != viewer
                || tracked.isRemoved() || viewer.isRemoved() || viewer.hasDisconnected()
                || viewer.level() != tracked.level()) return false;
        boolean inRange = TrackingViewerPass.inVanillaRange(
                viewerPos.x - pos.x, viewerPos.z - pos.z, this.fabrolia$passRange, viewDistance);
        boolean seen = this.seenBy.contains(connection);
        if (!inRange) return !seen;
        return seen == tracked.broadcastToPlayer(viewer);
    }

    @Override
    public boolean fabrolia$passAbsentAndIdle(ServerPlayer viewer) {
        if (this.fabrolia$stagedMembershipWork) return false;
        ServerGamePacketListenerImpl connection = viewer.connection;
        return connection != null && !this.seenBy.contains(connection);
    }

    @Override
    public int fabrolia$islandTrackingStateRelaxed() {
        return this.fabrolia$islandTrackingState;
    }

    @Override
    public boolean fabrolia$passViewersSettled(Consumer<ServerPlayer> viewerSink) {
        if (this.fabrolia$stagedMembershipWork) return false;
        for (ServerGamePacketListenerImpl connection : this.seenBy) {
            ServerPlayer viewer = connection.getPlayer();
            if (viewer != null) viewerSink.accept(viewer);
        }
        return true;
    }

    @Override
    public void fabrolia$markVmpRemoved() {
        this.fabrolia$vmpRemoved = true;
    }

    @Override
    public boolean fabrolia$vmpRemoved() {
        return this.fabrolia$vmpRemoved;
    }

    @Override
    public int fabrolia$denseSlot() {
        return this.fabrolia$denseSlot;
    }

    @Override
    public void fabrolia$setDenseSlot(int slot) {
        this.fabrolia$denseSlot = slot;
    }

    @Unique
    private boolean fabrolia$currentViewer(ServerPlayer player) {
        return this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_ACTIVE
                && player != null && player != this.entity
                && !this.entity.isRemoved() && !player.isRemoved() && !player.hasDisconnected()
                && player.connection != null && player.connection.player == player
                && player.level() == this.entity.level();
    }

    @WrapMethod(method = "updatePlayer(Lnet/minecraft/server/level/ServerPlayer;)V")
    private void updatePlayer(ServerPlayer player, Operation<Void> original) {
        synchronized (this) {
            if (!this.fabrolia$currentViewer(player)) return;
            var listener = player.connection;
            boolean bulk = IslandEntityTracking.isBulkPairingCommit(this);
            var staged = bulk && this.fabrolia$stagedMembershipWork
                    ? this.fabrolia$pendingIslandPairings.get(listener) : null;
            if (staged instanceof Removal removal) {
                // An earlier removal declined. The actual bulk viewer waits behind it;
                // a withdrawal requested after the bulk update still wins.
                if (removal.order < this.fabrolia$bulkCommitOrder) removal.wanted = IslandPendingPairing.present(player);
                return;
            }
            if (IslandEntityTracking.deferArrivalPairing(this, player)) return;

            if (IslandEntityTracking.isPairingCommit(this, player)) {
                if (!IslandEntityTracking.pairingCommitStillCurrent(this, player)) return;
            } else if (bulk) {
                if (staged != null) this.fabrolia$pendingIslandPairings.remove(listener);
            } else {
                if (IslandEntityTracking.stagePairingIfOwned(this, player)) return;
                staged = this.fabrolia$stagedMembershipWork ? this.fabrolia$pendingIslandPairings.get(listener) : null;
                if (staged instanceof Removal removal) {
                    var wanted = IslandPendingPairing.present(player);
                    removal.wanted = wanted;
                    boolean settled = RegionScheduler.callSuccessBooleanIfHealthy(
                            () -> this.fabrolia$settleRemoval(removal, false));
                    boolean stillWanted = this.fabrolia$pendingIslandPairings.get(listener) == wanted;
                    if (settled && stillWanted) this.fabrolia$pendingIslandPairings.remove(listener);
                    this.fabrolia$publishStagedMembershipWork();
                    if (!settled || !stillWanted || !wanted.matchesExactly(player)
                            || !this.fabrolia$currentViewer(player) || IslandEntityTracking.deferArrivalPairing(this, player)) {
                        this.fabrolia$detachIdlePlayer();
                        return;
                    }
                } else if (staged != null) {
                    this.fabrolia$pendingIslandPairings.remove(listener);
                    this.fabrolia$publishStagedMembershipWork();
                }
            }
            original.call(player);
        }
        IslandEntityTracking.registerFromPairing(this);
    }

    @WrapMethod(method = "updatePlayers(Ljava/util/List;)V")
    private void fabrolia$stageBulkUpdatePlayers(List<ServerPlayer> players, Operation<Void> original) {
        synchronized (this) {
            if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED) return;
            if (!IslandEntityTracking.isBulkPairingCommit(this)
                    && this.entity.level() instanceof ServerLevel level && players == level.players()
                    && IslandEntityTracking.stageBulkPairingRefreshIfOwned(this)) return;
            original.call(players);
        }
    }

    /** Shares the tracker monitor with updatePlayer, including withdrawals made by pairing callbacks. */
    @WrapMethod(method = "removePlayer(Lnet/minecraft/server/level/ServerPlayer;)V")
    private void fabrolia$removePlayer(ServerPlayer player, Operation<Void> original) {
        synchronized (this) {
            var listener = player.connection;
            if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED) {
                // broadcastRemoved already sent removals; a repeat could hide a successor tracker of the same id.
                if (listener != null) this.seenBy.remove(listener);
                return;
            }
            var staged = this.fabrolia$stagedMembershipWork
                    ? this.fabrolia$pendingIslandPairings.get(listener) : null;
            var removal = staged instanceof Removal pending ? pending : null;
            if (removal != null && removal.removing) {
                if (removal.enterNative && removal.player() == player) {
                    removal.enterNative = false;
                    original.call(player);
                } else {
                    removal.wanted = null;
                    removal.order = ++this.fabrolia$pairingSequence;
                }
                return;
            }
            if (!IslandEntityTracking.isBulkPairingCommit(this)
                    && !IslandEntityTracking.isRemovalCommit(this, player)
                    && IslandEntityTracking.stageRemovalIfOwned(this, player)) {
                IslandEntityTracking.unregisterIfIdle(this);
                return;
            }
            // A callback's native withdrawal supersedes an older staged add on the same listener.
            if (removal != null) {
                removal.wanted = null;
                removal.order = ++this.fabrolia$pairingSequence;
                removal.removing = true;
            } else if (staged != null) {
                this.fabrolia$pendingIslandPairings.remove(listener);
            }
            try {
                original.call(player);
            } finally {
                if (removal != null) removal.removing = false;
            }
            if (removal != null) this.fabrolia$finishRemoval(removal);
            if (staged != null) this.fabrolia$publishStagedMembershipWork();
            IslandEntityTracking.unregisterIfIdle(this);
        }
    }

    /** Serializes teardown against update/remove and retires this generation once so duplicate calls do not re-send
     *  removals. */
    @WrapMethod(method = "broadcastRemoved()V")
    private synchronized void fabrolia$broadcastRemoved(Operation<Void> original) {
        if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED) return;
        this.fabrolia$deactivateIslandTracking();
        IslandEntityTracking.retire(this);
        original.call();
    }
}
