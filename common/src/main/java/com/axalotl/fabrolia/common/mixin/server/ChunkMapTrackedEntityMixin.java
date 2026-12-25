package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.parallelised.utils.ConcurrentIdentitySet;
import com.axalotl.fabrolia.common.regions.IslandEntityTracking;
import com.axalotl.fabrolia.common.regions.IslandPairingQueue;
import com.axalotl.fabrolia.common.regions.IslandPendingPairing;
import com.axalotl.fabrolia.common.regions.IslandTrackedEntityAccess;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.TrackedEntityPassAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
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

import java.util.List;
import java.util.Set;

@Mixin(value = ChunkMap.TrackedEntity.class)
public abstract class ChunkMapTrackedEntityMixin
        implements IslandTrackedEntityAccess, TrackedEntityPassAccess, ConcurrentIdentitySet.Keyed {

    @Unique
    private ConcurrentIdentitySet.IdentityKey<?> fabrolia$identityKey;

    @Override
    public ConcurrentIdentitySet.IdentityKey<?> fabrolia$identityKey() {
        return this.fabrolia$identityKey;
    }

    /**
     * Written under the tracker monitor, only from ACTIVE to RETIRED; volatile for
     * the lock-free reads of the tracker tick and Main's range-read check.
     */
    @Unique
    private volatile int fabrolia$islandTrackingState;

    /** Written under the tracker monitor; volatile for reads outside it. */
    @Unique
    private volatile com.axalotl.fabrolia.common.regions.IslandRegistry.PIsland
            fabrolia$islandTrackingOwner;

    /** The lock-free tracker pass needs only the idle/busy edge. An entered
     * commit remains busy even after detaching its last queued viewer. */
    @Unique
    private volatile boolean fabrolia$stagedMembershipWork;

    @Unique
    private int fabrolia$membershipCommitDepth;

    /** Tracker-tick snapshot; written by the pre-pass, read after its join. */
    @Unique
    private Vec3 fabrolia$passPreviousPos;

    @Unique
    private Vec3 fabrolia$passPos;

    @Unique
    private boolean fabrolia$passMoved;

    @Unique
    private int fabrolia$passRange;

    /** Position + 1 in the VMP tracker's dense area-index mirror; 0 = absent.
     *  Guarded by the tracker index lock. */
    @Unique
    private int fabrolia$denseSlot;

    /**
     * Set when VMP's removeEntityTracker is entered for this generation, before
     * the removal is queued or applied: a concurrent (or queued) insertion into
     * the area index observed after it must not resurrect the tracker.
     */
    @Unique
    private volatile boolean fabrolia$vmpRemoved;

    @Unique
    private boolean fabrolia$mainTrackingScheduled;

    @Unique
    private long fabrolia$mainTrackingScheduleSequence;

    @Unique
    private long fabrolia$mainTrackingScheduleToken;

    @Unique
    private boolean fabrolia$pendingBulkPairingRefresh;

    @Unique
    private int fabrolia$lastMainTrackingServerTick;

    @Unique
    private long fabrolia$islandTrackingPublicationGeneration;

    /**
     * Insertion-ordered FIFO of at most one staged obligation per viewer
     * identity (never by Entity.equals: a respawned ServerPlayer keeps its id).
     * Membership is coalesced per identity, so viewer removal must be O(1);
     * one player in a dense mob crowd removes from thousands of trackers.
     */
    @Unique
    private IslandPairingQueue<ServerPlayer,
            com.axalotl.fabrolia.common.regions.IslandPendingPairing>
            fabrolia$pendingIslandPairings;

    @Shadow
    private final Set<ServerGamePacketListenerImpl> seenBy = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Shadow
    @Final
    public Entity entity;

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

    /**
     * Mixin's default initialiser mode merges the initializer of a {@code @Shadow}
     * field into the target constructor (that is how {@code seenBy} above replaces
     * vanilla's set), but not the initializer of a {@code @Unique} field.
     * Initialise every non-default {@code @Unique} tracker value from an exact
     * target-constructor injection so a freshly created tracker can stage its
     * first login before any publication path observes it.
     */
    @Inject(
            method = "<init>(Lnet/minecraft/server/level/ChunkMap;"
                    + "Lnet/minecraft/world/entity/Entity;ILnet/minecraft/world/entity/UpdateInterval;Z)V",
            at = @At("RETURN"),
            require = 1)
    private void fabrolia$initializeIslandTrackingState(CallbackInfo ci) {
        this.fabrolia$islandTrackingState =
                IslandTrackedEntityAccess.TRACKING_ACTIVE;
        this.fabrolia$lastMainTrackingServerTick = Integer.MIN_VALUE;
        this.fabrolia$pendingIslandPairings = new IslandPairingQueue<>(2);
        this.fabrolia$identityKey = new ConcurrentIdentitySet.IdentityKey<>(this);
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
        return this.fabrolia$pendingBulkPairingRefresh
                || !this.fabrolia$pendingIslandPairings.isEmpty();
    }

    @Override
    public synchronized boolean fabrolia$queueIslandBulkPairingRefresh() {
        if (this.fabrolia$islandTrackingState
                == IslandTrackedEntityAccess.TRACKING_RETIRED) return false;
        if (!this.fabrolia$pendingBulkPairingRefresh) {
            this.fabrolia$pendingBulkPairingRefresh = true;
            this.fabrolia$publishStagedMembershipWork();
        }
        return true;
    }

    @Override
    public synchronized boolean fabrolia$queueIslandPairing(ServerPlayer player) {
        if (this.fabrolia$islandTrackingState
                == IslandTrackedEntityAccess.TRACKING_RETIRED
                || player == null || player == this.entity
                || player.connection == null) return false;
        var present = IslandPendingPairing.present(player);
        var staged = this.fabrolia$pendingIslandPairings.putIfAbsent(player, present);
        if (staged == null) {
            if (this.fabrolia$pendingIslandPairings.size() == 1) this.fabrolia$publishStagedMembershipWork();
        } else {
            var visible = staged.removes() ? staged.reentry() : staged;
            if (visible == null || !visible.matchesExactly(player)) {
                if (staged.removes()) {
                    // The viewer left and came back before the owner tail. The
                    // listener is still in seenBy, so a bare PRESENT would commit as
                    // a no-op while the client has already dropped the entity.
                    // Same queue position: the session's obligation was already ordered.
                    this.fabrolia$pendingIslandPairings.put(player, staged.withReentry(present));
                } else {
                    // Defensive only: vanilla assigns ServerPlayer.connection once per
                    // instance and every stager authenticates connection.player, so a
                    // record of another session for this identity is not reachable
                    // from vanilla. Should a mod rebind the listener in place, the
                    // stale record would be dropped at commit anyway; the fresh
                    // session takes the tail like any new obligation.
                    this.fabrolia$pendingIslandPairings.putAndMoveToLast(player, present);
                }
            }
        }
        return true;
    }

    @Override
    public synchronized boolean fabrolia$queueIslandRemoval(ServerPlayer player) {
        if (this.fabrolia$islandTrackingState
                == IslandTrackedEntityAccess.TRACKING_RETIRED
                || player == null || player.connection == null) return false;
        IslandPendingPairing staged = this.fabrolia$pendingIslandPairings.remove(player);
        // Withdraws a staged re-entry, never the uncommitted removal it waits behind.
        ServerGamePacketListenerImpl listener = staged != null && staged.removes()
                ? staged.listener() : player.connection;
        if (this.seenBy.contains(listener)) {
            this.fabrolia$pendingIslandPairings.put(player, new IslandPendingPairing(
                    player, listener, IslandPendingPairing.Intent.REMOVE));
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
        // Called for every tracker of every level by a departure on physical Main under the
        // all-island fence: nothing writes the queue meanwhile, and the flag is published under
        // this monitor whenever it changes. Without staged work there is nothing to apply.
        if (!this.fabrolia$stagedMembershipWork) return;
        synchronized (this) {
            this.fabrolia$commitStagedPairingNowLocked(viewer);
        }
    }

    @Unique
    private void fabrolia$commitStagedPairingNowLocked(ServerPlayer viewer) {
        if (this.fabrolia$pendingIslandPairings.isEmpty()) return;
        // Every record for this client, in queue order: the viewer's own, and a predecessor's
        // that a respawn or the End exit left keyed by the old player object on the same listener.
        net.minecraft.server.network.ServerGamePacketListenerImpl client = viewer.connection;
        java.util.ArrayList<ServerPlayer> matched = null;
        for (var entry : this.fabrolia$pendingIslandPairings.entrySet()) {
            com.axalotl.fabrolia.common.regions.IslandPendingPairing pending = entry.getValue();
            if (entry.getKey() == viewer || client != null && pending.listener() == client) {
                if (matched == null) matched = new java.util.ArrayList<>(2);
                matched.add(entry.getKey());
            }
        }
        if (matched == null) return;
        java.util.ArrayList<com.axalotl.fabrolia.common.regions.IslandPendingPairing> records =
                new java.util.ArrayList<>(matched.size());
        for (ServerPlayer key : matched) records.add(this.fabrolia$pendingIslandPairings.remove(key));
        this.fabrolia$publishStagedMembershipWork();
        for (com.axalotl.fabrolia.common.regions.IslandPendingPairing pending : records) {
            // A staged add, alone or behind a removal, is dropped: a departing client is never
            // shown the entity, and an immediate updatePlayer evaluates it right after this.
            if (pending.removes() && pending.matchesRemovalPlayer(pending.player())) {
                this.fabrolia$removeCapturedPairing(pending);
            }
        }
    }

    @Override
    public synchronized void fabrolia$commitIslandPairings() {
        // Nothing staged: provably a no-op. Do not publish an in-flight commit,
        // which would make every tail publication defeat the tracker tick's filter.
        if (!this.fabrolia$pendingBulkPairingRefresh
                && this.fabrolia$pendingIslandPairings.isEmpty()) return;
        // The lock-free tracker tick may skip a no-op updatePlayer only while no
        // commit can still change seenBy; an in-flight commit counts as staged work.
        this.fabrolia$membershipCommitDepth++;
        this.fabrolia$publishStagedMembershipWork();
        try {
            if (this.fabrolia$islandTrackingState
                    == IslandTrackedEntityAccess.TRACKING_RETIRED) {
                this.fabrolia$pendingBulkPairingRefresh = false;
                this.fabrolia$pendingIslandPairings.clear();
                return;
            }
            if (this.fabrolia$pendingBulkPairingRefresh
                    && this.entity.level() instanceof ServerLevel level) {
                // Keep the bit published until the exact transformed bulk method
                // finishes. Success consumes it after expanding the current
                // SnapshotList under owner/tracker authority. Failure escapes
                // immediately; this method neither catches it nor runs/requeues a
                // recovery body. The pre-existing bit is consumed only on success.
                boolean removalsSettled = this.fabrolia$commitRemovalsBeforeBulk();
                IslandEntityTracking.commitBulkPairingRefresh(this,
                        () -> this.updatePlayers(level.players()));
                // A declined removal hid its listener from this pass: refresh again behind it.
                this.fabrolia$pendingBulkPairingRefresh = !removalsSettled
                        && this.fabrolia$islandTrackingState
                        != IslandTrackedEntityAccess.TRACKING_RETIRED;
            }
            // Attempt at most the records staged at entry per publication generation. A normal
            // exact-range ADD decline is terminal: installed VMP's staging window
            // calls updatePlayers for every coarse candidate again, and retaining
            // every decline would turn 12k trackers x 100 players into a permanent
            // pending-record/Main-task storm. A transformed body failure escapes
            // immediately and therefore never advances to another pending identity.
            int attempts = this.fabrolia$pendingIslandPairings.beginDrain();
            for (int attempt = 0; attempt < attempts; attempt++) {
                boolean consumed = RegionScheduler.callSuccessBooleanIfHealthy(() -> {
                    if (this.fabrolia$pendingIslandPairings.isEmpty()) return false;
                    // Detach, validate and enter the exact transformed body under
                    // one admission. commitPairingInAdmittedBody deliberately has
                    // no nested W gate which could refuse this already-owned item.
                    IslandPendingPairing staged = this.fabrolia$pendingIslandPairings.removeFirst();
                    // Desired-ABSENT remains valid after disconnect, respawn or a
                    // dimension move. Those lifecycle edges are exactly when VMP
                    // invokes removePlayer and the old listener can still be in
                    // seenBy. Only the captured player/listener identity matters.
                    // A declined removal is restaged together with its re-entry.
                    if (staged.removes() && staged.matchesRemovalPlayer(staged.player())
                            && !this.fabrolia$commitStagedRemoval(staged)) return true;
                    // A viewer which came back is evaluated only now, behind its removal.
                    IslandPendingPairing pending = staged.removes() ? staged.reentry() : staged;
                    if (pending == null || !pending.matchesExactly(pending.player())
                            || pending.player().isRemoved()
                            || pending.player().hasDisconnected()
                            || this.entity.isRemoved()
                            || pending.player().level() != this.entity.level()) {
                        return true;
                    }
                    // Re-enter the exact transformed vanilla/VMP updatePlayer only at
                    // the owner tail. It revalidates range, visibility and chunk
                    // tracking, then preserves seenBy -> bundle -> callback -> debug
                    // order. The commit scope suppresses VMP's redundant pre-add
                    // tickAlways because the cache refresh just completed above.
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

    /**
     * The bulk refresh adds only listeners absent from seenBy, so it would skip a
     * viewer which returned (or respawned on the same listener) while its removal is
     * still staged, and that removal would then hide the entity for good. Commit
     * staged removals first; the refresh evaluates current visibility behind them.
     *
     * @return false when a removal did not commit and stays staged
     */
    @Unique
    private boolean fabrolia$commitRemovalsBeforeBulk() {
        java.util.ArrayList<ServerPlayer> leaving = null;
        for (var entry : this.fabrolia$pendingIslandPairings.entrySet()) {
            if (!entry.getValue().removes()) continue;
            if (leaving == null) leaving = new java.util.ArrayList<>(2);
            leaving.add(entry.getKey());
        }
        if (leaving == null) return true;
        boolean settled = true;
        for (ServerPlayer player : leaving) {
            settled &= RegionScheduler.callSuccessBooleanIfHealthy(() -> {
                // A callback of an earlier removal may have changed the queue.
                IslandPendingPairing staged = this.fabrolia$pendingIslandPairings.get(player);
                if (staged == null || !staged.removes()) return true;
                this.fabrolia$pendingIslandPairings.remove(player);
                if (!this.fabrolia$commitStagedRemoval(staged)) return false;
                // Kept: a viewer still joining is not in the level's player list yet.
                if (staged.reentry() != null) {
                    this.fabrolia$pendingIslandPairings.putIfAbsent(player, staged.reentry());
                }
                return true;
            });
        }
        return settled;
    }

    /**
     * Runs one detached REMOVE inside its caller's admission.
     *
     * @return false when nothing may follow it: the listener is still paired (the
     *         record is staged again) or the tracker retired
     */
    @Unique
    private boolean fabrolia$commitStagedRemoval(IslandPendingPairing pending) {
        IslandEntityTracking.commitPairingInAdmittedBody(
                this, pending, () -> this.fabrolia$removeCapturedPairing(pending));
        if (this.fabrolia$islandTrackingState
                == IslandTrackedEntityAccess.TRACKING_RETIRED) return false;
        if (!fabrolia$mustRetry(pending)) return true;
        // This is a post-body successor, not cleanup. A peer W
        // selected while the transformed body ran forbids re-arm.
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> this.fabrolia$restagePairing(pending));
        return false;
    }

    /**
     * Re-arms a detached REMOVE at the tail. Every stager validates that the
     * viewer's session is current, and a staged ADD never re-enters seenBy, so
     * a second record for the retried identity is a broken invariant. A respawn
     * successor staged on the same listener moves behind the retried removal:
     * committed ahead of it, its ADD would be a no-op and the removal final.
     */
    @Unique
    private void fabrolia$restagePairing(
            com.axalotl.fabrolia.common.regions.IslandPendingPairing pending) {
        if (this.fabrolia$pendingIslandPairings.putIfAbsent(
                pending.player(), pending) != null) {
            throw new IllegalStateException(
                    "island pairing retry found a second record for its viewer identity");
        }
        java.util.ArrayList<ServerPlayer> successors = null;
        for (var entry : this.fabrolia$pendingIslandPairings.entrySet()) {
            if (entry.getKey() == pending.player()
                    || entry.getValue().listener() != pending.listener()) continue;
            if (successors == null) successors = new java.util.ArrayList<>(1);
            successors.add(entry.getKey());
        }
        if (successors == null) return;
        for (ServerPlayer successor : successors) {
            this.fabrolia$pendingIslandPairings.getAndMoveToLast(successor);
        }
    }

    @Unique
    private boolean fabrolia$mustRetry(
            com.axalotl.fabrolia.common.regions.IslandPendingPairing pending) {
        return switch (pending.intent()) {
            case PRESENT -> false;
            case REMOVE -> this.seenBy.contains(pending.listener());
        };
    }

    /**
     * Uses vanilla's transformed removePlayer while the captured listener is
     * still current. If a respawn already rebound the player, remove exactly
     * the old listener instead of accidentally removing/sending to the new
     * session.
     */
    @Unique
    private void fabrolia$removeCapturedPairing(
            com.axalotl.fabrolia.common.regions.IslandPendingPairing pending) {
        if (pending.player().connection == pending.listener()) {
            this.removePlayer(pending.player());
            return;
        }
        this.fabrolia$removeCapturedPairingDirect(pending);
    }

    @Unique
    private void fabrolia$removeCapturedPairingDirect(
            com.axalotl.fabrolia.common.regions.IslandPendingPairing pending) {
        if (!this.seenBy.remove(pending.listener())) return;
        // Preserve the transformed vanilla order and failure boundary exactly.
        // If a callback throws, packet/debug publication after that callback did
        // not happen in vanilla either and must not be invented as recovery work.
        this.entity.stopSeenByPlayer(pending.player());
        pending.listener().send(new ClientboundRemoveEntitiesPacket(
                this.entity.getId()));
        if (this.seenBy.isEmpty() && this.entity.level() instanceof ServerLevel level) {
            level.debugSynchronizers().dropEntity(this.entity);
        }
    }

    @Override
    public synchronized com.axalotl.fabrolia.common.regions.IslandRegistry.PIsland
    fabrolia$islandTrackingOwner() {
        return this.fabrolia$islandTrackingOwner;
    }

    @Override
    public synchronized void fabrolia$setIslandTrackingOwner(
            com.axalotl.fabrolia.common.regions.IslandRegistry.PIsland island) {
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
        if (this.fabrolia$islandTrackingState
                == IslandTrackedEntityAccess.TRACKING_RETIRED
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
    public synchronized boolean fabrolia$tryBeginMainTrackingPublication(
            int serverTick) {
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
     * Vanilla's per-tick publication pass reads the entity-ticking range only
     * when neither {@code sectionPosChanged} nor {@code needsSync} is set. For a
     * tracker an island publishes, answer false before the range lookup: the
     * skipped body would only have reached {@link #fabrolia$skipIslandPublishedTracker}
     * and cleared the already clear {@code sectionPosChanged}. Both reads are
     * side-effect free, so the pass leaves exactly the state it left before.
     * The check takes no monitor: it reads the owner field once, then the state
     * ({@link IslandEntityTracking#ownerPublishesForMainPass}). A tracker without
     * an island owner keeps vanilla's read; an island that attaches it meanwhile
     * is still asked by the routed-call wrapper below.
     */
    @WrapOperation(method = "sendChanges()V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap$DistanceManager;inEntityTickingRange(J)Z"),
            require = 1)
    private boolean fabrolia$islandPublishedBeforeRangeRead(@Coerce Object distanceManager,
                                                           long chunk,
                                                           Operation<Boolean> original) {
        com.axalotl.fabrolia.common.regions.IslandRegistry.PIsland owner =
                this.fabrolia$islandTrackingOwner;
        if (owner != null && IslandEntityTracking.ownerPublishesForMainPass(
                owner, this.fabrolia$islandTrackingState, this.entity)) return false;
        return original.call(distanceManager, chunk);
    }

    /**
     * Vanilla's per-tick publication pass calls the routed
     * {@code ServerEntity.sendChanges} for every tracker in entity-ticking range
     * and for every tracker with {@code sectionPosChanged} or {@code needsSync}.
     * Skip that call when the route would only re-attach the tracker to the
     * island that already publishes it; vanilla's {@code sectionPosChanged = false}
     * still runs.
     */
    @WrapOperation(method = "sendChanges()V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerEntity;sendChanges()V"),
            require = 1)
    private void fabrolia$skipIslandPublishedTracker(ServerEntity serverEntity,
                                                     Operation<Void> original) {
        if (IslandEntityTracking.islandPublishesForMainPass(this, this.entity)) return;
        original.call(serverEntity);
    }

    @Override
    public synchronized boolean fabrolia$sendIslandChanges() {
        if (this.fabrolia$islandTrackingState
                == IslandTrackedEntityAccess.TRACKING_RETIRED) return false;
        long before = this.fabrolia$islandTrackingPublicationGeneration;
        this.serverEntity.sendChanges();
        return this.fabrolia$islandTrackingPublicationGeneration != before;
    }

    @Override
    public boolean fabrolia$passSnapshot(boolean areaChunkChanged) {
        Entity tracked = this.entity;
        Vec3 pos = tracked.position();
        Vec3 previous = this.fabrolia$passPreviousPos;
        // The area chunk was read before this position: a re-indexed tracker
        // counts as moved even if the snapshot position already matches.
        boolean moved = areaChunkChanged || previous == null || pos.x != previous.x
                || pos.y != previous.y || pos.z != previous.z;
        this.fabrolia$passPreviousPos = pos;
        this.fabrolia$passPos = pos;
        this.fabrolia$passMoved = moved;
        // Vanilla updatePlayer's range for this tick (installed VMP caches the
        // same getEffectiveRange value per server tick).
        this.fabrolia$passRange = tracked.getPassengers().isEmpty()
                ? this.scaledRange(this.range) : this.getEffectiveRange();
        BlockPos block = tracked.blockPosition();
        int sectionX = SectionPos.blockToSectionCoord(block.getX());
        int sectionY = SectionPos.blockToSectionCoord(block.getY());
        int sectionZ = SectionPos.blockToSectionCoord(block.getZ());
        SectionPos last = this.lastSectionPos;
        if (last == null || last.x() != sectionX || last.y() != sectionY
                || last.z() != sectionZ) {
            this.lastSectionPos = SectionPos.of(sectionX, sectionY, sectionZ);
            this.sectionPosChanged = true;
        }
        return moved;
    }

    @Override
    public boolean fabrolia$passMoved() {
        return this.fabrolia$passMoved;
    }

    /**
     * Exact vanilla visibility (installed VMP redirects isChunkTracked to true)
     * on this tick's snapshots. Any later move of either side is a move on the
     * next tick, which re-evaluates the pair.
     */
    @Override
    public boolean fabrolia$passPairingCurrent(ServerPlayer viewer, Vec3 viewerPos,
                                               int viewDistance) {
        if (this.fabrolia$islandTrackingState != IslandTrackedEntityAccess.TRACKING_ACTIVE
                || this.fabrolia$stagedMembershipWork) return false;
        Entity tracked = this.entity;
        if (viewer == tracked) return true;
        ServerGamePacketListenerImpl connection = viewer.connection;
        Vec3 pos = this.fabrolia$passPos;
        if (pos == null || connection == null || connection.player != viewer
                || tracked.isRemoved() || viewer.isRemoved() || viewer.hasDisconnected()
                || viewer.level() != tracked.level()) return false;
        boolean inRange = com.axalotl.fabrolia.common.regions.TrackingViewerPass.inVanillaRange(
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
    public boolean fabrolia$passViewersSettled(
            java.util.function.Consumer<ServerPlayer> viewerSink) {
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

    @WrapMethod(method = "sendToTrackingPlayers(Lnet/minecraft/network/protocol/Packet;)V")
    private void fabrolia$captureTrackingSend(Packet<?> packet, Operation<Void> original) {
        if (!IslandEntityTracking.captureSend(this, packet, false)) original.call(packet);
    }

    @WrapMethod(method = "sendToTrackingPlayersAndSelf(Lnet/minecraft/network/protocol/Packet;)V")
    private void fabrolia$captureTrackingAndSelfSend(Packet<?> packet, Operation<Void> original) {
        if (!IslandEntityTracking.captureSend(this, packet, true)) original.call(packet);
    }

    @WrapMethod(method = "updatePlayer(Lnet/minecraft/server/level/ServerPlayer;)V")
    private void updatePlayer(ServerPlayer player, Operation<Void> original) {
        synchronized (this) {
            // A stale VMP operation may outlive broadcastRemoved even though
            // the entity itself remains loaded. RETIRED is authoritative: the
            // old tracker generation can never pair again. Invalid/rebound
            // viewers likewise fail closed here; falling through would bypass
            // staging and run addPairing directly on a VMP worker.
            if (this.fabrolia$islandTrackingState
                    == IslandTrackedEntityAccess.TRACKING_RETIRED
                    || player == null || player == this.entity
                    || this.entity.isRemoved() || player.isRemoved()
                    || player.hasDisconnected() || player.connection == null
                    || player.connection.player != player
                    || player.level() != this.entity.level()) return;
            // Bulk and exact pairing commits must not expose a new viewer before Respawn.
            if (IslandEntityTracking.deferArrivalPairing(this, player)) return;
            if (IslandEntityTracking.isBulkPairingCommit(this)) {
                original.call(player);
            } else if (IslandEntityTracking.isPairingCommit(this, player)) {
                if (!IslandEntityTracking.pairingCommitStillCurrent(this, player)) return;
                original.call(player);
            } else {
                if (IslandEntityTracking.stagePairingIfOwned(this, player)) return;
                // Immediate evaluation overtakes the owner tail: a removal of this
                // client staged earlier still comes first.
                this.fabrolia$commitStagedPairingNowLocked(player);
                original.call(player);
            }
        }
        IslandEntityTracking.registerFromPairing(this);
    }

    @WrapMethod(method = "updatePlayers(Ljava/util/List;)V")
    private void fabrolia$stageBulkUpdatePlayers(
            List<ServerPlayer> players, Operation<Void> original) {
        synchronized (this) {
            if (this.fabrolia$islandTrackingState
                    == IslandTrackedEntityAccess.TRACKING_RETIRED) return;
            if (IslandEntityTracking.isBulkPairingCommit(this)) {
                original.call(players);
                return;
            }
            if (IslandEntityTracking.stageBulkPairingRefreshIfOwned(this)) return;
            original.call(players);
        }
    }

    /**
     * VMP may remove a pairing from one tracking worker while another worker is
     * inside {@link #updatePlayer}.  Use the exact same per-tracker intrinsic
     * monitor for both directions of the seenBy/serverEntity transition; the
     * concurrent seenBy set alone cannot make the multi-step pairing protocol
     * atomic.
     */
    @WrapMethod(method = "removePlayer(Lnet/minecraft/server/level/ServerPlayer;)V")
    private void fabrolia$removePlayer(ServerPlayer player,
                                       Operation<Void> original) {
        synchronized (this) {
            if (this.fabrolia$islandTrackingState
                    == IslandTrackedEntityAccess.TRACKING_RETIRED) {
                // broadcastRemoved already sent this viewer its removal (vanilla
                // leaves seenBy intact). A late VMP cleanup must not send a second
                // remove packet: it would hide a successor tracker of the same
                // entity id (respawned player, reloaded chunk) on that client.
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

    /** Serialises teardown of every pairing against update/remove on this tracker. */
    @WrapMethod(method = "broadcastRemoved()V")
    private synchronized void fabrolia$broadcastRemoved(Operation<Void> original) {
        // One teardown per generation: VMP's staged removal and ChunkMap's own
        // removal both call this; the second call must not re-send removals.
        if (this.fabrolia$islandTrackingState
                == IslandTrackedEntityAccess.TRACKING_RETIRED) return;
        // Chunk visibility can stop tracking without setting Entity.removalReason.
        // Retire this exact tracker generation before any remove packet is sent;
        // a later tracking start creates a different TrackedEntity instance.
        this.fabrolia$deactivateIslandTracking();
        IslandEntityTracking.retire(this);
        original.call();
    }
}
