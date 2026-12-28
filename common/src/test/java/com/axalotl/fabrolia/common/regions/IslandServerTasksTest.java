package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import example.foreignmod.ForeignMod;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link IslandServerTasks} in real pool units. */
@Isolated
final class IslandServerTasksTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void aTaskThatAnIslandWaitsForRunsInsideTheCall() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            assertFalse(IslandServerTasks.runHere(f.server), "vanilla runs it here itself");
            assertTrue(IslandServerTasks.inServerTick(f.server));
            IllegalArgumentException refusal = ForeignMod.exception("the task fails");
            IslandMainCallTest.runUnits(f, List.of(() -> {
                assertTrue(IslandServerTasks.runHere(f.server));
                assertFalse(IslandServerTasks.runHere(new Object()), "another event loop");
                assertTrue(IslandServerTasks.inServerTick(f.server));
                Thread island = Thread.currentThread();
                assertSame(island, IslandServerTasks.call(Thread::currentThread));
                AtomicReference<Throwable> caught = new AtomicReference<>();
                try {
                    IslandServerTasks.run(() -> { throw refusal; });
                } catch (IllegalArgumentException thrown) {
                    caught.set(thrown);
                }
                assertSame(refusal, caught.get(), "the caller may catch it, as in vanilla");
            }));
            assertNull(f.pool.fatalFailureOrNull());
            assertNull(IslandMainCallTest.onModThread(f, () -> {
                assertFalse(IslandServerTasks.runHere(f.server), "a thread of the mod waits for the server thread");
                assertFalse(IslandServerTasks.inServerTick(f.server));
            }));
        }
    }

    /** {@code if (!server.isSameThread()) server.submit(this::work).join();} */
    @Test
    void aTaskThatAsksForTheServerThreadReachesIt() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            List<Thread> threads = new CopyOnWriteArrayList<>();
            for (int time = 0; time < 2; time++) {
                threads.clear();
                IslandMainCallTest.runUnits(f, List.of(() -> untilMain(f, threads)));
                assertEquals(IslandServerTasks.MAX_DEPTH + 2, threads.size(), "the depth starts at zero each time");
                assertSame(f.main, threads.getLast());
                assertEquals(1, threads.stream().filter(f.main::equals).count());
            }
            assertNull(f.pool.fatalFailureOrNull());
        }
    }

    private static void untilMain(Fixture f, List<Thread> threads) {
        threads.add(Thread.currentThread());
        if (!f.server.isSameThread()) IslandServerTasks.run(() -> untilMain(f, threads));
    }

    /** A thread inside a command's write hold can neither park for Main nor go on without the task. */
    @Test
    void aTaskThatNeedsTheServerThreadWhereNobodyCanWaitStopsTheServer() throws Exception {
        boolean tripped = FabroliaConfig.asyncFailClosedTripped;
        try (Fixture f = new Fixture()) {
            f.pool.start();
            try {
                IslandMainCallTest.runUnits(f, List.of(() -> {
                    RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                    worker.commandStateInline = true;
                    try {
                        untilMain(f, new CopyOnWriteArrayList<>());
                    } finally {
                        worker.commandStateInline = false;
                    }
                }));
            } catch (Throwable expected) {
                // The unit's failure.
            }
            assertNotNull(f.pool.fatalFailureOrNull());
            String message = String.valueOf(f.pool.fatalFailureOrNull().getMessage());
            assertTrue(message.contains("nested tasks for the server"), message);
        } finally {
            FabroliaConfig.asyncFailClosedTripped = tripped;
        }
    }

    @Test
    void anAsyncContinuationDoesNotWaitForMainToPollServerTasks() {
        var continuation = CompletableFuture.completedFuture(1).thenApplyAsync(value -> value + 1, task -> {
            if (IslandServerTasks.isAwaited(task)) IslandServerTasks.run(task);
        });
        assertEquals(2, continuation.resultNow());
    }

    @Test
    void onlyTheTasksOfCompletableFuturesCountAsAwaited() {
        List<Runnable> given = new CopyOnWriteArrayList<>();
        CompletableFuture<Integer> supplied = CompletableFuture.supplyAsync(() -> 42, given::add);
        CompletableFuture<Void> run = CompletableFuture.runAsync(() -> { }, given::add);
        assertEquals(2, given.size());
        assertTrue(given.stream().allMatch(IslandServerTasks::isAwaited));
        given.forEach(IslandServerTasks::run);
        assertEquals(42, supplied.join());
        assertTrue(run.isDone());
        assertFalse(IslandServerTasks.isAwaited(() -> { }));
    }
}
