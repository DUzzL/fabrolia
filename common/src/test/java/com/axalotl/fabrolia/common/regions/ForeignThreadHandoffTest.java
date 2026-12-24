package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A mod's own thread calls something that belongs to the server thread while islands run. */
@Isolated
@Timeout(60)
class ForeignThreadHandoffTest {

    private final ConcurrentLinkedQueue<TickTask> tasks = new ConcurrentLinkedQueue<>();
    private MinecraftServer server;
    private Object activeBefore;
    private Object stateBefore;

    @BeforeAll
    static void bootstrap() throws Exception {
        TickDomainsProductionPathTest.bootstrapMinecraft();
    }

    @BeforeEach
    void islandsRun() throws Exception {
        server = (MinecraftServer) unsafe().allocateInstance(TestDedicatedServer.class);
        set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
        set(net.minecraft.util.thread.BlockableEventLoop.class, server, "pendingRunnables", tasks);
        activeBefore = get(RegionScheduler.class, null, "active");
        stateBefore = get(RegionScheduler.class, null, "lifecycleState");
        set(RegionScheduler.class, null, "active", true);
        lifecycle("RUNNING");
    }

    @AfterEach
    void restore() throws Exception {
        set(RegionScheduler.class, null, "active", activeBefore);
        set(RegionScheduler.class, null, "lifecycleState", stateBefore);
        set(RegionScheduler.class, null, "retiring", false);
    }

    private void lifecycle(String state) throws Exception {
        for (Object constant : stateBefore.getClass().getEnumConstants()) {
            if (constant.toString().equals(state)) set(RegionScheduler.class, null, "lifecycleState", constant);
        }
    }

    private <T> CompletableFuture<T> onAModsThread(Supplier<T> body) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                result.complete(ForeignThreadHandoff.callOnMain(server, "a test", body, null));
            } catch (Throwable thrown) {
                result.completeExceptionally(thrown);
            }
        }, "mod");
        thread.setDaemon(true);
        thread.start();
        return result;
    }

    private TickTask handedOver() throws Exception {
        for (long end = System.nanoTime() + 20_000_000_000L; System.nanoTime() < end; Thread.sleep(1L)) {
            TickTask task = tasks.poll();
            if (task != null) return task;
        }
        return null;
    }

    @Test
    void theServerThreadRunsTheCallAndTheCallerGetsItsResult() throws Exception {
        var ranOn = new AtomicReference<Thread>();
        var call = onAModsThread(() -> {
            ranOn.set(Thread.currentThread());
            return "done";
        });
        TickTask task = handedOver();
        assertNotNull(task);
        assertFalse(call.isDone(), "the caller returns after the work, as in vanilla");
        task.run();
        assertEquals("done", call.get(20L, TimeUnit.SECONDS));
        assertSame(Thread.currentThread(), ranOn.get());
    }

    @Test
    void aFailureOfTheBodyReachesTheCaller() throws Exception {
        var boom = new IllegalArgumentException("boom");
        var call = onAModsThread(() -> {
            throw boom;
        });
        handedOver().run();
        assertSame(boom, assertThrows(ExecutionException.class, () -> call.get(20L, TimeUnit.SECONDS)).getCause());
    }

    /** The last tick is over and nobody looks for tasks any more, but vanilla would still run the call. */
    @Test
    void theCallerRunsItItselfOnceTheIslandsOfAStoppingServerHaveEnded() throws Exception {
        set(MinecraftServer.class, server, "running", false);
        set(MinecraftServer.class, server, "stopped", true);
        var runs = new AtomicInteger();
        var ranOn = new AtomicReference<Thread>();
        var call = onAModsThread(() -> {
            ranOn.set(Thread.currentThread());
            return runs.incrementAndGet();
        });
        TickTask task = handedOver();
        assertNotNull(task);
        Thread.sleep(200L);
        assertEquals(0, runs.get(), "not beside a running island");
        lifecycle("STOPPING");
        set(RegionScheduler.class, null, "active", false);
        Thread.sleep(200L);
        assertEquals(0, runs.get(), "not beside the server thread, which writes back what the islands left");
        lifecycle("STOPPED");
        assertEquals(1, call.get(20L, TimeUnit.SECONDS));
        assertEquals("mod", ranOn.get().getName());
        task.run();
        assertEquals(1, runs.get(), "the server thread finds the task later on");
    }

    @Test
    void theServerThreadAndTheWorkersAreNotForeign() throws Exception {
        assertFalse(ForeignThreadHandoff.isForeign(server), "the server thread");
        assertTrue(CompletableFuture.supplyAsync(() -> ForeignThreadHandoff.isForeign(server)).get());
        set(MinecraftServer.class, server, "running", false);
        assertTrue(CompletableFuture.supplyAsync(() -> ForeignThreadHandoff.isForeign(server)).get(),
                "islands still run between /stop and the end of the last tick");
        var onWorker = new CompletableFuture<Boolean>();
        new RegionWorkerThread(() -> onWorker.complete(ForeignThreadHandoff.isForeign(server)), "worker").start();
        assertFalse(onWorker.get(20L, TimeUnit.SECONDS));
        set(RegionScheduler.class, null, "active", false);
        for (String state : new String[] {"STOPPING", "FAILED"}) {
            lifecycle(state);
            assertTrue(CompletableFuture.supplyAsync(() -> ForeignThreadHandoff.isForeign(server)).get(), state);
        }
        lifecycle("STOPPED");
        set(RegionScheduler.class, null, "retiring", true);
        assertTrue(CompletableFuture.supplyAsync(() -> ForeignThreadHandoff.isForeign(server)).get(),
                "the write-back after a failure");
        set(RegionScheduler.class, null, "retiring", false);
        assertFalse(CompletableFuture.supplyAsync(() -> ForeignThreadHandoff.isForeign(server)).get());
    }
}
