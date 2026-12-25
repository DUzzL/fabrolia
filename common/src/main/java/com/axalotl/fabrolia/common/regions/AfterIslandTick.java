package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lets another thread wait until an island's current tick ends. C2ME unloads and saves chunks on the
 * server thread without taking the island claim; waiting avoids saving a half-applied hopper transfer.
 * Best-effort only: the island ends the wait if it requests a chunk ({@link #whileWaitingForChunk}),
 * and the timeout bounds waiting when Main needs the chunk for work the island awaits.
 */
public final class AfterIslandTick {

    private static final long LIMIT_MILLIS = 50;

    private final Queue<CompletableFuture<Void>> waiting = new ConcurrentLinkedQueue<>();

    /** Any thread. {@code null} if no island is in a tick at this chunk. */
    public static @Nullable CompletableFuture<Void> at(ServerLevel level, long chunkKey) {
        RegionizedServer runtime = RegionScheduler.publishedForLevel(level);
        IslandRegistry.PIsland island =
                runtime == null || !runtime.asyncActive ? null : runtime.islandOwnerOfChunk(chunkKey);
        if (island == null) return null;
        // Without a holder the island is between two slices of its tick.
        Thread holder = island.claimHolder;
        if (holder != null && !(holder instanceof RegionWorkerThread)) return null;
        CompletableFuture<Void> end = island.afterTick.whenOver(island.unitClaim);
        return end == null ? null : end.completeOnTimeout(null, LIMIT_MILLIS, TimeUnit.MILLISECONDS);
    }

    /** The current thread waits for a chunk in the tick of its island, so it is in the middle of nothing else. */
    static void whileWaitingForChunk() {
        IslandRegistry.PIsland island = IslandMainCall.runningIsland();
        if (island != null) island.afterTick.end();
    }

    @Nullable CompletableFuture<Void> whenOver(AtomicBoolean unitClaim) {
        if (!unitClaim.get()) return null;
        CompletableFuture<Void> end = new CompletableFuture<>();
        waiting.add(end);
        if (!unitClaim.get()) end();
        return end;
    }

    /** The tick has let the claim go. What waits for it runs on a thread of its own, never on this one. */
    void end() {
        CompletableFuture<Void> end;
        while ((end = waiting.poll()) != null) end.completeAsync(() -> null);
    }
}
