package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.players.PlayerList;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** After a failure in a tick vanilla saves players and worlds and ends the process. So does a server with islands. */
@Isolated
@Timeout(20)
class StopAfterFailureTest {
    private static final List<String> SCHEDULER = List.of("active", "accepting", "asyncLive", "pool", "transitionPool",
            "orphanFatalFailure", "failedLevels", "finalSave", "grid", "server", "mainCurrentLevel", "lifecycleState");

    private final Map<String, Object> before = new HashMap<>();
    private Object enabled;

    @BeforeAll
    static void bootstrap() {
        TickDomainsProductionPathTest.bootstrapMinecraft();
    }

    @BeforeEach
    void remember() throws Exception {
        for (String name : SCHEDULER) before.put(name, get(RegionScheduler.class, null, name));
        enabled = get(RegionalPlayerEntityTicksV2.class, null, "enabled");
        set(RegionScheduler.class, null, "pool", null);
        set(RegionScheduler.class, null, "transitionPool", null);
        set(RegionScheduler.class, null, "orphanFatalFailure", null);
    }

    @AfterEach
    void restore() throws Exception {
        for (String name : SCHEDULER) set(RegionScheduler.class, null, name, before.get(name));
        set(RegionalPlayerEntityTicksV2.class, null, "enabled", enabled);
        StopAfterFailure.forget();
    }

    @Test
    void aDeferredLastTaskCannotCrossIntoTheNextServer() throws Exception {
        var changes = new ArrayList<String>();
        var pending = (java.util.Deque<?>) get(RegionScheduler.class, null, "DEFERRED_LIFECYCLE_TRANSITIONS");
        assertTrue(pending.isEmpty());
        try {
            try (var first = new RegionPreparationRoutedCommandTest.Fixture()) {
                startEmptyServer(first);
                RegionScheduler.drainDeferredLifecycleTransitionsAtPostTickBoundary(first.server);
                first.pool.runSuccessBodyIfHealthy(() -> assertTrue(RegionScheduler.deferLifecycleTransitionFromCurrentBody(
                        first.server, () -> changes.add("first off"))));
            }
            assertTrue(RegionScheduler.retireForFinalSave(false));
            RegionScheduler.forgetFinalSave();
            try (var next = new RegionPreparationRoutedCommandTest.Fixture()) {
                startEmptyServer(next);
                next.pool.runSuccessBodyIfHealthy(() -> assertTrue(RegionScheduler.deferLifecycleTransitionFromCurrentBody(
                        next.server, () -> changes.add("second off"))));
                RegionScheduler.drainDeferredLifecycleTransitionsAtPostTickBoundary(next.server);
                assertEquals(List.of("second off"), changes);
            }
        } finally {
            pending.clear();
        }
    }

    private static void startEmptyServer(RegionPreparationRoutedCommandTest.Fixture f) throws Exception {
        f.levels.remove(f.level);
        var players = allocate(DedicatedPlayerList.class);
        set(PlayerList.class, players, "players", List.of());
        set(MinecraftServer.class, f.server, "playerList", players);
        f.pool.start();
    }

