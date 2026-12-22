package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.mojang.authlib.GameProfile;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;

/**
 * Pre-4 P2 (crash run f264-p4h5-cutdc-2): a teleport between the two halves of an
 * island player's turn makes the island close the late half without a body
 * (transferred late slot, post-physics close). A topology rebuild that runs before
 * Main polls its next server task then reroutes the player's tracker into an
 * ownerless chunk. In the crash the rebuild's own quiesce ran the routed teleport and
 * waited for the late close, so no task poll could come in between. The topology-gap
 * guard accepts the pending soft mutation only together with its Main handoff, so the
 * close must enter MAIN_HANDOFF in the same cut that terminalizes the late half, not
 * in a Main task queued behind it.
 */
@Isolated
class TransferredLateHandoffRaceTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /**
     * Drives the real post-physics late close of a transferred slot, then asks the
     * topology-gap guard with the live session phase before Main runs any queued task:
     * the order of the crash. The close must already be in MAIN_HANDOFF there.
     */
    @Test
    void aRebuildBeforeMainPollsSeesTheTransferredLateCloseInItsMainHandoff() throws Exception {
        try (Fixture f = new Fixture()) {
            AsyncIslandPlayerTicks.PendingLate pending = f.lateRunningAfterSoftCutBetweenHalves();

            f.completeRealLateSuccess(pending, true);

            // Main has not polled: everything the close queued is still in the server queue.
            // The rebuild's reroute of the detached tracker (IslandEntityTracking.reroute ->
            // handoffTrackingTopologyGapLocked) runs now, with the phase it observes.
            IslandPlayerTurnSession.Phase phase = f.state.session.view().phase();
            f.requireTopologyGapBinding(phase);

            assertEquals(1, f.tasks.size(), "the close queues exactly one Main task");
            assertEquals(IslandPlayerTurnSession.Phase.MAIN_HANDOFF, phase,
                    "the late close and its Main handoff are one step");
            assertEquals(1L, f.state.session.view().ledger().lastTerminalToken(),
                    "the handoff carries the terminalized late token");
            assertNull(f.state.pendingRealLate, "no owed listener marker, the slot is settled");
            assertFalse(f.state.eligible);
            assertTrue(f.state.lifecycleInvalidated);
        }
    }

    /**
     * A peer failure selected before the cut: the closer was offered but never accepted.
     * The late claim stays as it was (no terminal, no half-published handoff), the queued
     * task is cancelled, and the peer's failure escapes unchanged.
     */
    @Test
    void aPeerFailureBeforeTheCutLeavesTheLateClaimAndCancelsTheOfferedCloser() throws Exception {
        try (Fixture f = new Fixture()) {
            AsyncIslandPlayerTicks.PendingLate pending = f.lateRunningAfterSoftCutBetweenHalves();
            IllegalStateException peer = new IllegalStateException("peer W");
            set(RegionScheduler.class, null, "orphanFatalFailure", peer);

            assertSame(peer, assertThrows(IllegalStateException.class,
                    () -> f.completeRealLateSuccess(pending, true)));
            assertEquals(IslandPlayerTurnSession.Phase.LATE_RUNNING, f.state.session.view().phase());
            assertSame(pending, f.state.pendingRealLate);
            assertTrue(f.state.eligible, "no terminal write escaped the refused cut");
            assertEquals(1, f.tasks.size(), "the offer was already queued");
            Object closer = get(TickTask.class, f.tasks.peek(), "runnable");
            assertEquals("CANCELLED", invokeOn(closer, "executionStateName"));
        }
    }

    /**
     * Owner crash 2026-12-19: a mob killed an island player (a lifecycle body on the
     * player's region worker) while Main ran the player's already accepted Main handoff.
     * The continuation must wait for the body's end instead of failing the server: it
     * stays accepted, parks on the player state, and the body's depth-zero edge queues it
     * again.
     */
    @Test
    void aCloserMainPollsDuringALifecycleBodyWaitsForItsEnd() throws Exception {
        try (Fixture f = new Fixture()) {
            AsyncIslandPlayerTicks.PendingLate pending = f.lateRunningAfterSoftCutBetweenHalves();
            f.completeRealLateSuccess(pending, true);
            assertEquals(1, f.tasks.size());
            Object closer = get(TickTask.class, f.tasks.peek(), "runnable");
            AsyncIslandPlayerTicks.LifecycleBodyToken token = f.beginBody();

            f.tasks.poll().run();

            assertEquals(IslandPlayerTurnSession.Phase.MAIN_HANDOFF, f.state.session.view().phase());
            assertTrue(f.tasks.isEmpty(), "the consumed task is parked, not queued again yet");
            assertEquals("ACCEPTED", invokeOn(closer, "executionStateName"));
            assertSame(closer, f.state.parkedCloser);

            assertNull(AsyncIslandPlayerTicks.finishLifecycleMutationBody(token, null));

            assertNull(f.state.parkedCloser);
            assertEquals(1, f.tasks.size(), "the depth-zero edge queues the closer again");
            assertSame(closer, get(TickTask.class, f.tasks.peek(), "runnable"));
            assertEquals("ACCEPTED", invokeOn(closer, "executionStateName"));
        }
    }

    @Test
    void conflictingParkingPublishesTheFailureAndRollsBackTheConsumedTicket() throws Exception {
        try (Fixture prior = new Fixture()) {
            prior.completeRealLateSuccess(prior.lateRunningAfterSoftCutBetweenHalves(), true);
            Object existing = get(TickTask.class, prior.tasks.peek(), "runnable");
            try (Fixture f = new Fixture()) {
                f.completeRealLateSuccess(f.lateRunningAfterSoftCutBetweenHalves(), true);
                Object consumed = get(TickTask.class, f.tasks.peek(), "runnable");
                f.beginBody();
                set(AsyncIslandPlayerTicks.PlayerState.class, f.state, "parkedCloser", existing);

                IllegalStateException failure = assertThrows(IllegalStateException.class, f.tasks.remove()::run);
                assertSame(failure, RegionScheduler.workerFailureOrNull());
                assertSame(existing, f.state.parkedCloser);
                assertEquals("TERMINAL", invokeOn(consumed, "executionStateName"));
                assertEquals(IslandPlayerTurnSession.Phase.ISLAND_READY, f.state.session.view().phase());
                assertFalse(f.state.eligible);
            }
        }
    }

    /** An early landing during a body leaves the queued task as the one ticket. */
    @Test
    void anEarlyLandingDuringALifecycleBodyLeavesTheQueuedTask() throws Exception {
        try (Fixture f = new Fixture()) {
            AsyncIslandPlayerTicks.PendingLate pending = f.lateRunningAfterSoftCutBetweenHalves();
            f.completeRealLateSuccess(pending, true);
            Object closer = get(TickTask.class, f.tasks.peek(), "runnable");
            AsyncIslandPlayerTicks.LifecycleBodyToken token = f.beginBody();

            Method landEarly = closer.getClass().getDeclaredMethod("landEarly", long.class);
            landEarly.setAccessible(true);
            assertEquals(Boolean.FALSE, landEarly.invoke(closer, 0L));

            assertEquals(1, f.tasks.size());
            assertNull(f.state.parkedCloser, "an early landing parks nothing");
            assertEquals("ACCEPTED", invokeOn(closer, "executionStateName"));
            assertEquals(Boolean.FALSE, get(closer.getClass(), closer, "landedEarly"));

            assertNull(AsyncIslandPlayerTicks.finishLifecycleMutationBody(token, null));
            assertEquals(1, f.tasks.size(), "nothing parked, nothing queued twice");
        }
    }

    /** Any other state keeps the guard strict: the same flags in ISLAND_READY still fail stop. */
    @Test
    void theGuardStaysStrictWithoutTheHandoff() throws Exception {
        try (Fixture f = new Fixture()) {
            f.lateRunningAfterSoftCutBetweenHalves();
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> f.requireTopologyGapBinding(IslandPlayerTurnSession.Phase.ISLAND_READY));
            assertEquals("A5 topology-gap handoff lost its exact player/session binding: "
                            + "auditedLifecycleMutationPending lifecycleInvalidated "
                            + "(player=F264Bot phase=ISLAND_READY sessionEpoch=1)",
                    failure.getMessage());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ConcurrentLinkedQueue<TickTask> tasks = new ConcurrentLinkedQueue<>();
        final AsyncIslandPlayerTicks.PlayerState state = new AsyncIslandPlayerTicks.PlayerState();
        final IslandRegistry.PIsland island = new IslandRegistry.PIsland(907L, 0L);
        final MinecraftServer server;
        final ServerLevel level;
        final ServerPlayer player;
        final ServerGamePacketListenerImpl listener;
        final IslandPlayerTurnSession.OwnerStamp owner;
        final IslandTrackedEntityAccess tracker = (IslandTrackedEntityAccess) Proxy.newProxyInstance(
                IslandTrackedEntityAccess.class.getClassLoader(),
                new Class<?>[]{IslandTrackedEntityAccess.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "tracker";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        final Object previousServer = get(ParallelProcessor.class, null, "server");
        final Object previousSchedulerServer = get(RegionScheduler.class, null, "server");
        final Object previousPool = get(RegionScheduler.class, null, "pool");
        final Object previousFailure = get(RegionScheduler.class, null, "orphanFatalFailure");

        Fixture() throws Exception {
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
            server = (MinecraftServer) unsafe.allocateInstance(TestDedicatedServer.class);
            set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
            set(BlockableEventLoop.class, server, "pendingRunnables", tasks);
            level = (ServerLevel) unsafe.allocateInstance(ServerLevel.class);
            set(ServerLevel.class, level, "server", server);
            island.level = level;
            player = (ServerPlayer) unsafe.allocateInstance(ServerPlayer.class);
            set(Entity.class, player, "level", level);
            set(Player.class, player, "gameProfile", new GameProfile(UUID.randomUUID(), "F264Bot"));
            listener = (ServerGamePacketListenerImpl) unsafe.allocateInstance(
                    ServerGamePacketListenerImpl.class);
            listener.player = player;
            player.connection = listener;
            state.listenerGate = listener;
            owner = new IslandPlayerTurnSession.OwnerStamp(player, listener,
                    island, island.id, island.gen, island.domain, 0L, 1L,
                    IslandPlayerTurnSession.PlayerKind.REAL);
            state.trackingPublication.admit(tracker, null, owner, island);
            set(ParallelProcessor.class, null, "server", server);
            set(RegionScheduler.class, null, "server", server);
            // No worker pool: success cuts run directly, as on an unowned caller.
            set(RegionScheduler.class, null, "pool", null);
            set(RegionScheduler.class, null, "orphanFatalFailure", null);
        }

        /**
         * EARLY_DONE, then a same-level teleport on fenced Main (what
         * invalidateForLifecycleMutation records for an in-body phase: both flags, the
         * handoff deferred to the late close), then the late half enters without a body.
         */
        AsyncIslandPlayerTicks.PendingLate lateRunningAfterSoftCutBetweenHalves() {
            IslandPlayerTurnSession<AsyncIslandPlayerTicks.InboundPacket> session = state.session;
            assertTrue(session.attach(owner));
            IslandPlayerTurnSession.EarlyPermit<AsyncIslandPlayerTicks.InboundPacket> permit =
                    session.tryReserveEarly(owner, 1L).orElseThrow();
            assertTrue(session.enterIslandBody(permit));
            assertTrue(session.completeRealEarly(permit));
            AsyncIslandPlayerTicks.PendingLate pending = new AsyncIslandPlayerTicks.PendingLate(
                    state, player, listener, owner, permit);
            synchronized (state) {
                state.pendingRealLate = pending;
                state.eligible = true;
                state.lifecycleInvalidated = true;
                state.auditedLifecycleMutationPending = true;
            }
            assertTrue(session.beginRealLate(permit));
            return pending;
        }

        void completeRealLateSuccess(AsyncIslandPlayerTicks.PendingLate pending,
                                     boolean postPhysicsHandoff) throws Exception {
            Method close = AsyncIslandPlayerTicks.class.getDeclaredMethod("completeRealLateSuccess",
                    AsyncIslandPlayerTicks.PendingLate.class, boolean.class);
            close.setAccessible(true);
            invoke(close, pending, postPhysicsHandoff);
        }

        AsyncIslandPlayerTicks.LifecycleBodyToken beginBody() throws Exception {
            java.lang.reflect.Constructor<AsyncIslandPlayerTicks.LifecycleBodyToken> ctor =
                    AsyncIslandPlayerTicks.LifecycleBodyToken.class.getDeclaredConstructor(
                            AsyncIslandPlayerTicks.PlayerState.class);
            ctor.setAccessible(true);
            AsyncIslandPlayerTicks.LifecycleBodyToken token = ctor.newInstance(state);
            AsyncIslandPlayerTicks.beginLifecycleMutationBody(token);
            return token;
        }

        void requireTopologyGapBinding(IslandPlayerTurnSession.Phase phase) throws Exception {
            Method check = AsyncIslandPlayerTicks.class.getDeclaredMethod(
                    "requireTopologyGapBindingLocked",
                    AsyncIslandPlayerTicks.PlayerState.class, ServerPlayer.class,
                    ServerGamePacketListenerImpl.class, IslandPlayerTurnSession.OwnerStamp.class,
                    IslandPlayerTurnSession.PlayerKind.class, IslandTrackedEntityAccess.class,
                    IslandPlayerTurnSession.Phase.class);
            check.setAccessible(true);
            synchronized (state) {
                invoke(check, state, player, listener, owner,
                        IslandPlayerTurnSession.PlayerKind.REAL, tracker, phase);
            }
        }

        @Override
        public void close() throws Exception {
            tasks.clear();
            set(ParallelProcessor.class, null, "server", previousServer);
            set(RegionScheduler.class, null, "server", previousSchedulerServer);
            set(RegionScheduler.class, null, "pool", previousPool);
            set(RegionScheduler.class, null, "orphanFatalFailure", previousFailure);
            assertSame(previousFailure, get(RegionScheduler.class, null, "orphanFatalFailure"));
        }
    }

    private static void invoke(Method method, Object... args) throws Exception {
        try {
            method.invoke(null, args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception exception) throw exception;
            throw (Error) e.getCause();
        }
    }

    private static Object invokeOn(Object target, String name) throws Exception {
        Method method = target.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        return method.invoke(target);
    }
}
