package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Delays light synchronization until the current tick ends. A chunk request or timeout can wake this
 * wait early to break a cycle; only {@link #tryTeardown} admits the actual save and unload on Main.
 */
public final class AfterIslandTick {

    private static final long LIMIT_MILLIS = 50;

    private Queue<CompletableFuture<Void>> waiting;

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
        if (island != null) island.afterTick.end(null);
    }

    synchronized @Nullable CompletableFuture<Void> whenOver(AtomicBoolean unitClaim) {
        if (!unitClaim.get()) return null;
        if (waiting == null) waiting = new ArrayDeque<>();
        CompletableFuture<Void> end = new CompletableFuture<>();
        waiting.add(end);
        return end;
    }

    /** Detach before a successor can register; never run continuations under the monitor. */
    void end(@Nullable AtomicBoolean release) {
        Queue<CompletableFuture<Void>> batch;
        synchronized (this) {
            batch = waiting;
            waiting = null;
            if (release != null) release.set(false);
        }
        if (batch != null) {
            for (var end : batch) end.completeAsync(() -> null);
        }
    }

    /** C2ME's final cancellable Main callback runs the snapshot and teardown synchronously. */
    public static boolean tryTeardown(ServerLevel level, long chunkKey, Runnable body,
                                      Consumer<Throwable> onClaimFailure) {
        RegionizedServer runtime = RegionScheduler.publishedForLevel(level);
        IslandRegistry.PIsland owner = runtime == null || !runtime.asyncActive ? null : runtime.islandOwnerOfChunk(chunkKey);
        boolean take = owner != null && !runtime.currentThreadHoldsAllClaims()
                && !IslandCommands.mainHolds(owner) && !IslandCommands.mainFenceOwns(owner);
        if (take) {
            try {
                if (!IslandCommands.tryMainClaim(owner, "C2ME unload")) return false;
            } catch (Throwable failure) {
                // Completion has not entered; retire FlowSched's observer before the fatal escapes.
                try {
                    onClaimFailure.accept(failure);
                } catch (Throwable notification) {
                    FailStops.mergeFailure(failure, notification);
                }
                throw failure;
            }
        }
        try {
            // The previous light wait may predate the last unit's changes.
            if (OwedLight.tellOfChunk(level, chunkKey)) return false;
            body.run();
            return true;
        } finally {
            if (take) IslandCommands.mainRelease(owner);
        }
    }
}
