package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Vanilla entry points that mods call from their own threads (a chat bridge's timer, a web panel,
 * a backup scheduler) while Fabrolia's islands run. Fabrolia's wrappers of these methods take
 * island claims or the all-island fence, and those, with the routed batch their spins pump, belong
 * to the server thread: on another thread they stop the server (2026-12-12: {@code saveAll} from a
 * timer while a player rode a vehicle). Such a call runs on the server thread instead, as one of its
 * tasks, and the caller waits for it, bounded, so it returns after the work as in vanilla.
 *
 * <p>Region workers are not foreign: their own rules apply. With the islands off nothing is handed over.
 * While the server stops, its thread may not look for tasks any more. A caller that waits then runs the
 * body itself as soon as the islands are gone, as in vanilla: not before the server thread has written back
 * what they left.
 */
public final class ForeignThreadHandoff {
    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Handoff");
    private static final long WAIT_SECONDS = 30L;
    private static final long LOOK_MILLIS = 50L;

    private static final ConcurrentHashMap<String, Boolean> LOGGED = new ConcurrentHashMap<>();

    private ForeignThreadHandoff() {}

    /** The current thread is neither the server thread nor a region worker while islands hold a part of the world. */
    public static boolean isForeign(MinecraftServer server) {
        if (server == null || RegionScheduler.isGone()) return false;
        return !(Thread.currentThread() instanceof RegionWorkerThread)
                && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server);
    }

    /**
     * Runs {@code body} on the server thread and waits for it (at most 30 s). On a timeout the work
     * stays queued there and {@code onTimeout} is returned; a failure of the body is rethrown here.
     */
    public static <T> T callOnMain(MinecraftServer server, String what, Supplier<T> body, T onTimeout) {
        if (LOGGED.putIfAbsent(what, Boolean.TRUE) == null) {
            LOGGER.info("[handoff] {} called from thread '{}' runs on the server thread (logged once per call site)",
                    what, Thread.currentThread().getName());
        }
        Call<T> call = new Call<>(body);
        // Not submit(): a server that is stopping runs a submitted task on the calling thread at once.
        server.schedule(new TickTask(server.getTickCount(), call));
        long start = System.nanoTime();
        while (true) {
            try {
                return call.result.get(LOOK_MILLIS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException waiting) {
                if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(WAIT_SECONDS)) {
                    LOGGER.warn("[handoff] {} from thread '{}' did not finish on the server thread within {} s;"
                            + " it stays queued there", what, Thread.currentThread().getName(), WAIT_SECONDS);
                    return onTimeout;
                }
                if (RegionScheduler.isGone()) call.run();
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
    }

    /** Runs once, on the server thread or on the caller's, whichever comes first. */
    private static final class Call<T> implements Runnable {
        private final Supplier<T> body;
        private final AtomicBoolean taken = new AtomicBoolean();
        private final CompletableFuture<T> result = new CompletableFuture<>();

        private Call(Supplier<T> body) {
            this.body = body;
        }

        @Override
        public void run() {
            if (!taken.compareAndSet(false, true)) return;
            try {
                result.complete(body.get());
            } catch (Throwable thrown) {
                result.completeExceptionally(thrown);
            }
        }
    }

    public static void runOnMain(MinecraftServer server, String what, Runnable body) {
        callOnMain(server, what, () -> {
            body.run();
            return null;
        }, null);
    }
}
