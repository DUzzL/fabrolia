package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Delays light synchronization until the current tick ends. A chunk request or timeout can wake this
 * wait early to break a cycle; only a real claim release wakes a waiting teardown.
 */
public final class AfterIslandTick {

    private static final long LIMIT_MILLIS = 50;

    private Queue<CompletableFuture<Void>> waiting;
    private ArrayDeque<Teardown> teardowns;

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

    private synchronized boolean afterRelease(AtomicBoolean claim, Teardown task) {
        if (!claim.get()) return false;
        if (teardowns == null) teardowns = new ArrayDeque<>();
        teardowns.addLast(task);
        return true;
    }

    /** Detach before a successor can register; never run continuations under the monitor. */
    void end(@Nullable AtomicBoolean release) {
        Queue<CompletableFuture<Void>> batch;
        ArrayDeque<Teardown> ready = null;
        synchronized (this) {
            batch = waiting;
            waiting = null;
            if (release != null) {
                ready = teardowns;
                teardowns = null;
                release.set(false);
            }
        }
        if (ready != null) Teardown.resume(ready);
        if (batch != null) {
            for (var end : batch) end.completeAsync(() -> null);
        }
    }

    public interface Cancellation {
        void fabrolia$wakeOnCancellation(@Nullable Runnable wake);
    }

    /** Retain the original FlowSched operation, not a new downgrade for the same target. */
    public static void teardown(ServerLevel level, long chunk, Cancellation token, BooleanSupplier cancelled,
                                Runnable body, Consumer<Throwable> fail) {
        new Teardown(level, chunk, token, cancelled, body, fail, level.getChunkSource().mainThreadProcessor::schedule).run();
    }

    static final class Teardown implements Runnable {
        private final ServerLevel level;
        private final long chunk;
        private final Cancellation token;
        private final BooleanSupplier cancelled;
        private final Runnable body;
        private final Consumer<Throwable> fail;
        private final Executor main;
        private boolean watching;
        private boolean finished;
        private volatile boolean needsBarrier;
        private IslandRegistry tracking;
        private ArrayDeque<Teardown> followers;

        Teardown(ServerLevel level, long chunk, Cancellation token, BooleanSupplier cancelled,
                 Runnable body, Consumer<Throwable> fail, Executor main) {
            this.level = level;
            this.chunk = chunk;
            this.token = token;
            this.cancelled = cancelled;
            this.body = body;
            this.fail = fail;
            this.main = main;
        }

        private void post() {
            main.execute(this);
        }

        private static void resume(ArrayDeque<Teardown> queue) {
            var head = queue.removeFirst();
            head.main.execute(() -> {
                if (head.followers == null) head.followers = queue;
                else head.followers.addAll(queue);
                if (head.finished) head.advance();
                else head.run();
            });
        }

        private void advance() {
            var next = followers;
            followers = null;
            if (next != null && !next.isEmpty()) resume(next);
        }

        void lightSubmitted() {
            needsBarrier = true;
        }

        @Override public void run() {
            if (finished) return;
            try {
                if (watching && cancelIfRequested()) return;
                var runtime = RegionScheduler.publishedForLevel(level);
                var owner = runtime == null || !runtime.asyncActive ? null : runtime.islandOwnerOfChunk(chunk);
                boolean take = owner != null && !owner.retired && !runtime.currentThreadHoldsAllClaims()
                        && !IslandCommands.mainHolds(owner) && !IslandCommands.mainFenceOwns(owner);
                if (take && !IslandCommands.tryMainClaim(owner, "C2ME unload", this::awaitRelease)) return;
                try {
                    if (OwedLight.tellOfChunk(level, chunk) || needsBarrier || owner != null && tracking == null) {
                        watch();
                        if (!cancelIfRequested()) {
                            if (tracking == null && runtime != null) {
                                tracking = runtime.islandRegistry;
                                tracking.teardownLights.put(chunk, this);
                            }
                            needsBarrier = false;
                            level.getChunkSource().getLightEngine().waitForPendingTasks(ChunkPos.getX(chunk), ChunkPos.getZ(chunk))
                                    .whenComplete((lit, failure) -> {
                                        if (failure == null) post();
                                        else main.execute(() -> reject(failure));
                                    });
                        }
                    } else {
                        retire();
                        body.run();
                    }
                } finally {
                    if (take) IslandCommands.mainRelease(owner);
                }
            } catch (Throwable failure) {
                try {
                    reject(failure);
                } catch (Throwable notification) {
                    FailStops.mergeFailure(failure, notification);
                }
                IslandCommands.publishAndPropagate(failure);
            } finally {
                if (finished) advance();
            }
        }

        private void awaitRelease(IslandRegistry.PIsland busy) {
            needsBarrier = true;
            watch();
            if (cancelIfRequested()) return;
            if (!busy.afterTick.afterRelease(busy.unitClaim, this)) post();
        }

        private void watch() {
            if (!watching) {
                watching = true;
                token.fabrolia$wakeOnCancellation(() -> main.execute(this::cancelIfRequested));
            }
        }

        private boolean cancelIfRequested() {
            if (!finished && cancelled.getAsBoolean()) reject(new CancellationException());
            return finished;
        }

        private void retire() {
            finished = true;
            if (tracking != null) tracking.teardownLights.remove(chunk, this);
            if (watching) token.fabrolia$wakeOnCancellation(null);
        }

        private void reject(Throwable failure) {
            if (finished) return;
            retire();
            try {
                fail.accept(failure);
            } finally {
                advance();
            }
        }
    }
}
