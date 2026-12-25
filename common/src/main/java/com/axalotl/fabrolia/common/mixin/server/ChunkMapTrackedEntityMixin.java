package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.parallelised.utils.ConcurrentIdentitySet;
import com.axalotl.fabrolia.common.regions.IslandEntityTracking;
import com.axalotl.fabrolia.common.regions.IslandPairingQueue;
import com.axalotl.fabrolia.common.regions.IslandPendingPairing;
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
    @Unique private boolean fabrolia$pendingBulkPairingRefresh;
    @Unique private int fabrolia$lastMainTrackingServerTick;
    @Unique private long fabrolia$islandTrackingPublicationGeneration;

    /** Insertion-ordered FIFO coalesced by viewer identity (not Entity.equals: respawn keeps id) with O(1) removal. */
    @Unique private IslandPairingQueue<ServerPlayer, IslandPendingPairing> fabrolia$pendingIslandPairings;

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
        boolean busy = this.fabrolia$pendingBulkPairingRefresh || this.fabrolia$membershipCommitDepth != 0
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
        return this.fabrolia$pendingBulkPairingRefresh || !this.fabrolia$pendingIslandPairings.isEmpty();
    }

    @Override
    public synchronized boolean fabrolia$queueIslandBulkPairingRefresh() {
        if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED) return false;
        // Bulk refresh commits before queued records and skips viewers still in seenBy, so upgrade older REMOVEs.
        for (var entry : this.fabrolia$pendingIslandPairings.entrySet()) {
            if (entry.getValue().intent() == IslandPendingPairing.Intent.REMOVE) {
                entry.setValue(entry.getValue().withIntent(IslandPendingPairing.Intent.RENEW));
            }
        }
        if (!this.fabrolia$pendingBulkPairingRefresh) {
            this.fabrolia$pendingBulkPairingRefresh = true;
            this.fabrolia$publishStagedMembershipWork();
        }
        return true;
    }

    @Override
    public synchronized boolean fabrolia$queueIslandPairing(ServerPlayer player) {
        if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED
                || player == null || player == this.entity || player.connection == null) return false;
        var present = IslandPendingPairing.present(player);
        var staged = this.fabrolia$pendingIslandPairings.putIfAbsent(player, present);
        if (staged == null) {
            if (this.fabrolia$pendingIslandPairings.size() == 1) this.fabrolia$publishStagedMembershipWork();
        } else if (!staged.matchesExactly(player)) {
            // If a mod rebound player.connection in place, move the fresh session to the tail.
            this.fabrolia$pendingIslandPairings.putAndMoveToLast(player, present);
        } else if (staged.intent() == IslandPendingPairing.Intent.REMOVE) {
            this.fabrolia$pendingIslandPairings.put(player, staged.withIntent(IslandPendingPairing.Intent.RENEW));
        }
        return true;
    }

    @Override
    public synchronized boolean fabrolia$queueIslandRemoval(ServerPlayer player) {
        if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED
                || player == null || player.connection == null) return false;
        this.fabrolia$pendingIslandPairings.remove(player);
        if (this.seenBy.contains(player.connection)) {
            this.fabrolia$pendingIslandPairings.put(player,
                    new IslandPendingPairing(player, player.connection, IslandPendingPairing.Intent.REMOVE));
        }
        this.fabrolia$publishStagedMembershipWork();
        return true;
    }

    @Override
    public synchronized void fabrolia$cancelIslandPairing(ServerPlayer player) {
        this.fabrolia$pendingIslandPairings.remove(player);
        this.fabrolia$publishStagedMembershipWork();
    }

    @Override
    public void fabrolia$commitStagedPairingNow(ServerPlayer viewer) {
        // Called on Main under the all-island fence: skip locking when nothing is staged.
        if (!this.fabrolia$stagedMembershipWork) return;
        synchronized (this) {
            this.fabrolia$commitStagedPairingNowLocked(viewer);
        }
    }

    @Unique
    private void fabrolia$commitStagedPairingNowLocked(ServerPlayer viewer) {
        if (this.fabrolia$pendingIslandPairings.isEmpty()) return;
        // Include records keyed by a predecessor player sharing the same listener (respawn / End exit).
        ServerGamePacketListenerImpl client = viewer.connection;
        ArrayList<ServerPlayer> matched = null;
        for (var entry : this.fabrolia$pendingIslandPairings.entrySet()) {
            IslandPendingPairing pending = entry.getValue();
            if (entry.getKey() == viewer || client != null && pending.listener() == client) {
                if (matched == null) matched = new ArrayList<>(2);
                matched.add(entry.getKey());
            }
        }
        if (matched == null) return;
        ArrayList<IslandPendingPairing> records = new ArrayList<>(matched.size());
        for (ServerPlayer key : matched) records.add(this.fabrolia$pendingIslandPairings.remove(key));
        this.fabrolia$publishStagedMembershipWork();
        for (IslandPendingPairing pending : records) {
            // Drop staged adds: client is leaving before ever seeing the entity.
            if (pending.intent() != IslandPendingPairing.Intent.PRESENT
                    && pending.matchesRemovalPlayer(pending.player())) {
                this.fabrolia$removeCapturedPairing(pending);
            }
        }
    }

    @Override
    public synchronized void fabrolia$commitIslandPairings() {
        // No commit mark without work: it would defeat the lock-free tracker tick's filter.
        if (!this.fabrolia$pendingBulkPairingRefresh && this.fabrolia$pendingIslandPairings.isEmpty()) return;
        this.fabrolia$membershipCommitDepth++;
        this.fabrolia$publishStagedMembershipWork();
        try {
            if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED) {
                this.fabrolia$pendingBulkPairingRefresh = false;
                this.fabrolia$pendingIslandPairings.clear();
                return;
            }
            if (this.fabrolia$pendingBulkPairingRefresh && this.entity.level() instanceof ServerLevel level) {
                // Keep bit set until bulk refresh succeeds so failure leaves it armed.
                IslandEntityTracking.commitBulkPairingRefresh(this, () -> this.updatePlayers(level.players()));
                this.fabrolia$pendingBulkPairingRefresh = false;
            }
            // Try each queued identity at most once per publication; out-of-range ADD declines are terminal, since VMP
            // offers every candidate again and kept declines would pile up.
            int attempts = this.fabrolia$pendingIslandPairings.beginDrain();
            for (int attempt = 0; attempt < attempts; attempt++) {
                boolean consumed = RegionScheduler.callSuccessBooleanIfHealthy(() -> {
                    if (this.fabrolia$pendingIslandPairings.isEmpty()) return false;
                    // Detach and commit under this one admission: a nested health gate could refuse the detached item.
                    IslandPendingPairing pending = this.fabrolia$pendingIslandPairings.removeFirst();
                    if (pending.intent() != IslandPendingPairing.Intent.PRESENT) {
                        // REMOVE stays valid across disconnect, respawn, or dimension change while listener is in
                        // seenBy.
                        if (!pending.matchesRemovalPlayer(pending.player())) return true;
                        IslandPendingPairing removal = pending.withIntent(IslandPendingPairing.Intent.REMOVE);
                        IslandEntityTracking.commitPairingInAdmittedBody(
                                this, removal, () -> this.fabrolia$removeCapturedPairing(removal));
                        if (fabrolia$mustRetry(removal)
                                && this.fabrolia$islandTrackingState != IslandTrackedEntityAccess.TRACKING_RETIRED) {
                            RegionScheduler.runSuccessBodyIfHealthy(() -> this.fabrolia$restagePairing(pending));
                            return true;
                        }
                        if (pending.intent() == IslandPendingPairing.Intent.REMOVE) return true;
                    }
                    if (!pending.matchesExactly(pending.player())
                            || pending.player().isRemoved()
                            || pending.player().hasDisconnected()
                            || this.entity.isRemoved()
                            || pending.player().level() != this.entity.level()) {
                        return true;
                    }
                    // Commit scope suppresses VMP's redundant pre-add tickAlways while preserving vanilla updatePlayer
                    // order.
                    IslandEntityTracking.commitPairingInAdmittedBody(
                            this, pending, () -> this.updatePlayer(pending.player()));
                    return true;
                });
                if (!consumed) break;
            }
        } finally {
            this.fabrolia$membershipCommitDepth--;
            this.fabrolia$publishStagedMembershipWork();
        }
    }

    /** Re-arms a detached REMOVE or RENEW at the tail; a duplicate identity violates the coalescing invariant. */
    @Unique
    private void fabrolia$restagePairing(IslandPendingPairing pending) {
        if (this.fabrolia$pendingIslandPairings.putIfAbsent(pending.player(), pending) != null) {
            throw new IllegalStateException(
                    "island pairing retry found a second record for its viewer identity");
        }
    }

    @Unique
    private boolean fabrolia$mustRetry(IslandPendingPairing removal) {
        return this.seenBy.contains(removal.listener());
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
        this.fabrolia$pendingBulkPairingRefresh = false;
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

    @WrapMethod(method = "updatePlayer(Lnet/minecraft/server/level/ServerPlayer;)V")
    private void updatePlayer(ServerPlayer player, Operation<Void> original) {
        synchronized (this) {
            // Retired tracker or rebound viewer from a late VMP operation: falling through would pair on its worker.
            if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED
                    || player == null || player == this.entity
                    || this.entity.isRemoved() || player.isRemoved()
                    || player.hasDisconnected() || player.connection == null
                    || player.connection.player != player
                    || player.level() != this.entity.level()) return;
            // Do not expose a new viewer before Respawn.
            if (IslandEntityTracking.deferArrivalPairing(this, player)) return;
            if (IslandEntityTracking.isBulkPairingCommit(this)) {
                original.call(player);
            } else if (IslandEntityTracking.isPairingCommit(this, player)) {
                if (!IslandEntityTracking.pairingCommitStillCurrent(this, player)) return;
                original.call(player);
            } else {
                if (IslandEntityTracking.stagePairingIfOwned(this, player)) return;
                original.call(player);
            }
        }
        IslandEntityTracking.registerFromPairing(this);
    }

    @WrapMethod(method = "updatePlayers(Ljava/util/List;)V")
    private void fabrolia$stageBulkUpdatePlayers(List<ServerPlayer> players, Operation<Void> original) {
        synchronized (this) {
            if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED) return;
            if (IslandEntityTracking.isBulkPairingCommit(this)) {
                original.call(players);
                return;
            }
            if (IslandEntityTracking.stageBulkPairingRefreshIfOwned(this)) return;
            original.call(players);
        }
    }

    /** Shares the per-tracker monitor with {@link #updatePlayer} so multi-step seenBy/serverEntity transitions stay
     *  atomic. */
    @WrapMethod(method = "removePlayer(Lnet/minecraft/server/level/ServerPlayer;)V")
    private void fabrolia$removePlayer(ServerPlayer player, Operation<Void> original) {
        synchronized (this) {
            if (this.fabrolia$islandTrackingState == IslandTrackedEntityAccess.TRACKING_RETIRED) {
                // broadcastRemoved already sent removals; never re-send or it could hide a successor tracker of the
                // same id.
                if (player.connection != null) this.seenBy.remove(player.connection);
                return;
            }
            if (!IslandEntityTracking.isBulkPairingCommit(this)
                    && !IslandEntityTracking.isRemovalCommit(this, player)
                    && IslandEntityTracking.stageRemovalIfOwned(this, player)) {
                IslandEntityTracking.unregisterIfIdle(this);
                return;
            }
            original.call(player);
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
