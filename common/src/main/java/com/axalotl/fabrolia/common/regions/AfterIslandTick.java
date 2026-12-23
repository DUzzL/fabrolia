package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lets the work of another thread wait until the tick in which an island is now is over.
 *
 * <p>C2ME saves an unloaded chunk and takes it apart on the server thread, without the claim of the chunk's island
 * (vanilla's way takes it, see {@code ChunkMapMixin}). A tick that starts after the chunk left the full status does
 * not find it any more. But the tick that ran at that moment can still be in the middle of a hopper's transfer, if
 * the system stops its thread for a while, and the saved chunk would hold only one half of the transfer.
 *
 * <p>Nobody may depend on this wait. The island itself can ask for the same chunk again: then its tick ends the wait
 * ({@link #whileWaitingForChunk}). And the server thread can need the chunk for work that the island waits for; for
 * this there is the limit.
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