    /** The gates of the failed generation refused every body of the save: a chunk, a player, a container. */
    @Test
    void theFailedGenerationIsGoneBeforeTheSave() throws Exception {
        IllegalStateException failure = new IllegalStateException("tick");
        RegionWorkerPool pool = failedPool(failure);
        assertSame(failure, assertThrows(IllegalStateException.class, pool::stop));
        set(RegionScheduler.class, null, "active", true);
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> RegionScheduler.runSuccessBodyIfHealthy(() -> {})));

        assertTrue(RegionScheduler.retireForFinalSave(true));

        assertNull(RegionScheduler.workerFailureOrNull());
        assertFalse(RegionScheduler.isActive());
        assertTrue(RegionScheduler.isGone(), "other threads may call into the world again");
        assertTrue(StopAfterFailure.active());
        boolean[] ran = new boolean[1];
        RegionScheduler.runSuccessBodyIfHealthy(() -> ran[0] = true);
        assertTrue(ran[0]);
    }

    /** One chunk that cannot be written must not keep the next ones from being written. */
    @Test
    void aFailureOfTheSaveBelongsToItsCaller() throws Exception {
        assertTrue(RegionScheduler.retireForFinalSave(false), "also after a clean stop vanilla saves at last");
        IllegalStateException chunk = new IllegalStateException("one chunk");
        assertSame(chunk, assertThrows(IllegalStateException.class,
                () -> RegionScheduler.commitSuccessIfHealthy(() -> { throw chunk; })));
        assertSame(chunk, RegionScheduler.publishFatalAndSelectWinner(chunk));
        assertNull(RegionScheduler.workerFailureOrNull(), "the next chunk is saved");
        assertFalse(StopAfterFailure.active(), "a clean stop waits for its chunks as vanilla does");

        RegionScheduler.forgetFinalSave();
        RegionScheduler.publishFatalAndSelectWinner(chunk);
        assertSame(chunk, RegionScheduler.workerFailureOrNull(), "the next server of this JVM fails as a whole again");
    }

    @Test
    void nobodySavesWhileAWorkerMayStillRun() throws Exception {
        IllegalStateException failure = new IllegalStateException("tick");
        RegionWorkerPool pool = failedPool(failure);
        try {
            assertFalse(RegionScheduler.retireForFinalSave(true));
            assertSame(failure, RegionScheduler.workerFailureOrNull(), "the gates stay closed");
            assertFalse(StopAfterFailure.active());
        } finally {
            assertThrows(IllegalStateException.class, pool::stop);
        }
        assertTrue(RegionScheduler.retireForFinalSave(true));
    }

    @Test
    void theStopDoesNotWaitForAChunkThatNeverUnloads() {
        Object overworld = new Object();
        Object nether = new Object();
        long now = 5;
        assertTrue(StopAfterFailure.stillUnloads(overworld, 3, now + minutes(5)), "a clean stop waits like vanilla");

        StopAfterFailure.begin();
        assertTrue(StopAfterFailure.stillUnloads(overworld, 3, now));
        assertTrue(StopAfterFailure.stillUnloads(overworld, 3, now + seconds(29)));
        assertTrue(StopAfterFailure.stillUnloads(overworld, 2, now + seconds(31)), "one of them went");
        assertTrue(StopAfterFailure.stillUnloads(overworld, 2, now + seconds(60)));
        assertFalse(StopAfterFailure.waitsNoMore());
        assertFalse(StopAfterFailure.stillUnloads(overworld, 2, now + seconds(61)));
        assertTrue(StopAfterFailure.waitsNoMore(), "the last save does not wait for that chunk either");
        assertFalse(StopAfterFailure.stillUnloads(overworld, 1, now + seconds(62)), "given up for good");

        assertTrue(StopAfterFailure.stillUnloads(nether, 1, now + seconds(63)), "every level has its own patience");
        assertFalse(StopAfterFailure.stillUnloads(nether, 1, now + seconds(93)));

        StopAfterFailure.forget();
        assertFalse(StopAfterFailure.waitsNoMore());
        assertTrue(StopAfterFailure.stillUnloads(overworld, 2, now + minutes(5)), "the next server of this JVM");
    }

    /** NeoForge announces a server after it opened its port. With the port in use the stop spoke of a failed tick. */
    @Test
    void aServerThatNeverStartedHasNoFailure() throws Exception {
        Object known = get(NetherPortalTransfers.class, null, "server");
        set(NetherPortalTransfers.class, null, "server", null);
        try {
            assertDoesNotThrow(NetherPortalTransfers::flushQuiescent);
        } finally {
            set(NetherPortalTransfers.class, null, "server", known);
        }
    }

    /** The failure of a Nether island surfaces on Main in the tick of any level: the report named that one, or none. */
    @Test
    void theCrashReportNamesTheLevelOfTheFailedIsland() throws Exception {
        RegionizedServer unit = allocate(RegionizedServer.class);
        ServerLevel nether = allocate(ServerLevel.class);
        ServerLevel ticking = allocate(ServerLevel.class);
        set(RegionizedServer.class, unit, "level", nether);
        RegionWorkerPool pool = new RegionWorkerPool(1);
        set(RegionScheduler.class, null, "pool", pool);
        assertSame(ticking, StopAfterFailure.affectedLevel(ticking), "a failure of Main itself");

        RegionWorkerThread worker = new RegionWorkerThread(() -> {
            ((RegionWorkerThread) Thread.currentThread()).unitRuntime = unit;
            RegionScheduler.publishFatalAndSelectWinner(new IllegalStateException("in the Nether"));
        }, "failed-island");
        worker.start();
        worker.join();
        RegionScheduler.publishFatalAndSelectWinner(new IllegalStateException("a later one"));

        assertSame(nether, StopAfterFailure.affectedLevel(ticking));
    }

    /** The order in {@code stopServerRuntime}: both runtimes, the retirement, and the save only without workers. */
    @Test
    void theSaveComesBehindBothRuntimes() throws Exception {
        String stop = TestSources.section(TestSources.fabroliaSourceOrThrow("common/ParallelProcessor.java"),
                "public static void stopServerRuntime() {", "\n    }\n");
        int flat = stop.indexOf("            stop();");
        int retire = stop.indexOf("RegionScheduler.retireForFinalSave(failure != null)");
        int ended = stop.indexOf("runtimesEnded = alone;");
        int refuse = stop.indexOf("if (!alone) FailStops.<RuntimeException>rethrow(failure);");
        int save = stop.indexOf("StopAfterFailure.save(server, failure);");
        assertTrue(flat >= 0 && retire > flat && ended > retire && refuse > ended && save > refuse, stop);
        assertEquals(1, TestSources.occurrences(
                TestSources.fabroliaSourceOrThrow("common/ParallelProcessor.java"), "RegionScheduler.forgetFinalSave();"),
                "a new server starts with a closed book");
    }

    /** Main writes back what the failed generation left. Until then no other thread may call into the world. */
    @Test
    void theWorldIsOpenForOtherThreadsOnlyBehindTheWriteBack() throws Exception {
        String retire = TestSources.section(TestSources.fabroliaSourceOrThrow("common/regions/RegionScheduler.java"),
                "public static boolean retireForFinalSave(boolean failed) {", "\n    }\n");
        int closed = retire.indexOf("retiring = true;");
        int stopped = retire.indexOf("lifecycleState = LifecycleState.STOPPED;");
        int writeBack = retire.indexOf("finishQuiescedRuntime(levels, failure, false)");
        int open = retire.indexOf("} finally {\n            retiring = false;");
        assertTrue(closed >= 0 && stopped > closed && writeBack > stopped && open > writeBack, retire);
    }

    private static RegionWorkerPool failedPool(Throwable failure) throws Exception {
        RegionWorkerPool pool = new RegionWorkerPool(1);
        pool.start();
        set(RegionScheduler.class, null, "pool", pool);
        pool.publishFatalFailure(failure);
        return pool;
    }

    private static long seconds(long n) {
        return TimeUnit.SECONDS.toNanos(n);
    }

    private static long minutes(long n) {
        return TimeUnit.MINUTES.toNanos(n);
    }
}
