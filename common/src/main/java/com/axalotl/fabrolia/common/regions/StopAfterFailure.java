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
 * The end of a server after a failure in a tick. Vanilla saves the players and the worlds after a crash and ends
 * the process. The same happens here as soon as no worker is left ({@link RegionScheduler#retireForFinalSave});
 * nothing that the failure left unfinished may prevent it.
 *
 * <p>Chunks are written all the time but a player's file only with the autosave. Without this save a chest and the
 * inventory it was filled from come back from two different moments: the items twice, or not at all.
 */
public final class StopAfterFailure {
    private static final Logger LOGGER = LoggerFactory.getLogger(StopAfterFailure.class);
    /** Vanilla's stop waits for the last chunk without a limit. Everything is saved by then. */
    private static final long PATIENCE_NANOS = 30_000_000_000L;

    private static volatile boolean active;
    private static volatile boolean waitsNoMore;
    /** Physical Main, the unloading of vanilla's stop: the map asked last, its chunks then, and since when. */
    private static Object unloading;
    private static int chunksLeft;
    private static long unchangedSince;
    private static final Set<Object> GIVEN_UP = Collections.newSetFromMap(new IdentityHashMap<>());

    private StopAfterFailure() {}

    /** The server is stopping after a failure, and no worker is left. */
    public static boolean active() {
        return active;
    }

    /** A chunk never became ready for its unloading: nobody waits for one any more. */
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

    /**
     * The level for the crash report's "Affected level", which vanilla takes from the loop that ticks the levels. An
     * island's failure surfaces on Main in the tick of any level.
     */
    public static ServerLevel affectedLevel(ServerLevel ticking) {
        ServerLevel failed = RegionScheduler.failedLevelOrNull();
        return failed != null ? failed : ticking;
    }

    /** The finished report of a failed tick: adds the level of an island's failure that surfaced outside that loop. */
    public static void nameLevel(CrashReport report) {
        ServerLevel failed = RegionScheduler.failedLevelOrNull();
        if (failed == null) return;
        try {
            if (!report.getDetails().contains("-- Affected level --")) failed.fillReportDetails(report);
        } catch (Throwable unreadable) {
            LOGGER.warn("The crash report cannot name the level", unreadable);
        }
    }

    /**
     * Physical Main, before vanilla's {@code stopServer} goes on. Vanilla saves at its end, after it unloaded every
     * chunk; a chunk that the failure left half-loaded could hold that up.
     */
    public static void save(MinecraftServer server, Throwable failure) {
        String message = "The server stops after a failure in a tick. The players and worlds are saved as they are now,"
                + " as vanilla does after a crash";
        // A crash ends the loop of a running server, which logged the failure. One while the server stops is new.
        if (server != null && server.isRunning()) LOGGER.error(message);
        else LOGGER.error(message, failure);
        if (server == null || server.getPlayerList() == null) return;
        try {
            server.saveEverything(false, false, true);
        } catch (Throwable saveFailure) {
            LOGGER.error("The save after the failure is not complete", saveFailure);
        }
    }

    /**
     * Physical Main, vanilla's stop asks whether {@code map} still has work, which it has: false once its number of
     * chunks did not change for {@link #PATIENCE_NANOS}.
     */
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

    /**
     * Physical Main, a task of the server threw after the failure. Vanilla logs an exception and goes on; an error
     * would end the stop. A task that waited for the failed tick throws whatever failed it.
     */
    public static void taskFailed(Throwable thrown) {
        LOGGER.error("A task that was left when the tick failed could not run", thrown);
    }
}
