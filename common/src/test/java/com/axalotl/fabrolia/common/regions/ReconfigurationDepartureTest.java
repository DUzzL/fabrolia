package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.server.ChunkMapTrackedEntityMixin;
import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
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

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A player's departure into the configuration phase ({@code switchToConfig}) is one step on
 * physical Main, as in vanilla: every game packet of the departure, the trackers'
 * {@code remove_entities} included, is issued before {@code StartConfiguration} and the
 * protocol switch. A removal that waits for a later publication reaches the wire after the
 * switch, where the configuration encoder rejects it and the connection closes.
 */
@Isolated
class ReconfigurationDepartureTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /**
     * Invariant: inside the leaving viewer's own reconfiguration body, the transformed
     * {@code removePlayer} runs the vanilla removal at once, ahead of whatever the body issues
     * next ({@code StartConfiguration}), and leaves no staged record of that viewer, even where
     * the removal is otherwise staged for a later publication (here: the tracked entity's
     * arrival is pending). Another viewer is not touched.
     */
    @Test
    void leavingViewersRemovalCommitsAtOnceInsideItsReconfiguration() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leaving = f.player();
            GuardedPlayer other = f.player();
            f.tracker.viewers().add(leaving.connection);
            f.tracker.viewers().add(other.connection);
            List<String> issued = new ArrayList<>();
            f.entity.lease.setArrivalPending(true);
            try {
                ReconfigurationDeparture.run(f.server, leaving.connection, () -> {
                    removeThroughTransformedBody(f.tracker, leaving, issued);
                    issued.add("start_configuration");
                });
            } finally {
                f.entity.lease.setArrivalPending(false);
            }
            assertEquals(List.of("remove_entities", "start_configuration"), issued,
                    "the leaving viewer's removal is issued before StartConfiguration");
            assertEquals(0, f.server.getPendingTasksCount(), "no later publication was scheduled");
            assertFalse(f.tracker.viewers().contains(leaving.connection));
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings(),
                    "nothing of the leaving viewer is left for a later publication");
            assertTrue(f.tracker.viewers().contains(other.connection), "another viewer stays paired");
        }
    }

    /**
     * Invariant: a removal of the leaving viewer staged before its reconfiguration (a dimension
     * change leaves it on the old level's trackers, which the body's removeEntity never visits) is
     * issued before StartConfiguration, not by a later island tail after the protocol switch.
     */
    @Test
    void removalStagedBeforeTheDepartureIsIssuedBeforeStartConfiguration() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leaving = f.player();
            f.tracker.viewers().add(leaving.connection);
            List<String> issued = new ArrayList<>();
            f.tracker.issued = issued;
            f.entity.lease.setArrivalPending(true);
            try {
                assertTrue(IslandEntityTracking.stageRemovalIfOwned(f.tracker, leaving),
                        "before the departure the removal is staged");
            } finally {
                f.entity.lease.setArrivalPending(false);
            }
            assertTrue(issued.isEmpty() && f.tracker.fabrolia$hasPendingIslandPairings());
            ReconfigurationDeparture.run(f.server, leaving.connection,
                    () -> issued.add("start_configuration"), server -> List.of(f.tracker));
            assertEquals(List.of("remove_entities", "start_configuration"), issued,
                    "the staged removal is issued ahead of StartConfiguration");
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings(), "nothing is left for a later tail");
            assertFalse(f.tracker.viewers().contains(leaving.connection));
        }
    }

    /** A staged, never shown add of the leaving viewer is dropped: no spawn, so no removal either. */
    @Test
    void addStagedBeforeTheDepartureIsDropped() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leaving = f.player();
            List<String> issued = new ArrayList<>();
            f.tracker.issued = issued;
            assertTrue(f.tracker.fabrolia$queueIslandPairing(leaving));
            ReconfigurationDeparture.run(f.server, leaving.connection,
                    () -> issued.add("start_configuration"), server -> List.of(f.tracker));
            assertEquals(List.of("start_configuration"), issued);
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings());
            assertFalse(f.tracker.viewers().contains(leaving.connection), "the add never commits");
        }
    }

    /**
     * Invariant: a departure behind a Nether teleport runs only after one completed listener tick
     * (that tick owes the teleport's health/experience resend, which must precede
     * StartConfiguration), at the post-tick boundary rather than inside any body, and an exit of
     * the same listener accepted after it stays behind it.
     */
    @Test
    void parkedDepartureWaitsForOneCompletedListenerTickAndKeepsLaterExitsBehindIt() throws Exception {
        try (Fixture f = new Fixture()) {
            TestListener listener = (TestListener) f.player().connection;
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.park(f.server, listener, () -> ran.add("departure"));
            assertTrue(ReconfigurationDeparture.parkBehind(listener, () -> ran.add("disconnect")));
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertTrue(ran.isEmpty(), "no listener tick completed since the park");
            listener.ticks++;
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertEquals(List.of("departure", "disconnect"), ran, "acceptance order");
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertEquals(2, ran.size(), "run once");
            assertFalse(ReconfigurationDeparture.parkBehind(listener, () -> ran.add("late")), "nothing left parked");
            assertEquals(0, runPendingMainTasks(f.server), "nothing queued as a pumpable task");
        }
    }

    /**
     * Invariant: a departure that is not deferred (the reservation is already terminal) but comes
     * between the transfer's tail and the owed listener tick parks too; once that tick completed, a
     * departure runs at once.
     */
    @Test
    void departureBetweenTheNetherTailAndTheOwedTickParks() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leaving = f.player();
            TestListener listener = (TestListener) leaving.connection;
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.noteTickOwed(listener);
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("first"), server -> List.of());
            assertTrue(ran.isEmpty(), "the owed tick has not run");
            listener.ticks++;
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertEquals(List.of("first"), ran);
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("second"), server -> List.of());
            assertEquals(List.of("first", "second"), ran, "after the owed tick a departure runs at once");
        }
    }

    /** A disconnect of a listener with a parked departure runs that departure first. */
    @Test
    void disconnectRunsAParkedDepartureFirstAndAClosedConnectionDoesNotPark() throws Exception {
        try (Fixture f = new Fixture()) {
            TestListener listener = (TestListener) f.player().connection;
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.park(f.server, listener, () -> ran.add("departure"));
            ReconfigurationDeparture.disconnect(listener, () -> ran.add("disconnect"));
            assertEquals(List.of("departure", "disconnect"), ran);
            assertFalse(ReconfigurationDeparture.parkBehind(listener, () -> {}));
            listener.connected = false;
            ReconfigurationDeparture.park(f.server, listener, () -> ran.add("closed"));
            assertEquals(List.of("departure", "disconnect", "closed"), ran, "no tick comes for a closed connection");
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("after disconnect"), server -> List.of());
            assertEquals(3, ran.size(), "a request after the accepted disconnect does not run");
        }
    }

    /**
     * Review R6 (gap 1): a departure parked for its owed tick is released at the boundary once the
     * channel closed, without any tick and without a disconnect call.
     */
    @Test
    void owedTickParkIsReleasedWhenTheChannelCloses() throws Exception {
        try (Fixture f = new Fixture()) {
            TestListener listener = (TestListener) f.player().connection;
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.noteTickOwed(listener);
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("departure"), server -> List.of());
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertTrue(ran.isEmpty(), "still owed and open");
            listener.connected = false;
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertEquals(List.of("departure"), ran);
        }
    }

    /**
     * Review finding 1: an owed listener tick never comes for a closed connection. The departure
     * runs once, now, instead of parking itself again from its own re-entry.
     */
    @Test
    void closedConnectionWithAnOwedTickRunsTheDepartureOnce() throws Exception {
        try (Fixture f = new Fixture()) {
            TestListener listener = (TestListener) f.player().connection;
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.noteTickOwed(listener);
            listener.connected = false;
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("departure"), server -> List.of());
            assertEquals(List.of("departure"), ran);
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertEquals(List.of("departure"), ran, "nothing left parked");
        }
    }

    /**
     * Review finding 2: a respawn (or the End exit) keeps the listener and replaces the player.
     * A removal staged for the predecessor still names this listener's client and is issued
     * before StartConfiguration through the transformed removal, not restaged for a later tail.
     */
    @Test
    void removalStagedForTheRespawnPredecessorIsIssuedBeforeStartConfiguration() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer predecessor = f.player();
            ServerGamePacketListenerImpl listener = predecessor.connection;
            f.tracker.viewers().add(listener);
            List<String> issued = new ArrayList<>();
            f.tracker.issued = issued;
            f.tracker.transformedRemoval = true;
            f.entity.lease.setArrivalPending(true);
            try {
                assertTrue(IslandEntityTracking.stageRemovalIfOwned(f.tracker, predecessor));
                GuardedPlayer respawned = f.player();
                respawned.connection = listener;
                listener.player = respawned;
                ReconfigurationDeparture.run(f.server, listener,
                        () -> issued.add("start_configuration"), server -> List.of(f.tracker));
            } finally {
                f.entity.lease.setArrivalPending(false);
            }
            assertEquals(List.of("remove_entities", "start_configuration"), issued,
                    "the predecessor's staged removal reaches this client before StartConfiguration");
            assertFalse(f.tracker.fabrolia$hasPendingIslandPairings(), "nothing is left for a later tail");
            assertFalse(f.tracker.viewers().contains(listener));
        }
    }

    /**
     * Review finding 3a: between the early and the late half of the player's island turn
     * (a routed command on Main), the departure waits until the late half closed, like a
     * retained disconnect; vanilla never interleaves a command with one player's tick.
     */
    @Test
    void departureBetweenTheHalvesOfTheTurnWaitsForTheLateHalf() throws Exception {
        try (Fixture f = new Fixture()) {
            TestListener listener = (TestListener) f.player().connection;
            AsyncIslandPlayerTicks.PlayerState state = f.a5(listener);
            state.pendingRealLate = f.pendingLate();
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("departure"), server -> List.of());
            assertTrue(ran.isEmpty(), "no departure between the halves");
            listener.ticks++;
            listener.connected = false;
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertTrue(ran.isEmpty(), "neither a tick count nor a closed channel closes the late half");
            synchronized (state) { state.pendingRealLate = null; }
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertEquals(List.of("departure"), ran);
        }
    }

    /**
     * Review finding 3b: a physical disconnect retained behind the late half was accepted first;
     * vanilla's player is gone, so a later reconfiguration request neither overtakes it nor runs.
     */
    @Test
    void reconfigurationAfterARetainedDisconnectDoesNotRun() throws Exception {
        try (Fixture f = new Fixture()) {
            TestListener listener = (TestListener) f.player().connection;
            AsyncIslandPlayerTicks.PlayerState state = f.a5(listener);
            state.pendingRealLate = f.pendingLate();
            state.mainDisconnectPending = true;
            field(AsyncIslandPlayerTicks.PlayerState.class, "deferredPhysicalDisconnect").set(state,
                    f.unsafe.allocateInstance(Class.forName(
                            AsyncIslandPlayerTicks.class.getName() + "$DeferredPhysicalDisconnect")));
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("departure"), server -> List.of());
            synchronized (state) { state.pendingRealLate = null; }
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertTrue(ran.isEmpty(), "the departure of a disconnected listener does not run");
        }
    }

    /** Review finding 4a: a second request while the first departure is parked does not run it twice. */
    @Test
    void secondRequestWhileTheDepartureIsParkedRunsItOnce() throws Exception {
        try (Fixture f = new Fixture()) {
            TestListener listener = (TestListener) f.player().connection;
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.noteTickOwed(listener);
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("first"), server -> List.of());
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("second"), server -> List.of());
            listener.ticks++;
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertEquals(List.of("first"), ran, "a listener that is already leaving leaves once");
        }
    }

    /**
     * Review finding 4b: two requests for one player in the Nether window (two commands, or
     * Fabric API and a command) leave once and do not stop the server.
     */
    @Test
    void secondRequestInTheNetherWindowRunsOnceWithoutFailing() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer player = f.player();
            TestListener listener = (TestListener) player.connection;
            NetherPortalPlayerAccess.Reservation reservation = f.netherWindow(player);
            List<String> ran = new ArrayList<>();
            try {
                ReconfigurationDeparture.run(f.server, listener, () -> ran.add("first"), server -> List.of());
                ReconfigurationDeparture.run(f.server, listener, () -> ran.add("second"), server -> List.of());
                assertTrue(ran.isEmpty(), "both wait for the metadata tail");
                f.deliver(reservation);
                assertEquals(List.of("first"), ran);
            } finally {
                f.closeNetherWindow(reservation, listener);
            }
        }
    }

    /**
     * Review finding 5: a disconnect accepted in the Nether window before a reconfiguration
     * request; vanilla's player is gone when the request comes, so only the disconnect runs.
     */
    @Test
    void reconfigurationAfterADeferredNetherDisconnectDoesNotRun() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer player = f.player();
            TestListener listener = (TestListener) player.connection;
            NetherPortalPlayerAccess.Reservation reservation = f.netherWindow(player);
            List<String> ran = new ArrayList<>();
            try {
                synchronized (reservation) {
                    assertTrue(reservation.acceptListenerExit(listener, () -> ran.add("disconnect"), false));
                }
                ReconfigurationDeparture.run(f.server, listener, () -> ran.add("reconfiguration"),
                        server -> List.of());
                f.deliver(reservation);
                assertEquals(List.of("disconnect"), ran);
            } finally {
                f.closeNetherWindow(reservation, listener);
            }
        }
    }

    /**
     * Second review, point A: a mod callback in an island-replayed play packet or in the
     * player's island tick may call switchToConfig on a region worker, which vanilla allows on
     * its server thread. The departure is handed to Main and runs at the next post-tick boundary.
     */
    @Test
    void reconfigurationFromARegionWorkerRunsOnMainAtThePostTickBoundary() throws Exception {
        try (Fixture f = new Fixture()) {
            TestListener listener = (TestListener) f.player().connection;
            List<String> ran = new ArrayList<>();
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            Thread worker = new RegionWorkerThread(() -> {
                try {
                    ReconfigurationDeparture.run(f.server, listener,
                            () -> ran.add("departure on " + Thread.currentThread().getName()),
                            server -> List.of());
                } catch (Throwable failure) {
                    thrown.set(failure);
                }
            }, "fabrolia-test-region-worker");
            worker.start();
            worker.join();
            assertNull(thrown.get(), "a region worker's request does not stop the server");
            assertTrue(ran.isEmpty(), "not on the region worker");
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertEquals(List.of("departure on " + Thread.currentThread().getName()), ran);
        }
    }

    /**
     * A disconnect of a listener whose departure waits for the late half waits behind it: neither
     * runs between the halves, and the departure accepted first runs first.
     */
    @Test
    void disconnectWaitsBehindADepartureParkedForTheLateHalf() throws Exception {
        try (Fixture f = new Fixture()) {
            TestListener listener = (TestListener) f.player().connection;
            AsyncIslandPlayerTicks.PlayerState state = f.a5(listener);
            state.pendingRealLate = f.pendingLate();
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("departure"), server -> List.of());
            listener.connected = false;
            ReconfigurationDeparture.disconnect(listener, () -> ran.add("disconnect"));
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertTrue(ran.isEmpty(), "nothing leaves between the halves");
            synchronized (state) { state.pendingRealLate = null; }
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertEquals(List.of("departure", "disconnect"), ran);
        }
    }

    /** A departure handed over by a region worker that meets an open late half waits for it, with what came after. */
    @Test
    void releasedDepartureThatMustWaitAgainKeepsLaterExitsBehindIt() throws Exception {
        try (Fixture f = new Fixture()) {
            TestListener listener = (TestListener) f.player().connection;
            AsyncIslandPlayerTicks.PlayerState state = f.a5(listener);
            List<String> ran = new ArrayList<>();
            Thread worker = new RegionWorkerThread(() -> ReconfigurationDeparture.run(f.server, listener,
                    () -> ran.add("departure"), server -> List.of()), "fabrolia-test-region-worker");
            worker.start();
            worker.join();
            assertTrue(ReconfigurationDeparture.parkBehind(listener, () -> ran.add("disconnect")));
            state.pendingRealLate = f.pendingLate();
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertTrue(ran.isEmpty(), "on Main the departure meets the open late half");
            synchronized (state) { state.pendingRealLate = null; }
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertEquals(List.of("departure", "disconnect"), ran);
        }
    }

    /** Review finding 6: a server stop leaves nothing parked or owed behind. */
    @Test
    void serverStopForgetsParkedDepartures() throws Exception {
        try (Fixture f = new Fixture()) {
            TestListener listener = (TestListener) f.player().connection;
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.noteTickOwed(listener);
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("departure"), server -> List.of());
            ReconfigurationDeparture.forgetAtServerStop(f.server);
            assertFalse(ReconfigurationDeparture.parkBehind(listener, () -> {}), "nothing parked");
            listener.ticks++;
            ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
            assertTrue(ran.isEmpty());
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("fresh"), server -> List.of());
            assertEquals(List.of("fresh"), ran, "nothing owed and no stale request is left");
        }
    }

    /**
     * Review R1: a departure handed to Main ({@code Wait.MAIN}) or waiting for a late half, of a
     * listener that also owes a Nether tick, meets its disconnect while the channel still reports
     * open (the shutdown disconnect closes without waiting; Carpet's kill calls onDisconnect
     * directly). No listener tick follows an accepted disconnect, so the departure must not wait
     * for one, and the disconnect behind it must run.
     */
    @Test
    void disconnectEndsTheOwedTickOfAHandedOverDeparture() throws Exception {
        try (Fixture f = new Fixture()) {
            TestListener listener = (TestListener) f.player().connection;
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.noteTickOwed(listener);
            Thread worker = new RegionWorkerThread(() -> ReconfigurationDeparture.run(f.server, listener,
                    () -> ran.add("departure"), server -> List.of()), "fabrolia-test-region-worker");
            worker.start();
            worker.join();
            ReconfigurationDeparture.disconnect(listener, () -> ran.add("disconnect"));
            assertEquals(List.of("departure", "disconnect"), ran);
            assertFalse(ReconfigurationDeparture.parkBehind(listener, () -> {}), "nothing left parked");
        }
    }

    /**
     * Review R1 and seam finding 2: at the server stop no post-tick boundary comes, and Main's
     * pending tasks (a late half handed to Main's ingress) are not run. Before the players are
     * removed, every parked chain runs or is resolved deliberately: an owed tick or a Main handoff
     * no longer waits; a departure still between the halves of its turn is dropped (its late half
     * cannot close any more), and every disconnect runs, including one already queued behind such a
     * departure whose channel will not call onDisconnect again. Requests during the stop do not wait.
     */
    @Test
    void serverStopRunsOrResolvesEveryParkedChain() throws Exception {
        try (Fixture f = new Fixture()) {
            List<String> ran = new ArrayList<>();
            TestListener owed = (TestListener) f.player().connection;
            ReconfigurationDeparture.noteTickOwed(owed);
            ReconfigurationDeparture.run(f.server, owed, () -> ran.add("owed departure"), server -> List.of());
            TestListener between = (TestListener) f.player().connection;
            f.a5(between).pendingRealLate = f.pendingLate();
            ReconfigurationDeparture.run(f.server, between, () -> ran.add("between departure"), server -> List.of());
            TestListener closed = (TestListener) f.player().connection;
            f.a5(closed).pendingRealLate = f.pendingLate();
            ReconfigurationDeparture.run(f.server, closed, () -> ran.add("closed departure"), server -> List.of());
            closed.connected = false;
            ReconfigurationDeparture.disconnect(closed, () -> ran.add("closed disconnect"));
            assertTrue(ran.isEmpty(), "all three wait before the stop");

            invoke(ReconfigurationDeparture.class.getDeclaredMethod("settleAtServerStop", MinecraftServer.class),
                    null, f.server);
            assertEquals(List.of("owed departure", "closed disconnect"), ran);
            ReconfigurationDeparture.disconnect(between, () -> ran.add("between disconnect"));
            assertEquals(List.of("owed departure", "closed disconnect", "between disconnect"), ran,
                    "the shutdown disconnect finds nothing parked");
            TestListener late = (TestListener) f.player().connection;
            ReconfigurationDeparture.noteTickOwed(late);
            ReconfigurationDeparture.run(f.server, late, () -> ran.add("request during the stop"), server -> List.of());
            assertEquals(4, ran.size(), "a request during the stop does not wait for a tick");
            for (TestListener listener : List.of(owed, between, closed, late)) {
                assertFalse(ReconfigurationDeparture.parkBehind(listener, () -> {}), "nothing left parked");
            }
        }
    }

    /**
     * Round-4 review F1 / F3: the stop settling, with a player inside its island turn, runs none
     * of the unrelated work in the server queue. There the region runtime is already stopped: a
     * queued task that needs it (a command or a mod's island-API task, here {@code executeAt},
     * which finds no live flat owner) fail-stops and aborts the settling; a task that re-queues
     * itself spins while {@code blockingCount} is raised. Vanilla's stop leaves both to its own
     * later pump. Only A5's own work of the unsettled players is settled; the parked chains run.
     */
    @Test
    void stopSettlingRunsNoUnrelatedQueuedTask() throws Exception {
        try (Fixture f = new Fixture()) {
            List<String> ran = new ArrayList<>();
            TestListener owed = (TestListener) f.player().connection;
            ReconfigurationDeparture.noteTickOwed(owed);
            ReconfigurationDeparture.run(f.server, owed, () -> ran.add("owed departure"), server -> List.of());
            TestListener between = (TestListener) f.player().connection;
            f.a5(between).pendingRealLate = f.pendingLate();
            ReconfigurationDeparture.run(f.server, between, () -> ran.add("between departure"), server -> List.of());
            java.util.Queue<Runnable> queue = serverQueue(f.server);
            java.util.concurrent.atomic.AtomicInteger spins = new java.util.concurrent.atomic.AtomicInteger();
            Runnable[] requeue = new Runnable[1];
            requeue[0] = () -> {
                spins.incrementAndGet();
                queue.add(new net.minecraft.server.TickTask(0, requeue[0]));
            };
            queue.add(new net.minecraft.server.TickTask(0, requeue[0]));
            queue.add(new net.minecraft.server.TickTask(0, () -> {
                ran.add("island-API task");
                RegionScheduler.executeAt(f.level, new net.minecraft.world.level.ChunkPos(0, 0),
                        () -> ran.add("island-API body"));
            }));

            ReconfigurationDeparture.settleAtServerStop(f.server);

            Throwable fatal = RegionScheduler.workerFailureOrNull();
            org.junit.jupiter.api.Assertions.assertAll(
                    () -> assertEquals(0, spins.get(), "a self-requeueing task does not spin at the stop"),
                    () -> assertFalse(ran.contains("island-API task"),
                            "a task needing the stopped runtime does not run"),
                    () -> assertNull(fatal, "no fail-stop at the stop"),
                    () -> assertEquals(List.of("owed departure"), ran,
                            "the owed chain runs; the late half of the fake turn cannot close, so its departure drops"),
                    () -> assertEquals(2, queue.size(), "both tasks stay for vanilla's own stop"));
        }
    }

    @SuppressWarnings("unchecked")
    private static java.util.Queue<Runnable> serverQueue(MinecraftServer server) throws Exception {
        return (java.util.Queue<Runnable>) field(net.minecraft.util.thread.BlockableEventLoop.class,
                "pendingRunnables").get(server);
    }

    /**
     * Review R2 / seam finding 1: a region worker's request and Main's disconnect of the same
     * listener race. Whichever is accepted first runs first; the departure never runs after the
     * disconnect. The window (between admission and the Main handoff) has no hook, so this is a
     * bounded stress test: probabilistic, it may pass on a racy build.
     */
    @Test
    void workerRequestRacingADisconnectNeverRunsAfterIt() throws Exception {
        try (Fixture f = new Fixture()) {
            int afterDisconnect = 0;
            for (int round = 0; round < 4000 && afterDisconnect == 0; round++) {
                TestListener listener = (TestListener) f.player().connection;
                List<String> ran = java.util.Collections.synchronizedList(new ArrayList<>());
                java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
                Thread worker = new RegionWorkerThread(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException interrupted) {
                        throw new AssertionError(interrupted);
                    }
                    ReconfigurationDeparture.run(f.server, listener, () -> ran.add("departure"), server -> List.of());
                }, "fabrolia-test-region-worker");
                worker.start();
                go.countDown();
                for (int spin = round % 64; spin > 0; spin--) Thread.onSpinWait();
                ReconfigurationDeparture.disconnect(listener, () -> ran.add("disconnect"));
                worker.join();
                ReconfigurationDeparture.releaseParkedAtPostTickBoundary(f.server);
                if (ran.equals(List.of("disconnect", "departure"))) afterDisconnect++;
                else assertTrue(ran.equals(List.of("departure", "disconnect")) || ran.equals(List.of("disconnect")),
                        "unexpected order " + ran);
            }
            assertEquals(0, afterDisconnect, "a departure ran after its listener's disconnect");
        }
    }

    /**
     * Review R3: a Carpet fake player ticks through {@code doTick} only; its listener's
     * {@code tickPlayer} (where the tick count advances) never runs, and its embedded channel stays
     * open. After a Nether transfer it owes no listener tick, so a departure runs at once instead of
     * waiting forever.
     */
    @Test
    void carpetFakeOwesNoListenerTickAfterANetherTransfer() throws Exception {
        try (Fixture f = new Fixture()) {
            ServerPlayer fake = f.fake();
            TestListener listener = (TestListener) fake.connection;
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.noteTickOwed(listener);
            ReconfigurationDeparture.run(f.server, listener, () -> ran.add("departure"), server -> List.of());
            assertEquals(List.of("departure"), ran);
            assertFalse(ReconfigurationDeparture.parkBehind(listener, () -> {}), "nothing parked");
        }
    }

    /**
     * Review R4: a mod hook inside the first player's removal (Fabric's ENTITY_UNLOAD fires inside
     * {@code PlayerList.remove}) may reconfigure another player; vanilla runs it there. It runs
     * nested, under the same fence; the first player's removal scope is restored after it. The
     * same player asked again from inside its own departure is dropped (it is already leaving).
     */
    @Test
    void reconfigurationNestedInAnotherPlayersDepartureRuns() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer first = f.player();
            GuardedPlayer second = f.player();
            List<String> ran = new ArrayList<>();
            ReconfigurationDeparture.run(f.server, first.connection, () -> {
                ran.add("first");
                ReconfigurationDeparture.run(f.server, second.connection, () -> {
                    ran.add("second");
                    assertTrue(ReconfigurationDeparture.commitsRemovalNow(second));
                    assertTrue(ReconfigurationDeparture.commitsRemovalNow(first), "both are leaving");
                }, server -> List.of());
                ReconfigurationDeparture.run(f.server, first.connection, () -> ran.add("first again"),
                        server -> List.of());
                assertTrue(ReconfigurationDeparture.commitsRemovalNow(first), "the first scope is restored");
                assertFalse(ReconfigurationDeparture.commitsRemovalNow(second), "the nested scope ended");
            }, server -> List.of());
            assertEquals(List.of("first", "second"), ran);
            assertFalse(ReconfigurationDeparture.commitsRemovalNow(first));
        }
    }

    /**
     * Review R5: {@code disconnectNonBlocking} posts the close and returns; a packet sent right after
     * it (from the shutdown {@code onDisconnect}) must stay behind the close, as in vanilla's Netty
     * FIFO. Unit tests run without mixins, so this pins the seam: the non-blocking close takes its
     * place in the outbox ({@code offerChannelOperation}); the blocking close keeps publishing first.
     */
    @Test
    void nonBlockingCloseTakesItsPlaceInTheOutbox() throws Exception {
        String connection = source("mixin/network/ConnectionIslandPlayerMixin.java");
        int wrap = connection.indexOf("@WrapOperation(method = \"disconnectNonBlocking(Lnet/minecraft/network/DisconnectionDetails;)V\"");
        int close = connection.indexOf("target = \"Lio/netty/channel/Channel;close()Lio/netty/channel/ChannelFuture;\"", wrap);
        int offered = connection.indexOf("fabrolia$outbox.offerChannelOperation(", close);
        assertTrue(wrap > 0 && close > wrap && offered > close, "the non-blocking close goes through the outbox FIFO");
        int published = connection.indexOf("private void fabrolia$publishBeforeClose(");
        String inject = connection.substring(connection.lastIndexOf("@Inject(", published), published);
        assertTrue(inject.contains("\"disconnect(Lnet/minecraft/network/DisconnectionDetails;)V\"")
                        && !inject.contains("disconnectNonBlocking"),
                "only the blocking close publishes before it");
    }

    /** Control: outside the leaving viewer's reconfiguration the same removal is staged. */
    @Test
    void outsideItsReconfigurationTheSameRemovalIsStaged() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer viewer = f.player();
            f.tracker.viewers().add(viewer.connection);
            f.entity.lease.setArrivalPending(true);
            try {
                assertTrue(IslandEntityTracking.stageRemovalIfOwned(f.tracker, viewer),
                        "a pending arrival stages the removal");
                assertTrue(f.tracker.fabrolia$hasPendingIslandPairings());
                assertTrue(f.server.getPendingTasksCount() > 0, "its publication waits on Main");
                f.tracker.fabrolia$cancelIslandPairing(viewer);
                // Another player's reconfiguration does not change this viewer's removal.
                GuardedPlayer leaving = f.player();
                ReconfigurationDeparture.run(f.server, leaving.connection, () -> assertTrue(
                        IslandEntityTracking.stageRemovalIfOwned(f.tracker, viewer)));
            } finally {
                f.entity.lease.setArrivalPending(false);
            }
        }
    }

    @Test
    void scopeHoldsOnlyForTheLeavingViewerAndOnlyDuringItsBody() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leaving = f.player();
            GuardedPlayer other = f.player();
            AtomicBoolean ran = new AtomicBoolean();
            ReconfigurationDeparture.run(f.server, leaving.connection, () -> {
                assertTrue(ReconfigurationDeparture.commitsRemovalNow(leaving));
                assertFalse(ReconfigurationDeparture.commitsRemovalNow(other));
                assertFalse(ReconfigurationDeparture.commitsRemovalNow(null));
                ran.set(true);
            });
            assertTrue(ran.get());
            assertFalse(ReconfigurationDeparture.commitsRemovalNow(leaving), "the scope ends with the body");

            RuntimeException thrown = new IllegalStateException("body failed");
            Throwable seen = assertThrows(Throwable.class,
                    () -> ReconfigurationDeparture.run(f.server, leaving.connection, () -> { throw thrown; }));
            assertSame(thrown, seen, "the body's own failure propagates");
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
            assertFalse(ReconfigurationDeparture.commitsRemovalNow(leaving), "a failed body ends the scope too");
        }
    }

    /** Off physical Main (and off a region worker) a request fails loud; nested ones see the R4 test. */
    @Test
    void offMainReconfigurationFailsLoudWithoutRunningTheBody() throws Exception {
        try (Fixture f = new Fixture()) {
            GuardedPlayer leaving = f.player();
            AtomicBoolean ran = new AtomicBoolean();
            field(MinecraftServer.class, "serverThread").set(f.server, new Thread(() -> { }));
            assertThrows(IllegalStateException.class,
                    () -> ReconfigurationDeparture.run(f.server, leaving.connection, () -> ran.set(true)));
            assertFalse(ran.get(), "off physical Main the body does not run");
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
        }
    }

    /**
     * The unit tests take no fence, so they cannot tell a fenced late-half check from an unfenced
     * one: pin that the departure asks for the late half only after its fence, that the boundary
     * re-enters a late-half park instead of sampling the flag, and that a disconnect always runs the
     * chain (a departure parked again keeps it behind).
     */
    @Test
    void lateHalfIsAskedUnderTheDeparturesFence() throws Exception {
        String departure = source("regions/ReconfigurationDeparture.java");
        int depart = departure.indexOf("private static void depart(");
        int fence = departure.indexOf("tookFence = IslandCommands.quiesceAllExcept(null);", depart);
        int asked = departure.indexOf("betweenHalves = AsyncIslandPlayerTicks.lateHalfPending(listener);", depart);
        int body = departure.indexOf("if (failure == null && !betweenHalves) failure = runBody(", depart);
        int released = departure.indexOf("if (tookFence) failure = IslandCommands.releaseAllExcept(failure);", depart);
        int parked = departure.indexOf("} else if (betweenHalves) {\n            enqueue(server, listener, again, Wait.LATE_HALF);", depart);
        assertTrue(depart > 0 && fence > depart && asked > fence && body > asked && released > body && parked > released,
                "fence, then the late-half question, then the body or a park after the fence is released");
        String departBody = departure.substring(depart, departure.indexOf("    private static Throwable runBody(", depart));
        assertEquals(1, departBody.split("AsyncIslandPlayerTicks.lateHalfPending\\(", -1).length - 1,
                "a departure asks for the late half in one place only, under the fence");
        int stopCheck = departure.indexOf("AsyncIslandPlayerTicks.lateHalfPending(",
                departure.indexOf("public static void settleAtServerStop("));
        assertEquals(2, departure.split("AsyncIslandPlayerTicks.lateHalfPending\\(", -1).length - 1,
                "elsewhere only the stop's report of a turn that never closed asks");
        assertTrue(stopCheck > 0, "the stop's report asks after the settling");
        int releasedCheck = departure.indexOf("private static boolean released(");
        assertTrue(departure.indexOf("case LATE_HALF, MAIN -> true;", releasedCheck) > releasedCheck,
                "the boundary re-enters a late-half park and asks again under its own fence");
        int disconnect = departure.indexOf("public static void disconnect(");
        int end = departure.indexOf("private static void runParked(", disconnect);
        String disconnectBody = departure.substring(disconnect, end);
        assertTrue(disconnectBody.contains("runParked(listener, parked);")
                        && !disconnectBody.contains("released("),
                "a disconnect runs the chain; the departure re-checks and keeps the disconnect behind it");
    }

    /** The mixins are not applied in unit tests: pin that both seams are installed. */
    @Test
    void switchToConfigAndTheProtocolSwitchUseTheOrderedSeams() throws Exception {
        String listener = source("mixin/server/ServerGamePacketListenerIslandMixin.java");
        int wrap = listener.indexOf("@WrapMethod(method = \"switchToConfig()V\", require = 1, allow = 1)");
        assertTrue(wrap >= 0, "switchToConfig is wrapped as a whole");
        assertTrue(listener.indexOf("ReconfigurationDeparture.run(", wrap) > wrap,
                "the wrapper runs the vanilla body inside the departure scope");

        String connection = source("mixin/network/ConnectionIslandPlayerMixin.java");
        int sw = connection.indexOf("@WrapOperation(method = {\"setupInboundProtocol\", \"setupOutboundProtocol\"}");
        assertTrue(sw >= 0, "the protocol-switch write is wrapped in both setup methods");
        int body = connection.indexOf("fabrolia$orderedProtocolSwitch", sw);
        assertTrue(body > sw && connection.indexOf("offerChannelOperation", body) > body,
                "off the loop the switch task enters the outbox FIFO");
        assertFalse(connection.contains("fabrolia$publishBeforeProtocolSwitch"),
                "no drain posted ahead of an asynchronous switch");

        String departure = source("regions/ReconfigurationDeparture.java");
        int defer = departure.indexOf("NetherPortalPlayerAccess.deferReconfiguration(listener, again)");
        int fence = departure.indexOf("IslandCommands.quiesceAllExcept(null)");
        assertTrue(defer > 0 && defer < fence,
                "a player in an entered Nether transfer is deferred before anything is taken or written");

        assertTrue(source("regions/RegionScheduler.java").contains("ReconfigurationDeparture.releaseParkedAtPostTickBoundary(mcServer)"),
                "parked departures are released at the post-tick boundary");
        int disconnect = listener.indexOf("fabrolia$scopePhysicalMainDisconnect");
        int behind = listener.indexOf("ReconfigurationDeparture.disconnect(listener,", disconnect);
        assertTrue(disconnect > 0 && behind > disconnect
                        && behind < listener.indexOf("runPhysicalMainDisconnect(", disconnect),
                "the disconnect body enters behind a parked departure");
        int published = listener.indexOf("method = \"tickPlayer()Z\"");
        assertTrue(published > 0 && listener.indexOf("opcode = org.objectweb.asm.Opcodes.PUTFIELD", published) > published
                        && listener.contains("private volatile int fabrolia$publishedTickCount;")
                        && listener.contains("return this.fabrolia$publishedTickCount;"),
                "the tick count is read from a volatile copy written after vanilla's increment");
        assertTrue(source("mixin/server/MinecraftServerMixin.java")
                        .contains("ReconfigurationDeparture.forgetAtServerStop("),
                "the stop wrapper forgets the reconfiguration bookkeeping");
        String playerList = source("mixin/server/PlayerListMixin.java");
        int settle = playerList.indexOf("method = \"removeAllForShutdown\"");
        assertTrue(settle > 0 && playerList.indexOf("At(\"HEAD\")", settle) > settle
                        && playerList.indexOf("ReconfigurationDeparture.settleAtServerStop(this.server)", settle) > settle,
                "every parked chain is settled before the players are removed at the stop");
        String nether = source("regions/NetherPortalPlayerAccess.java");
        assertTrue(nether.contains("ReconfigurationDeparture.parkBehind(disconnect.listener, disconnect.body)"),
                "the reservation delivers a later exit behind a parked departure");
        assertTrue(nether.indexOf("ReconfigurationDeparture.noteTickOwed(token.listener)") > 0
                        && nether.indexOf("ReconfigurationDeparture.noteTickOwed(token.listener)")
                        < nether.indexOf("deliverDisconnects();", nether.indexOf("private void completeMetadata")),
                "the tail notes the owed tick before it delivers deferred exits");

        String tracking = source("regions/IslandEntityTracking.java");
        int stage = tracking.indexOf("public static boolean stageRemovalIfOwned(");
        int check = tracking.indexOf("ReconfigurationDeparture.commitsRemovalNow(viewer)", stage);
        int queue = tracking.indexOf("fabrolia$queueIslandRemoval(viewer)", stage);
        assertTrue(stage >= 0 && check > stage && check < queue,
                "the departure check precedes every staging decision");
    }

    private static void removeThroughTransformedBody(Tracker tracker, ServerPlayer player,
                                                     List<String> issued) {
        Operation<Void> vanilla = args -> {
            // Vanilla removePlayer: seenBy.remove, then removePairing sends remove_entities.
            if (tracker.viewers().remove(player.connection)) issued.add("remove_entities");
            return null;
        };
        try {
            invoke(ChunkMapTrackedEntityMixin.class.getDeclaredMethod(
                    "fabrolia$removePlayer", ServerPlayer.class, Operation.class), tracker, player, vanilla);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static String source(String relative) throws Exception {
        return Files.readString(Path.of("src/main/java/com/axalotl/fabrolia/common/" + relative));
    }

    private static final class GuardedFrame extends ItemFrame implements ParallelProcessor.TickGuard {
        EntityTickLease lease;
        private GuardedFrame() { super(null, null); }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    private static final class NetherFrame extends ItemFrame implements ParallelProcessor.TickGuard {
        volatile boolean captured;
        private NetherFrame() { super(null, null); }
        @Override public EntityTickLease fabrolia$tickLease() { throw new AssertionError("not ticking"); }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
        @Override public boolean fabrolia$mayBePortalCaptured() { return captured; }
        @Override public void fabrolia$setPortalCaptured(boolean value) { captured = value; }
    }

    private static final class GuardedPlayer extends ServerPlayer implements ParallelProcessor.TickGuard {
        EntityTickLease lease;
        private GuardedPlayer() { super(null, null, null, null); }
        @Override public boolean hasDisconnected() { return false; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }

    /** A listener with the duck the departure reads: tick counter and connection state. */
    private static final class TestListener extends ServerGamePacketListenerImpl
            implements ReconfigurationDeparture.ListenerTicks, AsyncIslandListenerAccess {
        int ticks;
        boolean connected;
        AsyncIslandPlayerTicks.PlayerState state;
        private TestListener() { super(null, null, null, null); }
        @Override public int fabrolia$listenerTickCount() { return ticks; }
        @Override public boolean fabrolia$listenerConnected() { return connected; }
        @Override public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return state; }
        @Override public boolean fabrolia$bindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState absent) {
            throw new AssertionError("not bound by the tests");
        }
        @Override public boolean fabrolia$unbindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState expected) {
            throw new AssertionError("not unbound by the tests");
        }
    }

    private static int runPendingMainTasks(MinecraftServer server) throws Exception {
        var queue = (java.util.Queue<?>) field(net.minecraft.util.thread.BlockableEventLoop.class,
                "pendingRunnables").get(server);
        int ran = 0;
        for (Object task; (task = queue.poll()) != null; ran++) ((Runnable) task).run();
        return ran;
    }

    /** The mixin's own staging and wrapper code over a recording tracker. */
    private static final class Tracker extends ChunkMapTrackedEntityMixin {
        Tracker(Entity entity) throws Exception {
            this.entity = entity;
            invoke(ChunkMapTrackedEntityMixin.class.getDeclaredMethod(
                    "fabrolia$initializeIslandTrackingState", CallbackInfo.class), this,
                    new CallbackInfo("<init>", false));
        }

        @Override public void updatePlayer(ServerPlayer player) {
            viewers().add(player.connection);
        }

        @Override public void updatePlayers(List<ServerPlayer> players) {
            for (ServerPlayer player : players) updatePlayer(player);
        }

        /** Records the vanilla removal's remove_entities, when a test wants the order. */
        List<String> issued;

        /** Route removePlayer through the transformed wrapper, as the production mixin does. */
        boolean transformedRemoval;

        @Override public void removePlayer(ServerPlayer player) {
            if (!transformedRemoval) {
                if (viewers().remove(player.connection) && issued != null) issued.add("remove_entities");
                return;
            }
            Operation<Void> vanilla = args -> {
                ServerPlayer removed = (ServerPlayer) args[0];
                if (viewers().remove(removed.connection) && issued != null) issued.add("remove_entities");
                return null;
            };
            try {
                invoke(ChunkMapTrackedEntityMixin.class.getDeclaredMethod(
                        "fabrolia$removePlayer", ServerPlayer.class, Operation.class), this, player, vanilla);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        }

        @SuppressWarnings("unchecked")
        Set<ServerGamePacketListenerImpl> viewers() {
            try {
                return (Set<ServerGamePacketListenerImpl>) field(
                        ChunkMapTrackedEntityMixin.class, "seenBy").get(this);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }

        void retire() throws Exception {
            invoke(ChunkMapTrackedEntityMixin.class.getDeclaredMethod(
                    "fabrolia$broadcastRemoved", Operation.class), this,
                    (Operation<Void>) ignored -> null);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        final Object priorPool = field(RegionScheduler.class, "pool").get(null);
        final Object priorTransitionPool = field(RegionScheduler.class, "transitionPool").get(null);
        final Object priorActive = field(RegionScheduler.class, "active").get(null);
        final Object priorServer = field(RegionScheduler.class, "server").get(null);
        final Object priorFailure = field(RegionScheduler.class, "orphanFatalFailure").get(null);
        final java.util.Deque<?> mainTracking = (java.util.Deque<?>) field(RegionScheduler.class, "MAIN_TRACKING").get(null);
        final List<?> priorMainTracking = List.copyOf(mainTracking);
        final AtomicBoolean drainScheduled =
                (AtomicBoolean) field(RegionScheduler.class, "MAIN_TRACKING_DRAIN_SCHEDULED").get(null);
        final boolean priorDrainScheduled = drainScheduled.get();
        final MinecraftServer server = (MinecraftServer) unsafe.allocateInstance(TestDedicatedServer.class);
        final ServerLevel level = (ServerLevel) unsafe.allocateInstance(ServerLevel.class);
        final GuardedFrame entity;
        final Tracker tracker;

        Fixture() throws Exception {
            field(MinecraftServer.class, "serverThread").set(server, Thread.currentThread());
            field(MinecraftServer.class, "levels").set(server, Map.of());
            // A staged removal schedules its Main publication here; the tests only count it.
            field(net.minecraft.util.thread.BlockableEventLoop.class, "pendingRunnables")
                    .set(server, new java.util.concurrent.ConcurrentLinkedQueue<>());
            // The stop settling runs the server queue (MinecraftServer.pollTask asks it).
            field(MinecraftServer.class, "tickRateManager").set(server,
                    unsafe.allocateInstance(net.minecraft.server.ServerTickRateManager.class));
            field(ServerLevel.class, "server").set(level, server);
            entity = (GuardedFrame) unsafe.allocateInstance(GuardedFrame.class);
            field(Entity.class, "level").set(entity, level);
            field(Entity.class, "passengers").set(entity, ImmutableList.of());
            entity.lease = new EntityTickLease();
            tracker = new Tracker(entity);
            field(RegionScheduler.class, "pool").set(null, null);
            field(RegionScheduler.class, "transitionPool").set(null, null);
            field(RegionScheduler.class, "active").set(null, false);
            field(RegionScheduler.class, "server").set(null, server);
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
        }

        int players;

        GuardedPlayer player() throws Exception {
            GuardedPlayer player = (GuardedPlayer) unsafe.allocateInstance(GuardedPlayer.class);
            field(Entity.class, "level").set(player, level);
            field(net.minecraft.world.entity.player.Player.class, "gameProfile").set(player,
                    new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(), "Wire" + (++players)));
            field(Entity.class, "passengers").set(player, ImmutableList.of());
            player.lease = new EntityTickLease();
            var listener = (TestListener) unsafe.allocateInstance(TestListener.class);
            listener.connected = true;
            listener.player = player;
            player.connection = listener;
            return player;
        }

        /** A Carpet fake player (by its exact class name) with a listener like {@link #player()}'s. */
        ServerPlayer fake() throws Exception {
            var fake = (carpet.patches.EntityPlayerMPFake) unsafe.allocateInstance(carpet.patches.EntityPlayerMPFake.class);
            field(Entity.class, "level").set(fake, level);
            field(Entity.class, "passengers").set(fake, ImmutableList.of());
            fake.lease = new EntityTickLease();
            var listener = (TestListener) unsafe.allocateInstance(TestListener.class);
            listener.connected = true;
            listener.player = fake;
            fake.connection = listener;
            return fake;
        }

        /** Binds an A5 player state to the listener. */
        AsyncIslandPlayerTicks.PlayerState a5(TestListener listener) {
            listener.state = new AsyncIslandPlayerTicks.PlayerState();
            return listener.state;
        }

        /** A late half that has not closed yet; only its presence is read. */
        AsyncIslandPlayerTicks.PendingLate pendingLate() throws Exception {
            return (AsyncIslandPlayerTicks.PendingLate) unsafe.allocateInstance(AsyncIslandPlayerTicks.PendingLate.class);
        }

        /** Puts the player in custody of an entered Nether transfer, as reserve() does. */
        NetherPortalPlayerAccess.Reservation netherWindow(GuardedPlayer player) throws Exception {
            NetherFrame root = (NetherFrame) unsafe.allocateInstance(NetherFrame.class);
            field(Entity.class, "passengers").set(root, ImmutableList.of());
            Class<?> transferType = Class.forName(NetherPortalTransfers.class.getName() + "$Transfer");
            var constructor = transferType.getDeclaredConstructor(
                    Entity.class, ServerLevel.class, EpochDomain.class, long.class);
            constructor.setAccessible(true);
            var reservation = NetherPortalPlayerAccess.reserve(root, constructor.newInstance(root, null, null, 0L));
            field(NetherPortalPlayerAccess.Reservation.class, "entered").set(reservation, true);
            var token = (NetherPortalPlayerAccess.PlayerReservation)
                    unsafe.allocateInstance(NetherPortalPlayerAccess.PlayerReservation.class);
            field(NetherPortalPlayerAccess.PlayerReservation.class, "reservation").set(token, reservation);
            field(NetherPortalPlayerAccess.PlayerReservation.class, "player").set(token, player);
            field(NetherPortalPlayerAccess.PlayerReservation.class, "listener").set(token, player.connection);
            a5((TestListener) player.connection).netherReservation = token;
            return reservation;
        }

        void deliver(NetherPortalPlayerAccess.Reservation reservation) throws Exception {
            invoke(NetherPortalPlayerAccess.Reservation.class.getDeclaredMethod("deliverDisconnects"), reservation);
        }

        void closeNetherWindow(NetherPortalPlayerAccess.Reservation reservation, TestListener listener)
                throws Exception {
            listener.state.netherReservation = null;
            field(NetherPortalPlayerAccess.Reservation.class, "entered").set(reservation, false);
            for (String name : new String[]{"disconnects", "reconfigurations"}) {
                ((Map<?, ?>) field(NetherPortalPlayerAccess.Reservation.class, name).get(reservation)).clear();
            }
            ((java.util.Collection<?>) field(NetherPortalPlayerAccess.Reservation.class, "disconnectOrder")
                    .get(reservation)).clear();
            reservation.cancel(null);
        }

        @Override public void close() throws Exception {
            try {
                entity.lease.setArrivalPending(false);
                tracker.retire();
            } finally {
                field(RegionScheduler.class, "pool").set(null, priorPool);
                field(RegionScheduler.class, "transitionPool").set(null, priorTransitionPool);
                field(RegionScheduler.class, "active").set(null, priorActive);
                field(RegionScheduler.class, "server").set(null, priorServer);
                field(RegionScheduler.class, "orphanFatalFailure").set(null, priorFailure);
                // A staged publication went to the shared Main tracking queue, and its drain task to
                // this fixture's server, which never runs it. Leave the queue and its drain flag as
                // found, or a later test's publication waits behind a drain that never comes.
                mainTracking.retainAll(priorMainTracking);
                drainScheduled.set(priorDrainScheduled);
            }
        }
    }

    private static Object invoke(Method method, Object target, Object... args) throws Exception {
        method.setAccessible(true);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException wrapper) {
            if (wrapper.getCause() instanceof Exception failure) throw failure;
            if (wrapper.getCause() instanceof Error failure) throw failure;
            throw new AssertionError(wrapper.getCause());
        }
    }

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
