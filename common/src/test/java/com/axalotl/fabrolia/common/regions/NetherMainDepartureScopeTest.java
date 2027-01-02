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
import java.util.concurrent.atomic.AtomicBoolean;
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

    /** An idle flat portal source left over from regions-off must not pause islands every tick after regions-on. */
    @Test
    @SuppressWarnings("unchecked")
    void idleFlatPortalSourceDoesNotPauseIslandsAfterRegionsRestart() throws Exception {
        Field serverField = field(NetherPortalTransfers.class, "server");
        Object oldServer = serverField.get(null);
        var flatDomains = (Map<Object, Object>) field(NetherPortalTransfers.class, "FLAT_DOMAINS").get(null);
        try (var f = new RegionPreparationRoutedCommandTest.Fixture()) {
            serverField.set(null, f.server);
            f.pool.start();
            Class<?> sourceType = Class.forName(NetherPortalTransfers.class.getName() + "$Source");
            var ctor = sourceType.getDeclaredConstructor(EpochDomain.class, net.minecraft.server.level.ServerLevel.class);
            ctor.setAccessible(true);
            Object idleSource = ctor.newInstance(null, f.level);
            flatDomains.put(f.level, idleSource);

            CountDownLatch unitStarted = new CountDownLatch(1);
            CountDownLatch releaseUnit = new CountDownLatch(1);
            CountDownLatch unitDone = new CountDownLatch(1);
            AtomicBoolean unitStillBlocked = new AtomicBoolean();
            AtomicBoolean timedOut = new AtomicBoolean();
            assertTrue(f.pool.enqueueUnit(() -> {
                unitStarted.countDown();
                try {
                    releaseUnit.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    unitDone.countDown();
                }
            }));
            assertTrue(unitStarted.await(2, TimeUnit.SECONDS));

            // If serviceMain pauses the pool for the idle flat source, this releases the unit after 400 ms and fails.
            CountDownLatch serviceDone = new CountDownLatch(1);
            Thread watcher = new Thread(() -> {
                try {
                    if (!serviceDone.await(400, TimeUnit.MILLISECONDS)) {
                        timedOut.set(true);
                        releaseUnit.countDown();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            watcher.start();
            try {
                NetherPortalTransfers.serviceMain(f.server);
                unitStillBlocked.set(unitDone.getCount() > 0);
            } finally {
                serviceDone.countDown();
                releaseUnit.countDown();
                watcher.join();
                assertTrue(unitDone.await(2, TimeUnit.SECONDS));
            }
            assertFalse(timedOut.get(), "serviceMain paused the worker pool for an idle flat portal source");
            assertTrue(unitStillBlocked.get(), "serviceMain waited for the running island unit to end");
            assertTrue(flatDomains.isEmpty(), "idle flat source should be pruned once regions are active");
        } finally {
            flatDomains.clear();
            serverField.set(null, oldServer);
        }
    }
}
