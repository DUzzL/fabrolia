package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.util.thread.BlockableEventLoop;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;

/** Executes the production disconnect producer, ordinal admission and queued teardown. */
@Isolated
@Timeout(20)
class AsyncIslandPendingDisconnectTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void anOpenLoopReceiptCannotBeReusedAfterAnEarlierLateSlotRan() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            Object previousClock = get(MainClock.class, null, "published");
            try {
                MainClock.resetForTest(); // independent island clock: several slots can share G
                Connection wire = f.bindWire(channel);
                assertTrue(AsyncIslandPlayerTicks.connectedForConnectionTick(wire, wire.isConnected(), true));
                assertTrue(f.runListenerSlot(100L, () -> f.bodies.add("L100")));

                wire.disconnect(new DisconnectionDetails(Component.literal("closed after L100")));
                assertFalse(f.runListenerSlot(101L, () -> f.bodies.add("L101")));
                assertTrue(AsyncIslandPlayerTicks.connectedForConnectionTick(wire, wire.isConnected(), true),
                        "the open-after-L100 latch still covers its own connection loop");
                set(MinecraftServer.class, f.server, "tickCount", 1);
                assertFalse(AsyncIslandPlayerTicks.connectedForConnectionTick(wire, wire.isConnected(), true));
                assertEquals(List.of("L100"), f.bodies);
            } finally {
                set(MainClock.class, null, "published", previousClock);
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void aCloseDuringANewerListenerSlotSupersedesThePreviousOpenReceipt() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            Object previousClock = get(MainClock.class, null, "published");
            try {
                MainClock.resetForTest();
                Connection wire = f.bindWire(channel);
                assertTrue(f.runListenerSlot(100L, () -> f.bodies.add("L100")));
                assertTrue(f.runListenerSlot(101L, () -> {
                    f.bodies.add("L101");
                    wire.disconnect(new DisconnectionDetails(Component.literal("closed during L101")));
                }));
                assertFalse(AsyncIslandPlayerTicks.connectedForConnectionTick(wire, wire.isConnected(), true));
                assertEquals(List.of("L100", "L101"), f.bodies);
            } finally {
                set(MainClock.class, null, "published", previousClock);
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void theMainLoopCannotPublishAStaleOpenObservationAfterTheIslandSkipped() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            try {
                Connection wire = f.bindWire(channel);
                boolean preliminary = wire.isConnected();
                assertTrue(preliminary);
                wire.disconnect(new DisconnectionDetails(Component.literal("closed during the loop check")));
                assertFalse(f.runListenerSlot(100L, () -> f.bodies.add("L")));
                assertFalse(AsyncIslandPlayerTicks.connectedForConnectionTick(wire, preliminary, true),
                        "the effective Main check cannot use an open observation before the skipped slot");
                assertTrue(f.bodies.isEmpty());
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void aListenerBodySpanningMainTicksCannotMaskCloseInTheNewTick() throws Exception {
        try (Fixture f = new Fixture()) {
            var channel = new EmbeddedChannel();
            Object previousClock = get(MainClock.class, null, "published");
            try {
                MainClock.resetForTest();
                Connection wire = f.bindWire(channel);
                assertTrue(f.runListenerSlot(100L, () -> {
                    f.bodies.add("L");
                    try {
                        set(MinecraftServer.class, f.server, "tickCount", 1);
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                }));
                wire.disconnect(new DisconnectionDetails(Component.literal("closed in the new tick")));
                assertFalse(AsyncIslandPlayerTicks.connectedForConnectionTick(wire, wire.isConnected(), true));
                assertEquals(List.of("L"), f.bodies);
            } finally {
                set(MainClock.class, null, "published", previousClock);
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void pendingFlagWithoutAnOwnedDisconnectCannotConsumeAnOrdinal() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.state.mainDisconnectPending = true;
            assertThrows(IllegalStateException.class, fixture::consumeOrdinal);
            assertEquals(IslandPlayerTurnSession.Phase.ISLAND_READY,
                    fixture.state.session.view().phase());
        }
    }

    @Test
    void physicalDisconnectLeavesItsExistingHandoffAsTheOnlyCloser() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var handoff = fixture.state.session.beginMainHandoff(fixture.owner).orElseThrow();
            AsyncIslandPlayerTicks.runPhysicalMainDisconnect(fixture.listener, fixture.server,
                    () -> fixture.bodies.add("physical-disconnect"));
            assertTrue(fixture.consumeOrdinal());
            fixture.state.session.completeMainHandoff(handoff).orElseThrow();
            assertTrue(fixture.consumeOrdinal());
            assertTrue(fixture.state.session.finishMainHandoff(handoff));
            invoke("finishPhysicalMainDisconnect",
                    new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                            ServerGamePacketListenerImpl.class}, fixture.state, fixture.listener);
            assertEquals(List.of("physical-disconnect"), fixture.bodies);
            assertTrue(fixture.consumeOrdinal());
            assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED,
                    fixture.state.session.view().phase());
        }
    }

    /**
     * A failure ends a worker in the middle of a player's turn. The stop then disconnects and saves that player, and
     * the open turn refused it: no player and no world was saved, and the process never ended.
     */
    @Test
    void aTurnThatAFailureLeftOpenDoesNotKeepThePlayerFromLeaving() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var permit = fixture.state.session.tryReserveEarly(fixture.owner, 1L).orElseThrow();
            assertTrue(fixture.state.session.enterIslandBody(permit));
            fixture.afterTheFailure();
            Runnable leaves = () -> fixture.bodies.add("physical-disconnect");

            AsyncIslandPlayerTicks.forgetOpenTurn(fixture.listener);

            assertNotSame(fixture.state, fixture.listener.binding.get());
            assertEquals(IslandPlayerTurnSession.Phase.MAIN, fixture.listener.binding.get().session.phase());
            assertTrue(fixture.bodies.isEmpty(), "the player leaves with the others");
            AsyncIslandPlayerTicks.runPhysicalMainDisconnect(fixture.listener, fixture.server, leaves);
            assertEquals(List.of("physical-disconnect"), fixture.bodies);
            assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED, fixture.listener.binding.get().session.phase());
        }
    }

    /** Vanilla calls {@code onDisconnect} once: the one that waited for the end of the open turn is all there is. */
    @Test
    void aDisconnectThatWaitedForTheOpenTurnRunsOnce() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var permit = fixture.state.session.tryReserveEarly(fixture.owner, 1L).orElseThrow();
            assertTrue(fixture.state.session.enterIslandBody(permit));
            Runnable leaves = () -> fixture.bodies.add("physical-disconnect");
            var retained = Class.forName(AsyncIslandPlayerTicks.class.getName() + "$DeferredPhysicalDisconnect")
                    .getDeclaredConstructor(AsyncIslandPlayerTicks.PlayerState.class,
                            ServerGamePacketListenerImpl.class, MinecraftServer.class, Runnable.class);
            retained.setAccessible(true);
            Object waiting = retained.newInstance(fixture.state, fixture.listener, fixture.server, leaves);
            set(AsyncIslandPlayerTicks.PlayerState.class, fixture.state, "deferredPhysicalDisconnect", waiting);
            fixture.state.mainDisconnectPending = true;
            fixture.afterTheFailure();

            AsyncIslandPlayerTicks.forgetOpenTurn(fixture.listener);
            AsyncIslandPlayerTicks.forgetOpenTurn(fixture.listener);

            assertEquals(List.of("physical-disconnect"), fixture.bodies);
            Method published = waiting.getClass().getDeclaredMethod("runOnce");
            published.setAccessible(true);
            published.invoke(waiting);
            assertEquals(List.of("physical-disconnect"), fixture.bodies, "its task still waits in the server's queue");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final sun.misc.Unsafe unsafe;
        final AsyncIslandPlayerTicks.PlayerState state = new AsyncIslandPlayerTicks.PlayerState();
        final IslandRegistry.PIsland island = new IslandRegistry.PIsland(701L, 0L);
        final TestPlayer player;
        final TestListener listener;
        final MinecraftServer server;
        final ServerLevel level;
        final RegionizedServer runtime;
        final IslandPlayerTurnSession.OwnerStamp owner;
        final Queue<TickTask> tasks = new ConcurrentLinkedQueue<>();
        final List<String> bodies = new ArrayList<>();
        final Map<ServerLevel, RegionizedServer> levels;
        final Object previousActive;
        final Object previousEnabled;
        final Object previousPool;
        final Object previousFailure;
        final ThreadLocal<Object> turn;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
            player = allocate(TestPlayer.class);
            listener = allocate(TestListener.class);
            server = allocate(com.axalotl.fabrolia.common.regions.TestDedicatedServer.class);
            level = allocate(ServerLevel.class);
            runtime = allocate(RegionizedServer.class);
            runtime.asyncActive = true;
            set(RegionizedServer.class, runtime, "islandRegistry", new IslandRegistry());
            set(RegionizedServer.class, runtime, "level", level);
            set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
            set(BlockableEventLoop.class, server, "pendingRunnables", tasks);
            player.localState = state;
            player.connection = listener;
            listener.player = player;
            listener.binding = new AtomicReference<>(state);
            state.listenerGate = listener;
            owner = new IslandPlayerTurnSession.OwnerStamp(player, listener,
                    island, island.id, island.gen, new EpochDomain(), 0L, 1L,
                    IslandPlayerTurnSession.PlayerKind.REAL);
            assertTrue(state.session.attach(owner));
            turn = (ThreadLocal<Object>) get(AsyncIslandPlayerTicks.class, null, "TURN");
            assertNull(turn.get());
            levels = (Map<ServerLevel, RegionizedServer>) get(
                    RegionScheduler.class, null, "PER_LEVEL");
            previousActive = get(RegionScheduler.class, null, "active");
            previousEnabled = get(RegionalPlayerEntityTicksV2.class, null, "enabled");
            previousPool = get(RegionScheduler.class, null, "pool");
            previousFailure = get(RegionScheduler.class, null, "orphanFatalFailure");
            levels.put(level, runtime);
            set(RegionScheduler.class, null, "active", true);
            set(RegionalPlayerEntityTicksV2.class, null, "enabled", true);
            set(RegionScheduler.class, null, "pool", null);
            set(RegionScheduler.class, null, "orphanFatalFailure", null);
        }

        <T> T allocate(Class<T> type) throws InstantiationException {
            return type.cast(unsafe.allocateInstance(type));
        }

        /** As {@code RegionScheduler.retireForFinalSave} leaves the runtime. */
        void afterTheFailure() throws Exception {
            levels.remove(level, runtime);
            set(RegionScheduler.class, null, "active", false);
            set(RegionalPlayerEntityTicksV2.class, null, "enabled", false);
        }

        Connection bindWire(EmbeddedChannel channel) throws Exception {
            Connection wire = new Connection(PacketFlow.SERVERBOUND);
            set(Connection.class, wire, "channel", channel);
            set(Connection.class, wire, "packetListener", listener);
            listener.server = server;
            listener.wire = wire;
            return wire;
        }

        boolean runListenerSlot(long l, Runnable tick) throws Exception {
            return (boolean) invoke("tickListenerAsConnectionLoop",
                    new Class<?>[]{AsyncIslandPlayerTicks.PlayerState.class,
                            ServerGamePacketListenerImpl.class, int.class, long.class, Runnable.class},
                    state, listener, server.getTickCount(), l, tick);
        }

        boolean consumeOrdinal() throws Exception {
            return (boolean) invoke("markMainFallback",
                    new Class<?>[]{ServerPlayer.class, boolean.class, String.class},
                    player, true, "test");
        }

        @Override
        public void close() throws Exception {
            try {
                IslandCommands.releaseAllExcept();
            } finally {
                turn.remove();
                tasks.clear();
                levels.remove(level, runtime);
                set(RegionScheduler.class, null, "pool", previousPool);
                set(RegionScheduler.class, null, "orphanFatalFailure", previousFailure);
                set(RegionScheduler.class, null, "active", previousActive);
                set(RegionalPlayerEntityTicksV2.class, null, "enabled", previousEnabled);
            }
        }
    }

    // Mixin storage and the vanilla teardown body are substituted; production
    // coordinator methods and session transitions run unchanged.
    // Unsafe avoids constructing an unrelated game world.
    private static final class TestPlayer extends ServerPlayer implements AsyncIslandPlayerAccess {
        AsyncIslandPlayerTicks.PlayerState localState;

        private TestPlayer() { super(null, null, null, null); }

        @Override
        public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return localState; }
    }

    private static final class TestListener extends ServerGamePacketListenerImpl
            implements AsyncIslandListenerAccess, ServerCommonPacketListenerAccessor {
        AtomicReference<AsyncIslandPlayerTicks.PlayerState> binding;
        Runnable physicalDisconnect;
        MinecraftServer server;
        Connection wire;

        @Override public MinecraftServer fabrolia$getServer() { return server; }
        @Override public Connection fabrolia$getConnection() { return wire; }

        private TestListener() { super(null, null, null, null); }

        @Override
        public void onDisconnect(DisconnectionDetails details) {
            physicalDisconnect.run();
        }

        @Override
        public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return binding.get(); }

        @Override
        public boolean fabrolia$bindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState expected) {
            return binding.compareAndSet(null, expected);
        }

        @Override
        public boolean fabrolia$unbindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState expected) {
            return binding.compareAndSet(expected, null);
        }
    }

    private static Object invoke(String name, Class<?>[] parameters, Object... arguments) throws Exception {
        Method method = AsyncIslandPlayerTicks.class.getDeclaredMethod(name, parameters);
        method.setAccessible(true);
        try {
            return method.invoke(null, arguments);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof Exception cause) throw cause;
            if (failure.getCause() instanceof Error cause) throw cause;
            throw new AssertionError(failure.getCause());
        }
    }
}
