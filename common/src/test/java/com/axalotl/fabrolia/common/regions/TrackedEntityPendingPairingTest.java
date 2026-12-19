package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.server.ChunkMapTrackedEntityMixin;
import com.axalotl.fabrolia.common.mixin.server.ServerEntityIslandTrackingMixin;
import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;

import static com.axalotl.fabrolia.common.regions.IslandEntityTracking.isPairingCommit;
import static com.axalotl.fabrolia.common.regions.IslandEntityTracking.isRemovalCommit;
import static com.axalotl.fabrolia.common.regions.IslandEntityTracking.pairingCommitStillCurrent;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.invoke;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;

/**
 * Commit order, per-identity coalescing and exact transformed re-entry for
 * staged viewer obligations. Unsafe-allocated players all carry entity id 0,
 * so any Entity.equals-keyed structure would silently merge distinct viewers.
 */
@Isolated
class TrackedEntityPendingPairingTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void removalCoalescesUnseenAddWithoutDisturbingOtherViewersOrder() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer a = f.player(), b = f.player(), c = f.player();
            assertTrue(f.tracker.fabrolia$queueIslandPairing(a));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(b));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(c));
            assertTrue(f.tracker.fabrolia$queueIslandRemoval(b),
                    "an unseen viewer's removal is accepted as a withdrawal");
            assertTrue(f.tracker.fabrolia$hasPendingIslandPairings());
            f.tracker.fabrolia$commitIslandPairings();
            assertEquals(List.of(a, c), f.tracker.paired);
            assertTrue(f.tracker.removed.isEmpty(), "nothing to remove for a never-paired viewer");
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings());
        }
    }

    @Test
    void seenViewerRemovalMovesToTailWhileIntentChangeKeepsPosition() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer a = f.player(), b = f.player(), c = f.player();
            f.tracker.viewers().add(a.connection);
            assertTrue(f.tracker.fabrolia$queueIslandPairing(a));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(b));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(c));
            // b becomes visible before its ADD commits: REVALIDATE replaces in place.
            f.tracker.viewers().add(b.connection);
            assertTrue(f.tracker.fabrolia$queueIslandPairing(b));
            // a's desired-ABSENT supersedes its REVALIDATE and is ordered last.
            assertTrue(f.tracker.fabrolia$queueIslandRemoval(a));
            f.tracker.fabrolia$commitIslandPairings();
            assertEquals(List.of(b, c), f.tracker.paired);
            assertEquals(List.of(a), f.tracker.removed);
            assertFalse(f.tracker.viewers().contains(a.connection));
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings());
        }
    }

    @Test
    void cancelledPairingLeavesNoObligation() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer a = f.player(), b = f.player();
            assertTrue(f.tracker.fabrolia$queueIslandPairing(a));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(b));
            f.tracker.fabrolia$cancelIslandPairing(a);
            assertTrue(f.tracker.fabrolia$hasPendingIslandPairings());
            f.tracker.fabrolia$commitIslandPairings();
            assertEquals(List.of(b), f.tracker.paired);
        }
    }

    @Test
    void respawnedSuccessorSharingListenerAndIdDoesNotReplacePredecessorRemoval() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer old = f.player();
            old.setId(7);
            f.tracker.viewers().add(old.connection);
            assertTrue(f.tracker.fabrolia$queueIslandRemoval(old));
            // Vanilla respawn: new ServerPlayer instance, same listener, same entity id.
            GuardedPlayer successor = f.player();
            successor.setId(7);
            successor.connection = old.connection;
            successor.connection.player = successor;
            assertEquals(old, successor, "Entity.equals conflates the respawn pair");
            assertTrue(f.tracker.fabrolia$queueIslandPairing(successor));
            f.tracker.fabrolia$commitIslandPairings();
            assertEquals(List.of(old), f.tracker.removed,
                    "the predecessor's desired-ABSENT must survive the successor's staging");
            assertEquals(List.of(successor), f.tracker.paired);
            assertTrue(f.tracker.viewers().contains(successor.connection));
        }
    }

    @Test
    void decoratedTransportCannotReviveARetiredPublisher() throws Exception {
        try (Fixture f = new Fixture()) {
            var publisher = new ServerEntityIslandTrackingMixin() {};
            Object transport = java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{ServerEntity.Synchronizer.class}, (proxy, method, args) -> {
                        throw new AssertionError("Unexpected transport call: " + method);
                    });
            field(ServerEntityIslandTrackingMixin.class, "synchronizer").set(publisher, transport);
            assertSame(transport, publisher.fabrolia$publicationOwner());
            publisher.fabrolia$bindPublicationTracker(f.tracker);
            f.tracker.retire();
            Object owner = publisher.fabrolia$publicationOwner();
            assertSame(f.tracker, owner);
            synchronized (owner) {
                assertEquals(IslandEntityTracking.Route.DROP, IslandEntityTracking.route(owner, f.entity));
            }
        }
    }

    @Test
    void retiredTrackerRefusesAndDropsStagedWork() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer a = f.player();
            assertTrue(f.tracker.fabrolia$queueIslandPairing(a));
            f.tracker.retire();
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings());
            assertFalse(f.tracker.fabrolia$queueIslandPairing(a));
            assertFalse(f.tracker.fabrolia$queueIslandRemoval(a));
            f.tracker.fabrolia$commitIslandPairings();
            assertTrue(f.tracker.paired.isEmpty());
        }
    }

    @Test
    void pairingCommitRequiresTheExactTrackerViewerAndCurrentListener() throws Exception {
        try (Fixture f = new Fixture(); Tracker other = new Tracker(f.entity)) {
            GuardedPlayer viewer = f.player(), successor = f.player();
            viewer.setId(42);
            successor.setId(42);
            assertEquals(viewer, successor, "an equal entity id does not make the successor the same viewer");
            var captured = viewer.connection;
            var replacement = successor.connection;
            var present = IslandPendingPairing.present(viewer);

            onPairingThread(() -> commit(f.tracker, present, () -> {
                assertPresentCommit(f.tracker, viewer);
                assertNoCommit(other, viewer); // Same entity, different tracker generation.

                replacement.player = viewer;
                viewer.connection = replacement;
                assertTrue(isPairingCommit(f.tracker, viewer), "the re-entry marker still owns the viewer");
                assertFalse(pairingCommitStillCurrent(f.tracker, viewer), "a new listener is not the captured session");

                viewer.connection = captured;
                successor.connection = captured;
                captured.player = successor;
                assertTrue(isPairingCommit(f.tracker, viewer), "the re-entry marker still names the predecessor");
                assertFalse(pairingCommitStillCurrent(f.tracker, viewer), "the captured listener now names the successor");
                assertNoCommit(f.tracker, successor);
            }));
        }
    }

    @Test
    void refusedNestedCommitLeavesTheOuterScopeIntactAndRemovalCanFollow() throws Exception {
        try (Fixture f = new Fixture(); Tracker other = new Tracker(f.newFrame())) {
            GuardedPlayer viewer = f.player(), departing = f.player();
            var present = IslandPendingPairing.present(viewer);
            var nested = removalOf(viewer);
            var remove = removalOf(departing);

            onPairingThread(() -> {
                commit(f.tracker, present, () -> {
                    assertThrows(IllegalStateException.class, () -> commit(f.tracker, nested,
                            () -> fail("nested removal entered its body")));
                    assertPresentCommit(f.tracker, viewer);
                });
                assertNoCommit(f.tracker, viewer);

                // Respawn reuses the captured listener even though the old viewer detached.
                viewer.connection = remove.listener();
                remove.listener().player = viewer;
                departing.connection = null;
                commit(other, remove, () -> {
                    assertRemovalCommit(other, departing);
                    assertNoCommit(other, viewer);
                    assertNoCommit(f.tracker, departing);
                });
                assertNoCommit(other, departing);
            });
        }
    }

    @Test
    void failingPairingBodyClearsItsScopeBeforePropagatingTheFailure() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer viewer = f.player();
            var present = IslandPendingPairing.present(viewer);
            var failure = new IllegalStateException("pairing body failure");

            // The fixture restores the fatal slot; the disposable thread contains any leaked scope.
            onPairingThread(() -> {
                assertSame(failure, assertThrows(IllegalStateException.class,
                        () -> commit(f.tracker, present, () -> {
                            assertPresentCommit(f.tracker, viewer);
                            throw failure;
                        })));
                assertNoCommit(f.tracker, viewer);
            });
        }
    }

    @Test
    void concurrentDisjointCommitsCanOnlySeeTheirOwnScope() throws Exception {
        try (Fixture f = new Fixture(); Tracker other = new Tracker(f.newFrame())) {
            GuardedPlayer viewer = f.player(), departing = f.player();
            var present = IslandPendingPairing.present(viewer);
            var remove = removalOf(departing);
            var overlap = new CyclicBarrier(2);

            try (PairingWorker pairing = new PairingWorker(() -> overlapCommit(f.tracker, present, overlap, () -> {
                     assertPresentCommit(f.tracker, viewer);
                     assertNoCommit(other, departing);
                 }));
                 PairingWorker removal = new PairingWorker(() -> overlapCommit(other, remove, overlap, () -> {
                     assertRemovalCommit(other, departing);
                     assertNoCommit(f.tracker, viewer);
                 }))) {
                assertAll(pairing::await, removal::await);
            }
        }
    }

    @Test
    void repeatedPresentKeepsItsPositionUnlessTheExactPlayerRebinds() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer rebound = f.player(), unchanged = f.player();
            GuardedPlayer returning = f.player(), later = f.player();
            f.tracker.viewers().add(returning.connection);

            assertTrue(f.tracker.fabrolia$queueIslandPairing(rebound));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(unchanged));
            assertTrue(f.tracker.fabrolia$queueIslandRemoval(returning));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(unchanged));

            rebound.connection = f.listener(rebound);
            assertTrue(f.tracker.fabrolia$queueIslandPairing(rebound));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(later));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(returning),
                    "reversing a same-session removal keeps its original position");
            assertTrue(f.tracker.fabrolia$queueIslandPairing(rebound));

            f.tracker.fabrolia$commitIslandPairings();

            assertViewerOrder(f.tracker.paired, unchanged, returning, rebound, later);
            assertTrue(f.tracker.removed.isEmpty());
            assertEquals(Set.of(unchanged.connection, returning.connection, rebound.connection, later.connection),
                    f.tracker.viewers());
        }
    }

    @Test
    void alternatingDenseAndSmallDrainsPreserveExactViewerOrder() throws Exception {
        try (Fixture f = new Fixture()) {
            var viewers = new ArrayList<ServerPlayer>(200);
            for (int i = 0; i < 200; i++) viewers.add(f.player());
            GuardedPlayer departing = f.player();

            for (int count : new int[]{200, 2, 200, 0, 193}) {
                for (int i = 0; i < count; i++) {
                    assertTrue(f.tracker.fabrolia$queueIslandPairing(viewers.get(i)));
                }
                if (count > 0) {
                    var first = viewers.getFirst();
                    assertTrue(f.tracker.fabrolia$queueIslandRemoval(first));
                    assertTrue(f.tracker.fabrolia$queueIslandPairing(first));
                    f.tracker.viewers().add(departing.connection);
                    assertTrue(f.tracker.fabrolia$queueIslandRemoval(departing));
                }

                f.tracker.fabrolia$commitIslandPairings();

                assertEquals(count, f.tracker.paired.size(), "pairing count for batch of " + count);
                for (int i = 0; i < count; i++) {
                    // Removal and re-staging moved the first obligation to the tail.
                    assertSame(viewers.get((i + 1) % count), f.tracker.paired.get(i),
                            "viewer at position " + i + " for batch of " + count);
                }
                if (count > 0) assertViewerOrder(f.tracker.removed, departing);
                else assertTrue(f.tracker.removed.isEmpty());
                assertTrue(f.tracker.fabrolia$passAbsentAndIdle(departing));
                f.tracker.paired.clear();
                f.tracker.removed.clear();
            }
        }
    }

    @Test
    void absentViewerIsNotIdleWhileDetachedPairingCallbackRuns() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer viewer = f.player(), absent = f.player();
            var callbackReady = new CountDownLatch(1);
            var releaseCallback = new CountDownLatch(1);
            f.tracker.afterPairing = () -> {
                // Cancel real staged work after the original pairing has left the queue.
                assertTrue(f.tracker.fabrolia$queueIslandPairing(absent));
                f.tracker.fabrolia$cancelIslandPairing(absent);
                assertFalse(f.tracker.fabrolia$hasPendingIslandPairings());
                callbackReady.countDown();
                try {
                    assertTrue(releaseCallback.await(5, SECONDS), "idle check did not release the pairing callback");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            };

            assertTrue(f.tracker.fabrolia$passAbsentAndIdle(absent));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(viewer));
            assertFalse(f.tracker.fabrolia$passAbsentAndIdle(absent));
            try (PairingWorker worker = new PairingWorker(f.tracker::fabrolia$commitIslandPairings)) {
                assertAll(() -> {
                    try {
                        assertTrue(callbackReady.await(5, SECONDS), "pairing callback did not reach the idle check");
                        assertFalse(f.tracker.fabrolia$passAbsentAndIdle(absent),
                                "the queue is empty, but the pairing body has not returned");
                    } finally {
                        releaseCallback.countDown();
                    }
                }, worker::await);
            }
            assertViewerOrder(f.tracker.paired, viewer);
            assertTrue(f.tracker.fabrolia$passAbsentAndIdle(absent));
        }
    }

    @Test
    void repeatedBulkRefreshHonorsRemovalStagedByItsPairingCallback() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer viewer = f.player();
            field(ServerLevel.class, "players").set(f.level, List.of(viewer));
            f.tracker.afterPairing = () -> {
                assertTrue(IslandEntityTracking.skipsVmpPairingRefresh(f.tracker),
                        "VMP's pre-add refresh is skipped inside the bulk commit");
                assertTrue(f.tracker.fabrolia$queueIslandRemoval(viewer));
            };

            assertTrue(f.tracker.fabrolia$queueIslandBulkPairingRefresh());
            assertTrue(f.tracker.fabrolia$queueIslandBulkPairingRefresh());
            assertFalse(f.tracker.fabrolia$passAbsentAndIdle(viewer));

            f.tracker.fabrolia$commitIslandPairings();

            assertFalse(IslandEntityTracking.skipsVmpPairingRefresh(f.tracker),
                    "the skip ends with the commit scope");
            assertViewerOrder(f.tracker.paired, viewer);
            assertViewerOrder(f.tracker.removed, viewer);
            assertTrue(f.tracker.viewers().isEmpty(), "the removed viewer must not remain in seenBy");
            assertTrue(f.tracker.fabrolia$passAbsentAndIdle(viewer));
        }
    }

    @Test
    void postPairingRegistrationFollowsTheEntityAfterItsCallbackMovesIt() throws Exception {
        try (Fixture f = new Fixture()) {
            var first = f.player();
            var second = f.player();
            var grid = new RegionGrid(3);
            var source = new IslandRegistry.PIsland(1, 0);
            var destination = new IslandRegistry.PIsland(2, 0);
            var destinationChunk = new ChunkPos(24, 0);
            source.level = destination.level = f.level;
            field(Level.class, "dimension").set(f.level, Level.OVERWORLD);
            field(ServerLevel.class, "chunkSource").set(f.level, TickingChunkMap.chunkSource(f.unsafe));
            var domains = new Long2ObjectOpenHashMap<EpochDomain>();
            long sourceKey = grid.keyFor(f.entity.chunkPosition());
            long destinationKey = grid.keyFor(destinationChunk);
            domains.put(sourceKey, source.domain);
            domains.put(destinationKey, destination.domain);
            var runtime = new RegionizedServer(f.level, grid);
            runtime.asyncActive = true;
            field(RegionizedServer.class, "cellDomainSnapshot").set(runtime, domains);
            runtime.regionizer().regionForGridKey(sourceKey);
            runtime.regionizer().regionForGridKey(destinationKey);
            field(RegionScheduler.class, "active").setBoolean(null, true);

            assertTrue(f.tracker.fabrolia$queueIslandPairing(first));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(second));
            f.tracker.afterPairing = () -> {
                assertEquals(1, f.tracker.publications, "state was refreshed before pairing");
                if (f.tracker.paired.getLast() == second) f.entity.chunk = destinationChunk;
                IslandEntityTracking.registerFromPairing(f.tracker);
            };

            var flush = new FutureTask<Void>(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                worker.unitRuntime = runtime;
                worker.currentDomain = source.domain;
                assertTrue(source.unitClaim.compareAndSet(false, true));
                source.noteClaim("tracking-callback-move");
                try {
                    IslandEntityTracking.registerFromPairing(f.tracker);
                    IslandEntityTracking.flush(runtime, source);
                } finally {
                    source.clearClaim();
                    source.unitClaim.set(false);
                }
                return null;
            });
            var worker = new RegionWorkerThread(flush, "tracking-callback-move");
            worker.setDaemon(true);
            worker.start();
            try {
                flush.get(5, SECONDS);
            } finally {
                worker.interrupt();
                assertTrue(worker.join(Duration.ofSeconds(5)));
            }

            assertViewerOrder(f.tracker.paired, first, second);
            assertFalse(source.pendingEntityUpdates.contains(f.tracker));
            assertTrue(destination.pendingEntityUpdates.contains(f.tracker));
        }
    }

    private static void assertViewerOrder(List<ServerPlayer> actual, ServerPlayer... expected) {
        assertEquals(expected.length, actual.size());
        for (int i = 0; i < expected.length; i++) {
            assertSame(expected[i], actual.get(i), "viewer at callback " + i);
        }
    }

    private static IslandPendingPairing removalOf(ServerPlayer player) {
        return new IslandPendingPairing(player, player.connection, IslandPendingPairing.Intent.REMOVE);
    }

    private static void commit(Tracker tracker, IslandPendingPairing pending, Runnable body) {
        int[] calls = {0};
        synchronized (tracker) {
            IslandEntityTracking.commitPairingInAdmittedBody(tracker, pending, () -> {
                calls[0]++;
                body.run();
            });
        }
        assertEquals(1, calls[0], "the admitted body must run exactly once");
    }

    private static void assertPresentCommit(Tracker tracker, ServerPlayer player) {
        assertTrue(isPairingCommit(tracker, player), "the viewer can re-enter pairing");
        assertTrue(pairingCommitStillCurrent(tracker, player), "the captured listener is current");
        assertFalse(isRemovalCommit(tracker, player), "pairing does not also authorize removal");
        assertTrue(IslandEntityTracking.skipsVmpPairingRefresh(tracker),
                "VMP's pre-add refresh is skipped inside the commit");
    }

    private static void assertRemovalCommit(Tracker tracker, ServerPlayer player) {
        assertTrue(isRemovalCommit(tracker, player), "the captured viewer can re-enter removal");
        assertFalse(isPairingCommit(tracker, player), "removal does not also authorize pairing");
        assertFalse(pairingCommitStillCurrent(tracker, player), "a removal is not a current pairing");
        assertFalse(IslandEntityTracking.skipsVmpPairingRefresh(tracker),
                "a removal commit adds no viewer");
    }

    private static void assertNoCommit(Tracker tracker, ServerPlayer player) {
        assertFalse(isPairingCommit(tracker, player), "unexpected pairing re-entry");
        assertFalse(pairingCommitStillCurrent(tracker, player), "unexpected current pairing");
        assertFalse(isRemovalCommit(tracker, player), "unexpected removal re-entry");
    }

    private static void overlapCommit(Tracker tracker, IslandPendingPairing pending,
                                      CyclicBarrier overlap, Runnable checks) {
        commit(tracker, pending, () -> {
            awaitOverlap(overlap);
            // Keep each scope open until the peer has inspected it, even if a check fails.
            assertAll(checks::run, () -> awaitOverlap(overlap));
        });
        assertNoCommit(tracker, pending.player());
    }

    private static void awaitOverlap(CyclicBarrier overlap) {
        try {
            overlap.await(5, SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        } catch (BrokenBarrierException | TimeoutException failure) {
            throw new AssertionError("both pairing bodies must be active during the checks", failure);
        }
    }

    private static void onPairingThread(Runnable body) throws Exception {
        try (PairingWorker worker = new PairingWorker(body)) {
            worker.await();
        }
    }

    private static final class PairingWorker implements AutoCloseable {
        private final FutureTask<Void> result;
        private final Thread thread;

        PairingWorker(Runnable body) {
            result = new FutureTask<>(body, null);
            thread = Thread.ofPlatform().daemon().start(result);
        }

        void await() throws Exception {
            result.get(5, SECONDS);
        }

        @Override public void close() throws InterruptedException {
            thread.interrupt();
            assertTrue(thread.join(Duration.ofSeconds(5)), "pairing worker did not exit");
        }
    }

    private static final class GuardedFrame extends ItemFrame implements ParallelProcessor.TickGuard {
        EntityTickLease lease;
        ChunkPos chunk;
        private GuardedFrame() { super(null, null); }
        @Override public ChunkPos chunkPosition() { return chunk; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    private static final class GuardedPlayer extends ServerPlayer implements ParallelProcessor.TickGuard {
        EntityTickLease lease;
        private GuardedPlayer() { super(null, null, null, null); }
        @Override public boolean hasDisconnected() { return false; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    /** The transformed bodies only record membership; commit order is the subject. */
    private static final class Tracker extends ChunkMapTrackedEntityMixin implements AutoCloseable {
        final List<ServerPlayer> paired = new ArrayList<>();
        final List<ServerPlayer> removed = new ArrayList<>();
        Runnable afterPairing;
        int publications;
        boolean retired;

        Tracker(Entity entity) throws Exception {
            this.entity = entity;
            PairingTestPublisher.initialize(this);
        }

        @Override public boolean fabrolia$sendIslandChanges() {
            publications++;
            return true;
        }

        @Override public void updatePlayer(ServerPlayer player) {
            paired.add(player);
            viewers().add(player.connection);
            if (afterPairing != null) afterPairing.run();
        }

        @Override public void updatePlayers(List<ServerPlayer> players) {
            for (ServerPlayer player : players) updatePlayer(player);
        }

        @Override public void removePlayer(ServerPlayer player) {
            removed.add(player);
            viewers().remove(player.connection);
        }

        @SuppressWarnings("unchecked")
        Set<ServerGamePacketListenerImpl> viewers() {
            try { return (Set<ServerGamePacketListenerImpl>) field(
                    ChunkMapTrackedEntityMixin.class, "seenBy").get(this); }
            catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        }

        void retire() throws Exception {
            if (retired) return;
            retired = true;
            invoke(ChunkMapTrackedEntityMixin.class.getDeclaredMethod(
                    "fabrolia$broadcastRemoved",
                    com.llamalad7.mixinextras.injector.wrapoperation.Operation.class), this,
                    (com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void>) ignored -> null);
        }

        @Override public void close() throws Exception {
            retire();
        }
    }

    private static final class TickingChunkMap extends ChunkMap {
        private net.minecraft.server.level.DistanceManager distance;

        private TickingChunkMap() { super(null, null, null, null, null, null, null, null, null, null, 0, false); }

        static ServerChunkCache chunkSource(sun.misc.Unsafe unsafe) throws Exception {
            var cache = (ServerChunkCache) unsafe.allocateInstance(ServerChunkCache.class);
            var map = (TickingChunkMap) unsafe.allocateInstance(TickingChunkMap.class);
            map.distance = (TickingDistance) unsafe.allocateInstance(TickingDistance.class);
            field(ServerChunkCache.class, "chunkMap").set(cache, map);
            return cache;
        }

        @Override public net.minecraft.server.level.DistanceManager getDistanceManager() { return distance; }
    }

    private static final class TickingDistance extends DistanceManager {
        private TickingDistance() { super(null, Runnable::run, Runnable::run); }
        @Override public boolean inEntityTickingRange(long key) { return true; }
        @Override protected boolean isChunkToRemove(long key) { throw new AssertionError(); }
        @Override protected ChunkHolder getChunk(long key) { throw new AssertionError(); }
        @Override protected ChunkHolder updateChunkScheduling(long key, int level, ChunkHolder chunk, int oldLevel) {
            throw new AssertionError();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        final Object priorPool = field(RegionScheduler.class, "pool").get(null);
        final Object priorTransitionPool = field(RegionScheduler.class, "transitionPool").get(null);
        final Object priorActive = field(RegionScheduler.class, "active").get(null);
        final Object priorServer = field(RegionScheduler.class, "server").get(null);
        final Object priorFailure = field(RegionScheduler.class, "orphanFatalFailure").get(null);
        final MinecraftServer server = (MinecraftServer) unsafe.allocateInstance(TestDedicatedServer.class);
        final ServerLevel level = (ServerLevel) unsafe.allocateInstance(ServerLevel.class);
        final GuardedFrame entity = newFrame();
        final Tracker tracker;

        Fixture() throws Exception {
            field(MinecraftServer.class, "serverThread").set(server, Thread.currentThread());
            field(MinecraftServer.class, "levels").set(server, Map.of());
            field(ServerLevel.class, "server").set(level, server);
            tracker = new Tracker(entity);
            field(RegionScheduler.class, "pool").set(null, null);
            field(RegionScheduler.class, "transitionPool").set(null, null);
            field(RegionScheduler.class, "active").set(null, false);
            field(RegionScheduler.class, "server").set(null, server);
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
        }

        GuardedFrame newFrame() throws Exception {
            var frame = (GuardedFrame) unsafe.allocateInstance(GuardedFrame.class);
            field(Entity.class, "level").set(frame, level);
            field(Entity.class, "passengers").set(frame, ImmutableList.of());
            frame.lease = new EntityTickLease();
            frame.chunk = new ChunkPos(0, 0);
            return frame;
        }

        GuardedPlayer player() throws Exception {
            GuardedPlayer player = (GuardedPlayer) unsafe.allocateInstance(GuardedPlayer.class);
            field(Entity.class, "level").set(player, level);
            field(Entity.class, "passengers").set(player, ImmutableList.of());
            player.lease = new EntityTickLease();
            player.connection = listener(player);
            return player;
        }

        ServerGamePacketListenerImpl listener(ServerPlayer player) throws Exception {
            var listener = (ServerGamePacketListenerImpl) unsafe.allocateInstance(ServerGamePacketListenerImpl.class);
            listener.player = player;
            return listener;
        }

        @Override public void close() throws Exception {
            try {
                tracker.retire();
            } finally {
                field(RegionScheduler.class, "pool").set(null, priorPool);
                field(RegionScheduler.class, "transitionPool").set(null, priorTransitionPool);
                field(RegionScheduler.class, "active").set(null, priorActive);
                field(RegionScheduler.class, "server").set(null, priorServer);
                field(RegionScheduler.class, "orphanFatalFailure").set(null, priorFailure);
            }
        }
    }
}
