package com.axalotl.fabrolia.common.utils;

import com.mojang.datafixers.DSL;
import com.mojang.datafixers.RewriteResult;
import com.mojang.datafixers.TypeRewriteRule;
import com.mojang.datafixers.functions.PointFreeRule;
import com.mojang.datafixers.types.Type;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StructureDataFixIsolationTest {
    /**
     * The deadlock of world generation, with DataFixerUpper's own cache of pending rewrites: another
     * thread computes a nested rewrite, a worker computes the outer one and has to wait for it, and a
     * second upgrade that needs the outer rewrite is queued on that worker.
     */
    @Test
    void workerWaitingInAnUpgradeDoesNotStartAQueuedUpgradeOnTop() throws Exception {
        var nestedOwned = new CountDownLatch(1);
        var releaseNested = new CompletableFuture<Void>();
        var outerThread = new AtomicReference<Thread>();
        var queued = new AtomicReference<CompletableFuture<Void>>();
        TypeRewriteRule nested = rule(() -> {
            nestedOwned.countDown();
            releaseNested.join();
        });
        TypeRewriteRule outer = rule(() -> {
            outerThread.set(Thread.currentThread());
            DSL.intType().rewrite(nested, PointFreeRule.nop());
        });
        Supplier<Object> upgrade = () -> DSL.string().rewrite(outer, PointFreeRule.nop());
        ForkJoinPool pool = new ForkJoinPool(1, ForkJoinPool.defaultForkJoinWorkerThreadFactory, null, true);

        try {
            Thread.ofPlatform().daemon().start(() -> DSL.intType().rewrite(nested, PointFreeRule.nop()));
            assertTrue(nestedOwned.await(10, SECONDS));
            var first = CompletableFuture.supplyAsync(() -> {
                queued.set(CompletableFuture.runAsync(() -> StructureDataFixIsolation.offWorker(upgrade), pool));
                return StructureDataFixIsolation.offWorker(upgrade);
            }, pool);
            long deadline = System.nanoTime() + SECONDS.toNanos(10);
            while (outerThread.get() == null || outerThread.get().getState() != Thread.State.WAITING) {
                assertTrue(System.nanoTime() < deadline, "the upgrade never waited for the nested rewrite");
                Thread.onSpinWait();
            }

            releaseNested.complete(null);

            first.get(10, SECONDS);
            queued.get().get(10, SECONDS);
        } finally {
            releaseNested.complete(null);
            pool.shutdownNow();
        }
    }

    @Test
    void failedUpgradeReachesTheWorkerUnchanged() throws Exception {
        var failure = new IllegalStateException("broken structure");
        ForkJoinPool pool = new ForkJoinPool(1);
        try {
            pool.submit(() -> assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> StructureDataFixIsolation.offWorker(() -> {
                        throw failure;
                    })))).get(10, SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    /** Rewrite rules compare by identity, so each test run gets cache entries of its own. */
    private static TypeRewriteRule rule(Runnable whileRewriting) {
        return new TypeRewriteRule() {
            @Override
            public <A> Optional<RewriteResult<A, ?>> rewrite(Type<A> type) {
                whileRewriting.run();
                return Optional.empty();
            }
        };
    }
}
