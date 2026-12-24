package com.axalotl.fabrolia.common.utils;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.datafixers.DSL;
import com.mojang.datafixers.DataFixer;
import com.mojang.datafixers.DataFixerUpper;
import com.mojang.serialization.Dynamic;
import net.minecraft.nbt.NbtOps;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;

import static com.google.common.util.concurrent.Uninterruptibles.getUninterruptibly;

public final class StructureDataFixIsolation {
    private StructureDataFixIsolation() {
    }

    public static <T> Dynamic<T> update(DataFixer fixer, DSL.TypeReference type, Dynamic<T> input,
                                        int fromVersion, int toVersion, Operation<Dynamic<T>> original) {
        if (type != References.STRUCTURE || fromVersion >= toVersion || !ForkJoinTask.inForkJoinPool()
                || fixer.getClass() != DataFixerUpper.class || input.getOps() != NbtOps.INSTANCE
                || fixer != DataFixers.getDataFixer()) {
            return original.call(fixer, type, input, fromVersion, toVersion);
        }

        // DFU 11.0.22 joins pending type rewrites. A ForkJoin worker can help an unrelated chunk
        // while joining and reach a nested rewrite waiting for the outer call to unwind.
        // A virtual thread cannot help the chunk queue; the caller must also wait without helping.
        var task = new Conversion<>(() -> original.call(fixer, type, input, fromVersion, toVersion));
        Thread.ofVirtual().name("Fabrolia-Structure-DataFix").start(task);
        return task.awaitResult();
    }

    private static final class Conversion<T> extends FutureTask<T> implements ForkJoinPool.ManagedBlocker {
        // These are written and read only by the waiting caller; FutureTask publishes the conversion outcome.
        private boolean collected;
        private T result;
        private Throwable failure;

        Conversion(Callable<T> conversion) {
            super(conversion);
        }

        @Override
        public boolean isReleasable() {
            return isDone();
        }

        @Override
        public boolean block() {
            try {
                result = getUninterruptibly(this);
            } catch (ExecutionException exception) {
                failure = exception.getCause();
            }
            collected = true;
            return true;
        }

        T awaitResult() {
            try {
                ForkJoinPool.managedBlock(this);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (RejectedExecutionException saturated) {
                // Compensation can be refused. The conversion is already running outside that pool.
            }
            // An already completed task or a pool that refused to compensate didn't call block().
            if (!collected) {
                block();
            }
            if (failure instanceof RuntimeException exception) {
                throw exception;
            }
            if (failure instanceof Error error) {
                throw error;
            }
            if (failure != null) {
                throw new CompletionException(failure);
            }
            return result;
        }
    }
}
