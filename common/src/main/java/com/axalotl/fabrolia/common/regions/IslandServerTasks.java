package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Server tasks submitted and awaited by a mod inside an island tick ({@code MinecraftServer.submit},
 * {@code executeBlocking}). An island worker cannot wait on Main (which may wait on this island), so
 * it runs awaited tasks inline on its own thread; cross-island writes inside still route via
 * {@link IslandMainCall}. Fire-and-forget {@code MinecraftServer.execute} still goes to Main.
 */
public final class IslandServerTasks {

    /** Max nested inline tasks before escalating to Main (breaks {@code isSameThread()} retry loops). */
    static final int MAX_DEPTH = 8;

    private static final ThreadLocal<int[]> DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    // Task classes CompletableFuture submits to an executor when the caller awaits the future.
    private static final Class<?> SUPPLY_TASK = taskClass(executor -> CompletableFuture.supplyAsync(() -> null, executor));
    private static final Class<?> RUN_TASK = taskClass(executor -> CompletableFuture.runAsync(() -> { }, executor));

    private IslandServerTasks() {}

    /** Whether {@code eventLoop} is the server and this thread is running an island tick. */
    public static boolean runHere(Object eventLoop) {
        return eventLoop instanceof MinecraftServer server && RegionScheduler.isActive()
                && RegionMainBlockingWaitGuard.currentThreadParticipates() && !server.isSameThread();
    }

    /** {@code MinecraftServer.isSameThread} for island-aware mods: true on Main or inside an island tick. */
    public static boolean inServerTick(MinecraftServer server) {
        return server.isSameThread() || runHere(server);
    }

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
