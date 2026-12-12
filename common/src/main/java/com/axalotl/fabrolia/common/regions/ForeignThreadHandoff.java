package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * Vanilla entry points that mods call from their own threads (a chat bridge's timer, a web panel,
 * a backup scheduler) while Fabrolia's islands run. Fabrolia's wrappers of these methods take
 * island claims or the all-island fence, and those, with the routed batch their spins pump, belong
 * to the server thread: on another thread they stop the server (2026-12-12: {@code saveAll} from a
 * timer while a player rode a vehicle). Such a call runs on the server thread instead, as one of its
 * tasks, and the caller waits for it, bounded, so it returns after the work as in vanilla.
 *
 * <p>Region workers are not foreign: their own rules apply. During start and stop
 * ({@code !server.isRunning()}) and with the islands off nothing is handed over.
 */
public final class ForeignThreadHandoff {
    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Handoff");
    private static final long WAIT_SECONDS = 30L;

    /** Calls handed to the server thread. */
    public static final LongAdder HANDOFFS = new LongAdder();
    /** Calls whose wait ran out (the work stays queued on the server thread). */
    public static final LongAdder TIMEOUTS = new LongAdder();
    private static final ConcurrentHashMap<String, Boolean> LOGGED = new ConcurrentHashMap<>();

    private ForeignThreadHandoff() {}

    /** The current thread is neither the server thread nor a region worker while islands run. */
    public static boolean isForeign(MinecraftServer server) {
        if (server == null || !RegionScheduler.isActive() || !server.isRunning()) return false;
        return !(Thread.currentThread() instanceof RegionWorkerThread)
                && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server);
    }

    /**
     * Runs {@code body} on the server thread and waits for it (at most 30 s). On a timeout the work
     * stays queued there and {@code onTimeout} is returned; a failure of the body is rethrown here.
     */
    public static <T> T callOnMain(MinecraftServer server, String what, Supplier<T> body, T onTimeout) {
        HANDOFFS.increment();
        if (LOGGED.putIfAbsent(what, Boolean.TRUE) == null) {
            LOGGER.info("[handoff] {} called from thread '{}' runs on the server thread (logged once per call site)",
                    what, Thread.currentThread().getName());
        }
        CompletableFuture<T> done = server.submit(body);
        try {
            return done.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            TIMEOUTS.increment();
            LOGGER.warn("[handoff] {} from thread '{}' did not finish on the server thread within {} s;"
                    + " it stays queued there", what, Thread.currentThread().getName(), WAIT_SECONDS);
            return onTimeout;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return onTimeout;
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause() != null ? failed.getCause() : failed;
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw new IllegalStateException(cause);
        }
    }

    public static void runOnMain(MinecraftServer server, String what, Runnable body) {
        callOnMain(server, what, () -> {
            body.run();
            return null;
        }, null);
    }
}
