package com.axalotl.fabrolia.common.regions;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.invoke;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.method;

/** The fake-removal view belongs to the source stack, not the pending transport. */
@Isolated
class NetherMainDepartureScopeTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void completedMainBoundaryEndsOnlyMainsDepartureView() throws Exception {
        checkDepartureView(NetherPortalTransfers::serviceMain);
    }

    @Test
    void stopAfterTheLastMainHandoffEndsTheDepartureView() throws Exception {
        checkDepartureView(server -> NetherPortalTransfers.flushQuiescent());
    }

    @SuppressWarnings("unchecked")
    private static void checkDepartureView(Consumer<MinecraftServer> boundary) throws Exception {
        assertFalse(RegionScheduler.isActive());
        var unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        var server = (MinecraftServer) unsafe.allocateInstance(com.axalotl.fabrolia.common.regions.TestDedicatedServer.class);
        field(MinecraftServer.class, "serverThread").set(server, Thread.currentThread());
        field(MinecraftServer.class, "levels").set(server, Map.of());
        Field serverField = field(NetherPortalTransfers.class, "server");
        Object oldServer = serverField.get(null);
        var departures = (ThreadLocal<IdentityHashMap<Object, Object>>)
                field(NetherPortalTransfers.class, "DEPARTURES").get(null);
        var previous = departures.get();
        Class<?> transferType = Class.forName(NetherPortalTransfers.class.getName() + "$Transfer");
        Object transfer = unsafe.allocateInstance(transferType);
        field(transferType, "state").set(transfer, new AtomicInteger(
                field(NetherPortalTransfers.class, "WAITING").getInt(null)));
        Object entity = new Object();
        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch mainCompleted = new CountDownLatch(1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            serverField.set(null, server);
            departures.set(new IdentityHashMap<>());
            departures.get().put(entity, transfer);
            var workerView = worker.submit(() -> {
                departures.get().put(entity, transfer);
                try {
                    workerEntered.countDown();
                    assertTrue(mainCompleted.await(5, TimeUnit.SECONDS));
                    assertTrue(NetherPortalTransfers.hasDepartedThisTick(entity),
                            "Main cannot close another thread's unfinished source stack or cancel its transport");
                } finally {
                    departures.remove();
                }
                return null;
            });
            try {
                assertTrue(workerEntered.await(5, TimeUnit.SECONDS));
                assertTrue(NetherPortalTransfers.hasDepartedThisTick(entity));
                boundary.accept(server);
                boolean mainViewEnded = !NetherPortalTransfers.hasDepartedThisTick(entity);
                mainCompleted.countDown();
                workerView.get(5, TimeUnit.SECONDS);
                assertTrue(mainViewEnded,
                        "completed vanilla Main player tick must not look removed during compatibility validation");
            } finally {
                mainCompleted.countDown();
            }
        } finally {
            departures.set(previous);
            serverField.set(null, oldServer);
        }
    }

    /** A stop or a command on the player may follow before the next boundary, and both ask isRemoved(). */
    @Test
    @SuppressWarnings("unchecked")
    void aReplayedListenerTickEndsItsDepartureView() throws Exception {
        assertFalse(RegionScheduler.isActive());
        var server = allocate(TestDedicatedServer.class);
        field(MinecraftServer.class, "serverThread").set(server, Thread.currentThread());
        var level = allocate(NestedMainCommandTaskTest.TestLevel.class);
        level.server = server;
        var player = allocate(NestedMainCommandTaskTest.TestPlayer.class);
        player.localLevel = level;
        var listener = allocate(ServerGamePacketListenerImpl.class);
        listener.player = player;
        player.connection = listener;
        var state = new AsyncIslandPlayerTicks.PlayerState();
        synchronized (state) {
            state.listenerGate = listener;
            state.mainIngressScheduled = true;
            state.mainIngressHandlerActive = true;
        }
        var departures = (ThreadLocal<IdentityHashMap<Object, Object>>)
                field(NetherPortalTransfers.class, "DEPARTURES").get(null);
        var previous = departures.get();
        Class<?> transferType = Class.forName(NetherPortalTransfers.class.getName() + "$Transfer");
        Object transfer = allocate(transferType);
        field(transferType, "state").set(transfer, new AtomicInteger(
                field(NetherPortalTransfers.class, "WAITING").getInt(null)));
        AtomicInteger ticks = new AtomicInteger();
        try {
            departures.set(new IdentityHashMap<>());
            invoke(method(AsyncIslandPlayerTicks.class, "replayMainListenerTick",
                    AsyncIslandPlayerTicks.PlayerState.class, ServerGamePacketListenerImpl.class, Runnable.class),
                    null, state, listener, (Runnable) () -> {
                        departures.get().put(player, transfer);
                        assertTrue(NetherPortalTransfers.hasDepartedThisTick(player));
                        ticks.incrementAndGet();
                    });
            assertEquals(1, ticks.get());
            assertFalse(NetherPortalTransfers.hasDepartedThisTick(player));
        } finally {
            departures.set(previous);
        }
    }
}
