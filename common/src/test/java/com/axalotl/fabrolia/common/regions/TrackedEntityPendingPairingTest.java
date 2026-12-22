package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.server.ChunkMapTrackedEntityMixin;
import com.google.common.collect.ImmutableList;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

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

    /** A dimension round trip keeps the player and its listener; the client dropped every entity. */
    @Test
    void roundTripBeforeTheTailRemovesThenSpawnsOnceOnTheUnchangedListener() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer traveller = f.player(), bystander = f.player();
            var listener = traveller.connection;
            f.tracker.viewers().add(listener);
            f.tracker.viewers().add(bystander.connection);
            for (int trip = 0; trip < 2; trip++) {
                assertTrue(f.tracker.fabrolia$queueIslandRemoval(traveller));
                field(Entity.class, "level").set(traveller, f.otherLevel());
                field(Entity.class, "level").set(traveller, f.level);
                assertTrue(f.tracker.fabrolia$queueIslandPairing(traveller));
                assertTrue(f.tracker.fabrolia$queueIslandPairing(traveller));
            }
            assertTrue(f.tracker.wire.isEmpty(), "staging sends nothing");

            f.tracker.fabrolia$commitIslandPairings();

            assertEquals(List.of(new Sent("remove", listener), new Sent("spawn", listener)), f.tracker.wire);
            assertEquals(Set.of(listener, bystander.connection), f.tracker.viewers());
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings());
            f.tracker.fabrolia$commitIslandPairings();
            assertEquals(2, f.tracker.wire.size(), "a later tail repeats nothing");
        }
    }

    @Test
    void returnWithdrawnOrInvalidByTheTailLeavesOnlyTheRemoval() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leftAgain = f.player(), elsewhere = f.player(), replaced = f.player();
            for (GuardedPlayer viewer : List.of(leftAgain, elsewhere, replaced)) {
                f.tracker.viewers().add(viewer.connection);
                assertTrue(f.tracker.fabrolia$queueIslandRemoval(viewer));
                assertTrue(f.tracker.fabrolia$queueIslandPairing(viewer));
            }
            assertTrue(f.tracker.fabrolia$queueIslandRemoval(leftAgain));
            field(Entity.class, "level").set(elsewhere, f.otherLevel());
            replaced.connection.player = f.player();

            f.tracker.fabrolia$commitIslandPairings();

            assertEquals(List.of(new Sent("remove", elsewhere.connection),
                    new Sent("remove", replaced.connection),
                    new Sent("remove", leftAgain.connection)), f.tracker.wire);
            assertTrue(f.tracker.viewers().isEmpty());
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings());
        }
    }

    @Test
    void bulkRefreshEvaluatesReturnedAndRespawnedViewersBehindTheirRemovals() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer returned = f.player(), old = f.player(), successor = f.player();
            f.tracker.viewers().add(returned.connection);
            f.tracker.viewers().add(old.connection);
            assertTrue(f.tracker.fabrolia$queueIslandRemoval(returned));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(returned));
            assertTrue(f.tracker.fabrolia$queueIslandRemoval(old));
            successor.connection = old.connection;
            successor.connection.player = successor;
            field(ServerLevel.class, "players").set(f.level, List.of(returned, successor));
            assertTrue(f.tracker.fabrolia$queueIslandBulkPairingRefresh());

            f.tracker.fabrolia$commitIslandPairings();

            assertEquals(List.of(new Sent("remove", returned.connection),
                    new Sent("remove", successor.connection),
                    new Sent("spawn", returned.connection),
                    new Sent("spawn", successor.connection)), f.tracker.wire);
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings());
        }
    }

    @Test
    void declinedRemovalKeepsTheReturnBehindItsRetry() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer returned = f.player();
            var sequence = List.of(new Sent("remove", returned.connection),
                    new Sent("spawn", returned.connection));
            f.tracker.viewers().add(returned.connection);
            assertTrue(f.tracker.fabrolia$queueIslandRemoval(returned));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(returned));
            f.tracker.declineRemovals = 1;
            f.tracker.fabrolia$commitIslandPairings();
            assertTrue(f.tracker.wire.isEmpty() && f.tracker.paired.isEmpty());
            assertTrue(f.tracker.fabrolia$hasPendingIslandPairings());
            f.tracker.fabrolia$commitIslandPairings();
            assertEquals(sequence, f.tracker.wire);

            // The same viewer is owed only by the bulk refresh, which found it still paired.
            f.tracker.wire.clear();
            field(ServerLevel.class, "players").set(f.level, List.of(returned));
            assertTrue(f.tracker.fabrolia$queueIslandRemoval(returned));
            assertTrue(f.tracker.fabrolia$queueIslandBulkPairingRefresh());
            f.tracker.declineRemovals = 1;
            f.tracker.fabrolia$commitIslandPairings();
            assertTrue(f.tracker.fabrolia$hasPendingIslandPairings());
            f.tracker.fabrolia$commitIslandPairings();
            assertEquals(sequence, f.tracker.wire);
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings());
        }
    }

    @Test
    void declinedPredecessorRemovalStaysAheadOfItsRespawnSuccessor() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer old = f.player(), successor = f.player(), other = f.player();
            var listener = old.connection;
            f.tracker.viewers().add(listener);
            assertTrue(f.tracker.fabrolia$queueIslandRemoval(old));
            successor.connection = listener;
            listener.player = successor;
            assertTrue(f.tracker.fabrolia$queueIslandPairing(successor));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(other));
            f.tracker.declineRemovals = 1;

            f.tracker.fabrolia$commitIslandPairings();
            f.tracker.fabrolia$commitIslandPairings();

            assertEquals(List.of(new Sent("spawn", other.connection),
                    new Sent("remove", listener), new Sent("spawn", listener)), f.tracker.wire);
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings());
        }
    }

    @Test
    void immediateDepartureCommitRemovesAReturnedViewerWithoutShowingItAgain() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leaving = f.player();
            f.tracker.viewers().add(leaving.connection);
            assertTrue(f.tracker.fabrolia$queueIslandRemoval(leaving));
            assertTrue(f.tracker.fabrolia$queueIslandPairing(leaving));

            f.tracker.fabrolia$commitStagedPairingNow(leaving);
            f.tracker.fabrolia$commitIslandPairings();

            assertEquals(List.of(new Sent("remove", leaving.connection)), f.tracker.wire);
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings());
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
                    "a return behind a same-session removal keeps its original position");
            assertTrue(f.tracker.fabrolia$queueIslandPairing(rebound));

            f.tracker.fabrolia$commitIslandPairings();

            assertViewerOrder(f.tracker.paired, unchanged, returning, rebound, later);
            assertViewerOrder(f.tracker.removed, returning);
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
            boolean firstSeen = false;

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
                if (count == 0) assertTrue(f.tracker.removed.isEmpty());
                else if (firstSeen) assertViewerOrder(f.tracker.removed, viewers.getFirst(), departing);
                else assertViewerOrder(f.tracker.removed, departing);
                firstSeen |= count > 0;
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
        private GuardedFrame() { super(null, null); }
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

    /** One spawn or removal a client receives; listeners compare by identity. */
    private record Sent(String kind, ServerGamePacketListenerImpl client) {}

    /** The transformed bodies only record membership; commit order is the subject. */
    private static final class Tracker extends ChunkMapTrackedEntityMixin implements AutoCloseable {
        final List<ServerPlayer> paired = new ArrayList<>();
        final List<ServerPlayer> removed = new ArrayList<>();
        /** As in vanilla, only a real seenBy change reaches the client. */
        final List<Sent> wire = new ArrayList<>();
        int declineRemovals;
        Runnable afterPairing;
        boolean retired;

        Tracker(Entity entity) throws Exception {
            this.entity = entity;
            invoke(ChunkMapTrackedEntityMixin.class.getDeclaredMethod(
                    "fabrolia$initializeIslandTrackingState", CallbackInfo.class), this,
                    new CallbackInfo("<init>", false));
        }

        @Override public void updatePlayer(ServerPlayer player) {
            paired.add(player);
            if (viewers().add(player.connection)) wire.add(new Sent("spawn", player.connection));
            if (afterPairing != null) afterPairing.run();
        }

        @Override public void updatePlayers(List<ServerPlayer> players) {
            for (ServerPlayer player : players) updatePlayer(player);
        }

        @Override public void removePlayer(ServerPlayer player) {
            if (declineRemovals > 0) {
                declineRemovals--;
                return;
            }
            removed.add(player);
            if (viewers().remove(player.connection)) wire.add(new Sent("remove", player.connection));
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

        ServerLevel otherLevel() throws Exception {
            var other = (ServerLevel) unsafe.allocateInstance(ServerLevel.class);
            field(ServerLevel.class, "server").set(other, server);
            return other;
        }

        GuardedFrame newFrame() throws Exception {
            var frame = (GuardedFrame) unsafe.allocateInstance(GuardedFrame.class);
            field(Entity.class, "level").set(frame, level);
            field(Entity.class, "passengers").set(frame, ImmutableList.of());
            frame.lease = new EntityTickLease();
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
