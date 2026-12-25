package com.axalotl.fabrolia.common.mixin.vmp;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.parallelised.utils.FabroliaTrackingDirtyFlag;
import com.axalotl.fabrolia.common.regions.IslandEntityTracking;
import com.axalotl.fabrolia.common.regions.IslandTrackedEntityAccess;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionTaskFanIn;
import com.axalotl.fabrolia.common.regions.TrackedEntityPassAccess;
import com.axalotl.fabrolia.common.regions.TrackerIndexChanges;
import com.axalotl.fabrolia.common.regions.TrackingViewerPass;
import com.axalotl.fabrolia.common.regions.VmpTrackerIndexApply;
import com.axalotl.fabrolia.common.regions.VmpTrackingFanoutGate;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.ishland.vmp.common.maps.AreaMap;
import com.ishland.vmp.common.playerwatching.NearbyEntityTracking;
import com.ishland.vmp.mixins.access.IThreadedAnvilChunkStorage;
import com.ishland.vmp.mixins.access.IThreadedAnvilChunkStorageLevelManager;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Fabrolia's tick for VMP's nearby-entity tracker: runs parallel position snapshots and viewer
 * discovery passes that hand pairing mutations to each tracker's owner via staged updates, while
 * non-player tracker adds/removes queue without taking the tracker lock and apply off-Main or
 * at the next tick head.
 */
