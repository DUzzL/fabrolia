package com.axalotl.fabrolia.common.utils;

import com.google.common.base.Throwables;
import com.google.common.util.concurrent.Uninterruptibles;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.FutureTask;
import java.util.function.Supplier;

/**
 * Keeps structure upgrades off ForkJoin workers. DataFixerUpper computes a type rewrite once and lets
 * every other thread join that future, and a worker that joins a future runs its own queued tasks
 * meanwhile. If such a task upgrades another structure, it can join a rewrite that the frame below it
 * on the same stack is computing, and then neither ever returns.
 */
public final class StructureDataFixIsolation {
    private StructureDataFixIsolation() {
    }

    public static <T> T offWorker(Supplier<T> upgrade) {
        if (!ForkJoinTask.inForkJoinPool()) {
            return upgrade.get();
        }
        FutureTask<T> task = new FutureTask<>(upgrade::get);
        Thread.ofVirtual().name("Fabrolia-Structure-DataFix").start(task);
        try {
            // FutureTask only parks. CompletableFuture's get and join would run queued tasks here.
            return Uninterruptibles.getUninterruptibly(task);
        } catch (ExecutionException failed) {
            Throwables.throwIfUnchecked(failed.getCause());
            throw new IllegalStateException(failed.getCause());
        }
    }
}
