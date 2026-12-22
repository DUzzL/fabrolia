package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Tasks that a mod gives to the server inside an island's tick and that it waits for.
 *
 * <p>In vanilla every tick runs on the server thread, and there {@code MinecraftServer.submit} and
 * {@code executeBlocking} run the task at once, inside the call. Mods rely on it: each script function of
 * Carpet that changes the world goes through {@code executeBlocking}. An island's worker is another
 * thread, and it must not wait for the server thread, which may wait for this very island. So the worker
 * runs such a task itself, at vanilla's place in the tick and on the thread whose {@code ThreadLocal}s the
 * mod has set. What the task changes beyond the island goes to Main, as anywhere in the tick
 * ({@link IslandMainCall}).
 *
 * <p>{@code MinecraftServer.execute}, for which nobody waits, still hands its task to the server thread.
 */
public final class IslandServerTasks {

    /**
     * Tasks inside each other on one thread. A mod that finds {@code isSameThread()} false gives its work to
     * the server and asks again inside the task; the deepest one runs on the server thread, where it is true.
     */
    static final int MAX_DEPTH = 8;

    private static final ThreadLocal<int[]> DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    // What CompletableFuture gives to an executor for these two calls. Their callers join the future.
    private static final Class<?> SUPPLY_TASK = taskClass(executor -> CompletableFuture.supplyAsync(() -> null, executor));
    private static final Class<?> RUN_TASK = taskClass(executor -> CompletableFuture.runAsync(() -> { }, executor));

    private IslandServerTasks() {}

    /** Whether {@code eventLoop} is the server and this thread runs a part of an island's tick. */
    public static boolean runHere(Object eventLoop) {
        return eventLoop instanceof MinecraftServer server && RegionScheduler.isActive()
                && RegionMainBlockingWaitGuard.currentThreadParticipates() && !server.isSameThread();
    }

    /** {@code MinecraftServer.isSameThread} as vanilla answers it: an island's tick is a part of the server's. */
    public static boolean inServerTick(MinecraftServer server) {
        return server.isSameThread() || runHere(server);
    }

    /** A task of {@code CompletableFuture.supplyAsync(task, server)} or {@code runAsync(task, server)}. */
    public static boolean isAwaited(Runnable command) {
        Class<?> type = command.getClass();
        return type == SUPPLY_TASK || type == RUN_TASK;
    }

    public static void run(Runnable task) {
        call(() -> {
            task.run();
            return null;
        });
    }

    /** Runs {@code task} inside this call and returns its result or throws its exception. */
    public static <T> T call(Supplier<T> task) {
        int[] depth = DEPTH.get();
        if (depth[0] >= MAX_DEPTH) {
            return IslandMainCall.call("a task for the server thread", task, () -> {
                // Neither can this thread wait nor may its caller go on without the result.
                RegionMainBlockingWaitGuard.failIfCurrentThreadParticipates("nested tasks for the server");
                return null;
            });
        }
        depth[0]++;
        try {
            return task.get();
        } finally {
            depth[0]--;
        }
    }

    private static Class<?> taskClass(Consumer<Executor> submission) {
        Class<?>[] seen = new Class<?>[1];
        submission.accept(task -> seen[0] = task.getClass());
        return seen[0];
    }
}