@Pseudo
@Mixin(targets = "com.ishland.vmp.common.playerwatching.NearbyEntityTracking", remap = false)
public abstract class NearbyEntityTrackingMixin
        implements TrackerIndexChanges.Index<ChunkMap.TrackedEntity, ServerPlayer>, VmpTrackerIndexApply {

    @Shadow @Final private AreaMap<ChunkMap.TrackedEntity> areaMap;
    @Shadow @Final private Reference2ReferenceLinkedOpenHashMap<ServerPlayer, ReferenceLinkedOpenHashSet<ChunkMap.TrackedEntity>> playerTrackers;
    @Shadow @Final private Reference2LongOpenHashMap<ChunkMap.TrackedEntity> tracker2ChunkPos;
    @Shadow private ChunkMap.DistanceManager ticketManager;

    /** Serializes VMP's structures: tick, player membership, locked add/remove, and off-tick applier. */
    @Unique private final ReentrantLock fabrolia$lock = new ReentrantLock();
    @Unique private final TrackerIndexChanges<ChunkMap.TrackedEntity, ServerPlayer> fabrolia$indexChanges =
            new TrackerIndexChanges<>();
    @Unique private boolean fabrolia$applyingStructuralChange;
    @Unique private long fabrolia$lastSeenDirty = -1;
    @Unique private final Reference2ObjectOpenHashMap<ServerPlayer, ViewerCursor> fabrolia$viewerCursors =
            new Reference2ObjectOpenHashMap<>();

    /** Dense mirror of {@code tracker2ChunkPos} for parallel snapshot batches; guarded by the lock. */
    @Unique private ChunkMap.TrackedEntity[] fabrolia$dense = new ChunkMap.TrackedEntity[256];
    @Unique private long[] fabrolia$denseChunks = new long[256];
    @Unique private int fabrolia$denseSize;

    /** Per-tick scratch: snapshot chunk per dense slot and moved slot indices per batch. */
    @Unique private long[] fabrolia$snapshotChunks = new long[0];
    @Unique private int[] fabrolia$snapshotMoved = new int[0];

    @Unique private final AtomicBoolean fabrolia$applierLive = new AtomicBoolean();

    @Shadow protected abstract void tickStaging();
    @Shadow public abstract void removeEntityTracker(ChunkMap.TrackedEntity tracker);

    @Shadow
    private void addEntityTrackerAreaMap(ChunkMap.TrackedEntity tracker) {
        throw new AssertionError("shadow");
    }

    @Shadow
    private static ChunkPos getEntityChunkPos(Entity entity) {
        throw new AssertionError("shadow");
    }

    @Shadow
    private int getChunkViewDistance(ChunkMap.TrackedEntity tracker) {
        throw new AssertionError("shadow");
    }

    @WrapOperation(method = "tickStaging",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap$TrackedEntity;updatePlayers(Ljava/util/List;)V"))
    private void fabrolia$captureStagedUpdate(ChunkMap.TrackedEntity tracker, List<ServerPlayer> players,
                                              Operation<Void> original) {
        if (tracker instanceof IslandTrackedEntityAccess access
                && IslandEntityTracking.stageBulkPairingRefreshIfOwned(access)) {
            return;
        }
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(tracker, players));
    }

    /** Collapse VMP's per-player initial burst in addEntityTracker into one owner-tail bulk refresh. */
    @WrapOperation(method = "addEntityTracker",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap$TrackedEntity;updatePlayer("
                            + "Lnet/minecraft/server/level/ServerPlayer;)V"))
    private void fabrolia$captureInitialTrackerPlayers(
            ChunkMap.TrackedEntity tracker, ServerPlayer player, Operation<Void> original) {
        if (tracker instanceof IslandTrackedEntityAccess access
                && IslandEntityTracking.stageBulkPairingRefreshIfOwned(access)) {
            return;
        }
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(tracker, player));
    }

    /** Queues non-player trackers without the lock; players and unstageable trackers stay locked. */
    @WrapMethod(method = "addEntityTracker")
    private void fabrolia$lockAdd(ChunkMap.TrackedEntity tracker, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            // A removal that already entered for this generation wins: never index it.
            if (!((TrackedEntityPassAccess) tracker).fabrolia$vmpRemoved()
                    && !this.fabrolia$queueAdd(tracker)) {
                fabrolia$lock.lock();
                try {
                    original.call(tracker);
                } finally {
                    fabrolia$lock.unlock();
                }
            }
            FabroliaTrackingDirtyFlag.markDirty();
        });
    }

    /** Tombstones first, then queues non-player removals without taking the tracker lock. */
    @WrapMethod(method = "removeEntityTracker")
    private void fabrolia$lockRemove(ChunkMap.TrackedEntity tracker, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (this.fabrolia$applyingStructuralChange && fabrolia$lock.isHeldByCurrentThread()) {
                original.call(tracker);
                this.fabrolia$denseRemove(tracker);
                return;
            }
            ((TrackedEntityPassAccess) tracker).fabrolia$markVmpRemoved();
            if (fabrolia$enabled() && !(tracker.entity instanceof ServerPlayer)) {
                this.fabrolia$indexChanges.queueRemove(tracker);
            } else {
                fabrolia$lock.lock();
                try {
                    original.call(tracker);
                    this.fabrolia$denseRemove(tracker);
                    this.fabrolia$indexChanges.forget(tracker);
                } finally {
                    fabrolia$lock.unlock();
                }
            }
            FabroliaTrackingDirtyFlag.markDirty();
        });
    }

    /** Every locked area-map insertion honours the tombstone and updates the dense mirror. */
    @WrapMethod(method = "addEntityTrackerAreaMap")
    private void fabrolia$skipRemovedIndexInsertion(ChunkMap.TrackedEntity tracker, Operation<Void> original) {
        TrackedEntityPassAccess pass = (TrackedEntityPassAccess) tracker;
        if (pass.fabrolia$vmpRemoved() || pass.fabrolia$islandTrackingStateRelaxed()
                == IslandTrackedEntityAccess.TRACKING_RETIRED) return;
        if (!fabrolia$lock.isHeldByCurrentThread()) {
            throw new IllegalStateException("VMP area-index insertion without the tracker index lock");
        }
        original.call(tracker);
        if (this.tracker2ChunkPos.containsKey(tracker)) {
            this.fabrolia$denseAdd(tracker, this.tracker2ChunkPos.getLong(tracker));
        }
    }

    @Unique
    private void fabrolia$denseAdd(ChunkMap.TrackedEntity tracker, long chunk) {
        TrackedEntityPassAccess pass = (TrackedEntityPassAccess) tracker;
        int slot = pass.fabrolia$denseSlot();
        if (slot != 0) {
            this.fabrolia$denseChunks[slot - 1] = chunk;
            return;
        }
        int size = this.fabrolia$denseSize;
        if (size == this.fabrolia$dense.length) {
            int capacity = size + (size >> 1);
            this.fabrolia$dense = Arrays.copyOf(this.fabrolia$dense, capacity);
            this.fabrolia$denseChunks = Arrays.copyOf(this.fabrolia$denseChunks, capacity);
        }
        this.fabrolia$dense[size] = tracker;
        this.fabrolia$denseChunks[size] = chunk;
        this.fabrolia$denseSize = size + 1;
        pass.fabrolia$setDenseSlot(size + 1);
    }

    @Unique
    private void fabrolia$denseRemove(ChunkMap.TrackedEntity tracker) {
        TrackedEntityPassAccess pass = (TrackedEntityPassAccess) tracker;
        int slot = pass.fabrolia$denseSlot();
        if (slot == 0) return;
        int index = slot - 1;
        int last = this.fabrolia$denseSize - 1;
        if (index > last || this.fabrolia$dense[index] != tracker) {
            throw new IllegalStateException("VMP dense tracker mirror lost its slot invariant");
        }
        if (index != last) {
            ChunkMap.TrackedEntity moved = this.fabrolia$dense[last];
            this.fabrolia$dense[index] = moved;
            this.fabrolia$denseChunks[index] = this.fabrolia$denseChunks[last];
            ((TrackedEntityPassAccess) moved).fabrolia$setDenseSlot(index + 1);
        }
        this.fabrolia$dense[last] = null;
        this.fabrolia$denseSize = last;
        pass.fabrolia$setDenseSlot(0);
    }

    /** Skip VMP's full refresh on player removal: Fabrolia's passes drop retired trackers and avoid nested fan-out. */
    @WrapOperation(method = "removeEntityTracker",
            at = @At(value = "INVOKE",
                    target = "Lcom/ishland/vmp/common/playerwatching/NearbyEntityTracking;tick0()V"))
    private void fabrolia$skipPlayerRemovalRefresh(NearbyEntityTracking self, Operation<Void> original) {
        if (fabrolia$enabled()) return;
        original.call(self);
    }

    /** Publish bulk-pairing bit and queued insertion under the tracker monitor so removals always find it. */
    @Unique
    private boolean fabrolia$queueAdd(ChunkMap.TrackedEntity tracker) {
        if (!fabrolia$enabled() || tracker.entity instanceof ServerPlayer
                || !(tracker instanceof IslandTrackedEntityAccess access)) return false;
        synchronized (tracker) {
            if (!IslandEntityTracking.stageBulkPairingRefreshIfOwned(access)) return false;
            this.fabrolia$indexChanges.queueAdd(tracker);
        }
        return true;
    }

    @Override
    public boolean fabrolia$indexed(ChunkMap.TrackedEntity tracker) {
        return this.tracker2ChunkPos.containsKey(tracker);
    }

    @Override
    public void fabrolia$insert(ChunkMap.TrackedEntity tracker) {
        this.addEntityTrackerAreaMap(tracker);
    }

    @Override
    public void fabrolia$remove(ChunkMap.TrackedEntity tracker) {
        this.fabrolia$applyingStructuralChange = true;
        try {
            this.removeEntityTracker(tracker);
        } finally {
            this.fabrolia$applyingStructuralChange = false;
        }
    }

    @Override
    public boolean fabrolia$gone(ChunkMap.TrackedEntity tracker) {
        TrackedEntityPassAccess pass = (TrackedEntityPassAccess) tracker;
        return pass.fabrolia$vmpRemoved() || pass.fabrolia$islandTrackingStateRelaxed()
                == IslandTrackedEntityAccess.TRACKING_RETIRED;
    }

    @Override
    public boolean fabrolia$viewersSettled(ChunkMap.TrackedEntity tracker, Consumer<ServerPlayer> viewerSink) {
        return ((TrackedEntityPassAccess) tracker).fabrolia$passViewersSettled(viewerSink);
    }

    @Override
    public Set<ChunkMap.TrackedEntity> fabrolia$trackedBy(ServerPlayer viewer) {
        return this.playerTrackers.get(viewer);
    }

    @Override
    public boolean fabrolia$absentAndIdle(ChunkMap.TrackedEntity tracker, ServerPlayer viewer) {
        return ((TrackedEntityPassAccess) tracker).fabrolia$passAbsentAndIdle(viewer);
    }

    @Override
    public void fabrolia$removeViewer(ChunkMap.TrackedEntity tracker, ServerPlayer viewer) {
        tracker.removePlayer(viewer);
    }

    /** Resets VMP's cached prev XYZ to NaN on addPlayer so post-teleport players pair with stationary entities. */
    @Unique private static final Field fabrolia$VMP_PREV_X;
    @Unique private static final Field fabrolia$VMP_PREV_Y;
    @Unique private static final Field fabrolia$VMP_PREV_Z;
    static {
        Field x = null, y = null, z = null;
        try {
            Class<?> cls = ServerPlayer.class;
            x = cls.getDeclaredField("vmpTracking$prevX");
            y = cls.getDeclaredField("vmpTracking$prevY");
            z = cls.getDeclaredField("vmpTracking$prevZ");
            x.setAccessible(true);
            y.setAccessible(true);
            z.setAccessible(true);
        } catch (NoSuchFieldException | SecurityException ignored) {
            x = y = z = null;
        }
        fabrolia$VMP_PREV_X = x;
        fabrolia$VMP_PREV_Y = y;
        fabrolia$VMP_PREV_Z = z;
    }

    @Unique
    private static void fabrolia$resetVmpPositionCache(ServerPlayer player) {
        if (fabrolia$VMP_PREV_X == null) return;
        try {
            fabrolia$VMP_PREV_X.setDouble(player, Double.NaN);
            fabrolia$VMP_PREV_Y.setDouble(player, Double.NaN);
            fabrolia$VMP_PREV_Z.setDouble(player, Double.NaN);
        } catch (IllegalAccessException failure) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    @WrapMethod(method = "addPlayer")
    private void fabrolia$lockAddPlayer(ServerPlayer player, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            fabrolia$lock.lock();
            try {
                original.call(player);
                this.fabrolia$viewerCursors.remove(player);
            } finally {
                fabrolia$lock.unlock();
            }
            fabrolia$resetVmpPositionCache(player);
            FabroliaTrackingDirtyFlag.markDirty();
        });
    }

    /** Apply queued adds before removal and sweep fresh trackers so a respawned connection leaves seenBy cleanly. */
    @WrapMethod(method = "removePlayer")
    private void fabrolia$lockRemovePlayer(ServerPlayer player, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            fabrolia$lock.lock();
            try {
                this.fabrolia$indexChanges.apply(this);
                original.call(player);
                this.fabrolia$indexChanges.removeViewer(player, this);
                this.fabrolia$viewerCursors.remove(player);
            } finally {
                fabrolia$lock.unlock();
            }
            FabroliaTrackingDirtyFlag.markDirty();
        });
    }

    @WrapMethod(method = "tick")
    private void fabrolia$lockTick(ChunkMap.DistanceManager ticketManager, Operation<Void> original) {
        fabrolia$lock.lock();
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(ticketManager));
        } finally {
            fabrolia$lock.unlock();
        }
        // Schedule after unlock: the applier uses tryLock and exits if the lock is still held.
        RegionScheduler.runSuccessBodyIfHealthy(this::fabrolia$scheduleIndexApply);
    }

    /**
     * Publishes one non-blocking off-Main application of queued add/remove changes; if another
     * holder has the lock the task exits and the next tick0/removePlayer applies the queue.
     */
    @Override
    public void fabrolia$scheduleIndexApply() {
        if (!fabrolia$enabled() || !RegionScheduler.admitsRoots()
                || this.fabrolia$indexChanges.queued() <= 0) return;
        ExecutorService executor = fabrolia$dispatchExecutor();
        if (executor == null || !this.fabrolia$applierLive.compareAndSet(false, true)) return;
        boolean published = false;
        try {
            RegionScheduler.executeTrackedExternal(executor, this::fabrolia$runApplier);
            published = true;
        } finally {
            if (!published) this.fabrolia$applierLive.set(false);
        }
    }

    @Unique
    private void fabrolia$runApplier() {
        try {
            if (!this.fabrolia$lock.tryLock()) return;
            try {
                RegionScheduler.runSuccessBodyIfHealthy(() -> this.fabrolia$indexChanges.apply(this));
            } finally {
                this.fabrolia$lock.unlock();
            }
        } finally {
            this.fabrolia$applierLive.set(false);
        }
    }

    @WrapMethod(method = "tick0")
    private void fabrolia$tick0(Operation<Void> original) {
        if (!fabrolia$lock.isHeldByCurrentThread()) {
            throw new IllegalStateException("VMP tracker tick entered without its structural lock");
        }
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            this.fabrolia$indexChanges.apply(this);
            if (fabrolia$enabled()) {
                this.fabrolia$tickTrackers();
            } else {
                original.call();
                // Keep dense mirror chunk values aligned after VMP's own tick moves entries.
                for (int k = 0, n = this.fabrolia$denseSize; k < n; k++) {
                    this.fabrolia$denseChunks[k] = this.tracker2ChunkPos.getLong(this.fabrolia$dense[k]);
                }
            }
            this.fabrolia$indexChanges.graduate(this);
        });
    }

    @Unique
    private void fabrolia$tickTrackers() {
        if (this.fabrolia$idle()) return;
        // Staged trackers (players, and trackers added while Fabrolia tracking
        // was off) keep VMP's per-tick all-player refresh until they enter the index.
        this.tickStaging();

        ExecutorService executor = fabrolia$dispatchExecutor();
        this.fabrolia$snapshotTrackers(executor);

        int viewers = this.playerTrackers.size();
        if (viewers == 0) return;
        ChunkMap chunkMap = ((IThreadedAnvilChunkStorageLevelManager) this.ticketManager).getField_17443();
        TickContext context = new TickContext(chunkMap, this.areaMap);
        ViewerJob[] jobs = new ViewerJob[viewers];
        int index = 0;
        for (Map.Entry<ServerPlayer, ReferenceLinkedOpenHashSet<ChunkMap.TrackedEntity>> entry
                : this.playerTrackers.entrySet()) {
            ServerPlayer viewer = entry.getKey();
            ViewerCursor cursor = this.fabrolia$viewerCursors.get(viewer);
            if (cursor == null) {
                cursor = new ViewerCursor();
                this.fabrolia$viewerCursors.put(viewer, cursor);
            }
            jobs[index++] = new ViewerJob(viewer, entry.getValue(), cursor);
        }
        if (this.fabrolia$viewerCursors.size() > viewers) {
            this.fabrolia$viewerCursors.keySet().removeIf(
                    viewer -> !this.playerTrackers.containsKey(viewer));
        }
        if (executor == null || viewers < 2) {
            for (ViewerJob job : jobs) {
                RegionScheduler.runSuccessBodyIfHealthy(() -> fabrolia$passViewer(job, context));
            }
            return;
        }
        fabrolia$runFanout(executor, viewers,
                (gate, batch) -> gate.runNext(() -> fabrolia$passViewer(jobs[batch], context)));
    }

    /** Idle when nothing moved (dirty counter) and no viewer changed position. */
    @Unique
    private boolean fabrolia$idle() {
        long counter = FabroliaTrackingDirtyFlag.current();
        if (counter != this.fabrolia$lastSeenDirty) {
            this.fabrolia$lastSeenDirty = counter;
            return false;
        }
        for (ServerPlayer viewer : this.playerTrackers.keySet()) {
            ViewerCursor cursor = this.fabrolia$viewerCursors.get(viewer);
            if (cursor == null || fabrolia$moved(viewer.position(), cursor.previous)) return false;
        }
        return true;
    }

    /** Snapshots indexed trackers over the dense mirror (parallel when large), then updates moved area-map entries. */
    @Unique
    private void fabrolia$snapshotTrackers(ExecutorService executor) {
        int count = this.fabrolia$denseSize;
        if (count != this.tracker2ChunkPos.size()) {
            throw new IllegalStateException("VMP dense tracker mirror diverged from its area index: "
                    + count + " != " + this.tracker2ChunkPos.size());
        }
        if (count == 0) return;
        if (this.fabrolia$snapshotChunks.length < count) {
            int capacity = Math.max(count, this.fabrolia$snapshotChunks.length * 3 / 2);
            this.fabrolia$snapshotChunks = new long[capacity];
            this.fabrolia$snapshotMoved = new int[capacity];
        }
        ChunkMap.TrackedEntity[] trackers = this.fabrolia$dense;
        long[] indexedChunks = this.fabrolia$denseChunks;
        long[] chunks = this.fabrolia$snapshotChunks;
        int[] moved = this.fabrolia$snapshotMoved;
        int batch;
        int[] movedCounts;
        if (executor == null || count < 4096) {
            batch = count;
            movedCounts = new int[1];
            RegionScheduler.runSuccessBodyIfHealthy(() -> movedCounts[0] = fabrolia$snapshotRange(
                    trackers, indexedChunks, chunks, moved, 0, count));
        } else {
            int slots = Math.max(1, ParallelProcessor.getPoolSize()) << 1;
            batch = Math.max(512, (count + slots - 1) / slots);
            int batches = (count + batch - 1) / batch;
            movedCounts = new int[batches];
            int batchSize = batch;
            fabrolia$runFanout(executor, batches, (gate, batchIndex) -> {
                int from = batchIndex * batchSize;
                int to = Math.min(from + batchSize, count);
                gate.runNext(() -> movedCounts[batchIndex] = fabrolia$snapshotRange(
                        trackers, indexedChunks, chunks, moved, from, to));
            });
        }
        for (int b = 0; b < movedCounts.length; b++) {
            int from = b * batch;
            for (int i = 0, n = movedCounts[b]; i < n; i++) {
                int k = moved[from + i];
                long chunk = chunks[k];
                ChunkMap.TrackedEntity tracker = trackers[k];
                this.areaMap.update(tracker, (int) chunk, (int) (chunk >>> 32),
                        this.getChunkViewDistance(tracker));
                this.tracker2ChunkPos.put(tracker, chunk);
                indexedChunks[k] = chunk;
            }
        }
    }

    /** Snapshots dense slots {@code [from, to)}; records area-chunk changes in {@code moved[from..]}. */
    @Unique
    private static int fabrolia$snapshotRange(ChunkMap.TrackedEntity[] trackers,
                                              long[] indexedChunks, long[] chunks,
                                              int[] moved, int from, int to) {
        int movedCount = 0;
        for (int k = from; k < to; k++) {
            ChunkMap.TrackedEntity tracker = trackers[k];
            long chunk = getEntityChunkPos(tracker.entity).pack();
            chunks[k] = chunk;
            boolean changed = chunk != indexedChunks[k];
            ((TrackedEntityPassAccess) tracker).fabrolia$passSnapshot(changed);
            if (changed) moved[from + movedCount++] = k;
        }
        return movedCount;
    }

    @Unique
    private static void fabrolia$passViewer(ViewerJob job, TickContext context) {
        ServerPlayer viewer = job.viewer;
        Vec3 position = viewer.position();
        boolean moved = fabrolia$moved(position, job.cursor.previous);
        job.cursor.previous = position;
        Set<ChunkMap.TrackedEntity> inRange = context.areaMap
                .getObjectsInRange(getEntityChunkPos(viewer).pack());
        int viewDistance = ((IThreadedAnvilChunkStorage) context.chunkMap)
                .invokeGetViewDistance(viewer);
        TrackingViewerPass.run(moved, inRange, job.tracked,
                new ViewerTrackers(viewer, position, viewDistance));
    }

    @Unique
    private static boolean fabrolia$moved(Vec3 position, Vec3 previous) {
        return previous == null || position.x != previous.x
                || position.y != previous.y || position.z != previous.z;
    }

    @Unique
    private static final class ViewerTrackers
            implements TrackingViewerPass.Trackers<ChunkMap.TrackedEntity> {
        private final ServerPlayer viewer;
        private final Vec3 position;
        private final int viewDistance;

        private ViewerTrackers(ServerPlayer viewer, Vec3 position, int viewDistance) {
            this.viewer = viewer;
            this.position = position;
            this.viewDistance = viewDistance;
        }

        @Override
        public boolean retired(ChunkMap.TrackedEntity tracker) {
            return ((TrackedEntityPassAccess) tracker).fabrolia$islandTrackingStateRelaxed()
                    == IslandTrackedEntityAccess.TRACKING_RETIRED;
        }

        @Override
        public boolean moved(ChunkMap.TrackedEntity tracker) {
            return ((TrackedEntityPassAccess) tracker).fabrolia$passMoved();
        }

        @Override
        public boolean pairingCurrent(ChunkMap.TrackedEntity tracker) {
            return ((TrackedEntityPassAccess) tracker)
                    .fabrolia$passPairingCurrent(this.viewer, this.position, this.viewDistance);
        }

        @Override
        public boolean absentAndIdle(ChunkMap.TrackedEntity tracker) {
            return ((TrackedEntityPassAccess) tracker).fabrolia$passAbsentAndIdle(this.viewer);
        }

        @Override
        public void updatePlayer(ChunkMap.TrackedEntity tracker) {
            RegionScheduler.throwWorkerFailureIfAny();
            tracker.updatePlayer(this.viewer);
        }

        @Override
        public void removePlayer(ChunkMap.TrackedEntity tracker) {
            RegionScheduler.throwWorkerFailureIfAny();
            tracker.removePlayer(this.viewer);
        }
    }

    @Unique
    private static final class TickContext {
        private final ChunkMap chunkMap;
        private final AreaMap<ChunkMap.TrackedEntity> areaMap;

        private TickContext(ChunkMap chunkMap, AreaMap<ChunkMap.TrackedEntity> areaMap) {
            this.chunkMap = chunkMap;
            this.areaMap = areaMap;
        }
    }

    @Unique
    private static final class ViewerJob {
        private final ServerPlayer viewer;
        private final ReferenceLinkedOpenHashSet<ChunkMap.TrackedEntity> tracked;
        private final ViewerCursor cursor;

        private ViewerJob(ServerPlayer viewer,
                          ReferenceLinkedOpenHashSet<ChunkMap.TrackedEntity> tracked,
                          ViewerCursor cursor) {
            this.viewer = viewer;
            this.tracked = tracked;
            this.cursor = cursor;
        }
    }

    @Unique
    private static final class ViewerCursor {
        private Vec3 previous;
    }

    /** Runs {@code batchCount} batches across pool helpers and the caller via a shared counter. */
    @Unique
    private static void fabrolia$runFanout(ExecutorService executor, int batchCount, GatedBatch body) {
        if (batchCount <= 0) return;
        VmpTrackingFanoutGate gate = new VmpTrackingFanoutGate();
        AtomicInteger nextBatch = new AtomicInteger();
        GatedBatch claiming = (claimGate, ignored) -> {
            int batch;
            while (claimGate.failureOrNull() == null
                    && (batch = nextBatch.getAndIncrement()) < batchCount) {
                body.run(claimGate, batch);
            }
        };
        int helpers = Math.min(batchCount - 1, Math.max(1, ParallelProcessor.getPoolSize()));
        FanoutTask[] tasks = new FanoutTask[Math.max(0, helpers)];
        int submitted = 0;
        try {
            for (int helper = 0; helper < helpers; helper++) {
                FanoutTask task = new FanoutTask(gate, claiming, helper);
                tasks[submitted++] = task;
                gate.runNext(() -> {
                    RegionScheduler.executeTrackedExternal(accepted -> {
                        task.acceptedBody = accepted;
                        executor.execute(task);
                    }, () -> gate.runNext(() -> task.body.run(gate, task.batchIndex)));
                    task.acceptPublication();
                });
            }
            claiming.run(gate, -1);
        } catch (Throwable failure) {
            gate.publishFailure(failure);
        }
        for (int i = 0; i < submitted; i++) {
            tasks[i].cancelUnstarted();
        }
        fabrolia$awaitFanout(tasks, submitted, gate);
    }

    @Unique
    private static void fabrolia$awaitFanout(FanoutTask[] tasks, int count, VmpTrackingFanoutGate gate) {
        boolean interrupted = Thread.interrupted();
        boolean complete;
        do {
            Throwable failure = gate.failureOrNull();
            if (failure != null) {
                for (int i = 0; i < count; i++) {
                    tasks[i].cancelBeforeRun(failure);
                }
            }
            complete = true;
            for (int i = 0; i < count; i++) {
                if (!tasks[i].done.isDone()) {
                    complete = false;
                    break;
                }
            }
            if (!complete) {
                if (Thread.interrupted()) interrupted = true;
                LockSupport.parkNanos(20_000L);
            }
        } while (!complete);
        if (Thread.interrupted()) interrupted = true;

        for (int i = 0; i < count; i++) {
            try {
                tasks[i].done.join();
            } catch (Throwable encoded) {
                Throwable original = encoded instanceof CompletionException && encoded.getCause() != null
                        ? encoded.getCause() : encoded;
                gate.publishFailure(original);
            }
        }
        try {
            RegionScheduler.throwWorkerFailureIfAny();
        } catch (Throwable fatal) {
            gate.publishFailure(fatal);
        }
        if (interrupted) Thread.currentThread().interrupt();

        Throwable failure = gate.failureOrNull();
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    @Unique
    private static boolean fabrolia$enabled() {
        return !FabroliaConfig.disabled && FabroliaConfig.enableFabroliaVmpTracking;
    }

    @Unique
    private static ExecutorService fabrolia$dispatchExecutor() {
        ExecutorService executor = ParallelProcessor.executor;
        return executor != null && !executor.isShutdown() ? executor : null;
    }

    @Unique
    private static final class FanoutTask implements Runnable {
        private static final int OFFERING = 0;
        private static final int ACCEPTED = 1;
        private static final int PUBLICATION_CANCELLED = 2;

        private static final int QUEUED = 0;
        private static final int RUNNING = 1;
        private static final int TERMINAL = 2;
        private static final int CANCELLED = 3;

        private final VmpTrackingFanoutGate gate;
        private final GatedBatch body;
        private final int batchIndex;
        private final AtomicInteger state = new AtomicInteger(QUEUED);
        private final AtomicInteger publication = new AtomicInteger(OFFERING);
        private final Thread publisher = Thread.currentThread();
        private final CompletableFuture<Void> done = new CompletableFuture<>();
        private Runnable acceptedBody;
        private volatile boolean inlineAttempt;

        private FanoutTask(VmpTrackingFanoutGate gate, GatedBatch body, int batchIndex) {
            this.gate = gate;
            this.body = body;
            this.batchIndex = batchIndex;
        }

        @Override
        public void run() {
            if (this.publication.get() == OFFERING && Thread.currentThread() == this.publisher) {
                this.inlineAttempt = true;
                return;
            }
            if (!this.awaitAcceptedPublication()) return;
            if (!this.state.compareAndSet(QUEUED, RUNNING)) return;
            Throwable failure = null;
            try {
                this.acceptedBody.run();
            } catch (Throwable thrown) {
                failure = this.gate.publishFailure(thrown);
            } finally {
                this.state.set(TERMINAL);
                this.gate.completeTerminal(this.done);
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }
        }

        void acceptPublication() {
            if (this.publication.compareAndSet(OFFERING, ACCEPTED) && this.inlineAttempt) {
                this.run();
            }
        }

        private boolean awaitAcceptedPublication() {
            int spins = 0;
            while (true) {
                int observed = this.publication.get();
                if (observed != OFFERING) {
                    return observed == ACCEPTED;
                }
                if (++spins < 256) {
                    Thread.onSpinWait();
                } else {
                    LockSupport.parkNanos(20_000L);
                }
            }
        }

        /** Closes an unstarted helper's permit once all batches are claimed. */
        void cancelUnstarted() {
            if (this.publication.get() != ACCEPTED
                    || !this.state.compareAndSet(QUEUED, CANCELLED)) return;
            try {
                if (this.acceptedBody instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
                    cancellable.cancelQueuedBeforeStart();
                }
            } catch (Throwable cancellationFailure) {
                this.gate.publishFailure(cancellationFailure);
            } finally {
                this.gate.completeTerminal(this.done);
            }
        }

        void cancelBeforeRun(Throwable failure) {
            if (!this.state.compareAndSet(QUEUED, CANCELLED)) return;
            this.publication.compareAndSet(OFFERING, PUBLICATION_CANCELLED);
            try {
                if (this.acceptedBody instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
                    cancellable.cancelQueuedBeforeStartWithFailure(failure);
                }
            } catch (Throwable cancellationFailure) {
                this.gate.publishFailure(cancellationFailure);
            } finally {
                this.gate.completeTerminal(this.done);
            }
        }
    }

    @Unique
    @FunctionalInterface
    private interface GatedBatch {
        void run(VmpTrackingFanoutGate gate, int batchIndex);
    }
}
