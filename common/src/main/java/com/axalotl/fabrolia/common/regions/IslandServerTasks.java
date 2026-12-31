package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;

import java.util.concurrent.CompletableFuture;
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
        // A chained stage can be joined in the same tick as the initial submission.
        return command instanceof CompletableFuture.AsynchronousCompletionTask
                && command.getClass().getNestHost() == CompletableFuture.class;
    }

    public static void run(Runnable task) {
        call(() -> {
            task.run();
            return null;
        });
    }

    public static <T> T call(Supplier<T> task) {
        return ModMobTurn.route(null) ? IslandMainCall.exact("mob server task", task, () -> callHere(task)) : callHere(task);
    }

    private static <T> T callHere(Supplier<T> task) {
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
}
