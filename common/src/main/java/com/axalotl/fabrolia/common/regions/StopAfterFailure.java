package com.axalotl.fabrolia.common.regions;

import net.minecraft.CrashReport;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Post-failure shutdown once all workers have retired ({@link RegionScheduler#retireForFinalSave}):
 * saves players and worlds immediately so half-loaded chunks cannot block vanilla's stop.
 * Chunks are written all the time but player files only at autosave: without this save, a chest and the
 * inventory filled from it would come back from different moments.
 */
public final class StopAfterFailure {
    private static final Logger LOGGER = LoggerFactory.getLogger(StopAfterFailure.class);
    private static final long PATIENCE_NANOS = 30_000_000_000L;

    private static volatile boolean active;
    private static volatile boolean waitsNoMore;
    /** Physical Main unload-progress tracking during vanilla stop. */
    private static Object unloading;
    private static int chunksLeft;
    private static long unchangedSince;
    private static final Set<Object> GIVEN_UP = Collections.newSetFromMap(new IdentityHashMap<>());

    private StopAfterFailure() {}

    public static boolean active() {
        return active;
    }

    public static boolean waitsNoMore() {
        return waitsNoMore;
    }

    static void begin() {
        active = true;
    }

    static void forget() {
        active = false;
        waitsNoMore = false;
        unloading = null;
        GIVEN_UP.clear();
    }

    /** Level for the crash report's "Affected level" when an island failure surfaced on Main. */
    public static ServerLevel affectedLevel(ServerLevel ticking) {
        ServerLevel failed = RegionScheduler.failedLevelOrNull();
        return failed != null ? failed : ticking;
    }

    /** Adds the failed island's level to the crash report if it surfaced outside the level loop. */
    public static void nameLevel(CrashReport report) {
        ServerLevel failed = RegionScheduler.failedLevelOrNull();
        if (failed == null) return;
        try {
            if (!report.getDetails().contains("-- Affected level --")) failed.fillReportDetails(report);
        } catch (Throwable unreadable) {
            LOGGER.warn("The crash report cannot name the level", unreadable);
        }
    }

    /** Physical Main: saves players and worlds before vanilla's {@code stopServer} unloads chunks. */
    public static void save(MinecraftServer server, Throwable failure) {
        String message = "The server stops after a failure in a tick. The players and worlds are saved as they are now,"
                + " as vanilla does after a crash";
        // A running server already logged the tick crash; a failure during stop is new.
        if (server != null && server.isRunning()) LOGGER.error(message);
        else LOGGER.error(message, failure);
        if (server == null || server.getPlayerList() == null) return;
        try {
            server.saveEverything(false, false, true);
        } catch (Throwable saveFailure) {
            LOGGER.error("The save after the failure is not complete", saveFailure);
        }
    }

    /** Physical Main: returns false once {@code map}'s remaining chunk count stalls for {@link #PATIENCE_NANOS}. */
    public static boolean stillUnloads(Object map, int chunks, long now) {
        if (!active) return true;
        if (GIVEN_UP.contains(map)) return false;
        if (unloading != map || chunksLeft != chunks) {
            unloading = map;
            chunksLeft = chunks;
            unchangedSince = now;
            return true;
        }
        if (now - unchangedSince < PATIENCE_NANOS) return true;
        LOGGER.error("{} chunk(s) could not be unloaded after the failure. The server stops without waiting for them",
                chunks);
        GIVEN_UP.add(map);
        waitsNoMore = true;
        return false;
    }

    public static void taskFailed(Throwable thrown) {
        LOGGER.error("A task that was left when the tick failed could not run", thrown);
    }
}
