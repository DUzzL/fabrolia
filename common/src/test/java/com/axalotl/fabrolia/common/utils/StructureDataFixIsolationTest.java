package com.axalotl.fabrolia.common.utils;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.datafixers.DSL;
import com.mojang.datafixers.DataFixer;
import com.mojang.datafixers.DataFixerBuilder;
import com.mojang.datafixers.schemas.Schema;
import com.mojang.serialization.Dynamic;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StructureDataFixIsolationTest {
    private static final DataFixer RAW_FIXER = new DataFixerBuilder(2).build().fixer();
    private static DataFixer vanillaFixer;

    @BeforeAll
    static void loadVanillaFixer() {
        SharedConstants.tryDetectVersion();
        vanillaFixer = DataFixers.getDataFixer();
    }

    @Test
    void pendingRewriteWaitDoesNotHelpAChunkThatDependsOnTheOuterConversion() throws Exception {
        ForkJoinPool pool = oneWorkerPool(ignored -> true);
        var caller = new AtomicReference<Thread>();
        var entered = new CountDownLatch(1);
        var pendingRewrite = new CompletableFuture<Dynamic<Tag>>();
        var outerFinished = new CompletableFuture<Void>();
        var nestedEarly = new AtomicBoolean();
        var nestedFinished = new CompletableFuture<Void>();
        Dynamic<Tag> result = new Dynamic<>(NbtOps.INSTANCE, grassStructure("minecraft:short_grass"));

        try {
            var conversion = pool.submit(() -> {
                caller.set(Thread.currentThread());
                CompletableFuture.runAsync(() -> {
                    nestedEarly.set(!outerFinished.isDone());
                    outerFinished.join();
                    nestedFinished.complete(null);
                }, pool);
                try {
                    return legacyUpdate(args -> {
                        entered.countDown();
                        return pendingRewrite.join();
                    });
                } finally {
                    outerFinished.complete(null);
                }
            });
            assertTrue(entered.await(3, SECONDS), "conversion never reached the pending rewrite");
            awaitParked(caller.get());
            pendingRewrite.complete(result);
            assertSame(result, conversion.get(3, SECONDS));
            nestedFinished.get(3, SECONDS);
            assertFalse(nestedEarly.get(), "the suspended caller helped a chunk waiting for its own conversion");
        } finally {
            pendingRewrite.complete(result);
            outerFinished.complete(null);
            pool.shutdownNow();
        }
    }

    @Test
    void realLegacyUpgradePreservesUnchangedTemplateData() throws Exception {
        var source = grassStructure("minecraft:grass");
        ForkJoinPool pool = oneWorkerPool(ignored -> true);
        try {
            var output = pool.submit(() -> StructureDataFixIsolation.update(vanillaFixer, References.STRUCTURE,
                    new Dynamic<Tag>(NbtOps.INSTANCE, source), 3691, 3692, StructureDataFixIsolationTest::vanillaUpdate));
            assertEquals(grassStructure("minecraft:short_grass"), output.get(3, SECONDS).getValue());
            assertEquals(grassStructure("minecraft:grass"), source);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void currentFutureAndNonVanillaFixersKeepTheCallersThread() throws Exception {
        var wrapper = new DataFixer() {
            @Override
            public <T> Dynamic<T> update(DSL.TypeReference type, Dynamic<T> input, int fromVersion, int toVersion) {
                return RAW_FIXER.update(type, input, fromVersion, toVersion);
            }

            @Override
            public Schema getSchema(int versionKey) {
                return RAW_FIXER.getSchema(versionKey);
            }
        };
        ForkJoinPool pool = oneWorkerPool(ignored -> true);
        try {
            pool.submit(() -> {
                Thread caller = Thread.currentThread();
                Dynamic<Tag> tag = new Dynamic<>(NbtOps.INSTANCE, new CompoundTag());
                Operation<Dynamic<Tag>> onCaller = args -> {
                    assertSame(caller, Thread.currentThread());
                    return tag;
                };
                assertSame(tag, StructureDataFixIsolation.update(vanillaFixer, References.STRUCTURE, tag, 2, 2, onCaller));
                assertSame(tag, StructureDataFixIsolation.update(vanillaFixer, References.STRUCTURE, tag, 3, 2, onCaller));
                assertSame(tag, StructureDataFixIsolation.update(vanillaFixer, References.CHUNK, tag, 1, 2, onCaller));
                assertSame(tag, StructureDataFixIsolation.update(RAW_FIXER, References.STRUCTURE, tag, 1, 2, onCaller));
                assertSame(tag, StructureDataFixIsolation.update(wrapper, References.STRUCTURE, tag, 1, 2, onCaller));
            }).get(3, SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void interruptedCallerStillObservesTheOriginalFailureWhenCompensationIsRefused() throws Exception {
        ForkJoinPool pool = oneWorkerPool(null);
        var caller = new AtomicReference<Thread>();
        var entered = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        var failure = new IllegalStateException("structure conversion failed");
        try {
            var conversion = pool.submit(() -> {
                caller.set(Thread.currentThread());
                try {
                    assertSame(failure, assertThrows(IllegalStateException.class, () -> legacyUpdate(args -> {
                        entered.countDown();
                        release.join();
                        throw failure;
                    })));
                    assertTrue(Thread.currentThread().isInterrupted());
                } finally {
                    Thread.interrupted();
                }
            });
            assertTrue(entered.await(3, SECONDS), "conversion never entered the failing update");
            awaitParked(caller.get());
            caller.get().interrupt();
            release.complete(null);
            conversion.get(3, SECONDS);
        } finally {
            release.complete(null);
            pool.shutdownNow();
        }
    }

    private static Dynamic<Tag> legacyUpdate(Operation<Dynamic<Tag>> original) {
        return StructureDataFixIsolation.update(vanillaFixer, References.STRUCTURE,
                new Dynamic<>(NbtOps.INSTANCE, new CompoundTag()), 1, 2, original);
    }

    @SuppressWarnings("unchecked")
    private static Dynamic<Tag> vanillaUpdate(Object... args) {
        return ((DataFixer) args[0]).update((DSL.TypeReference) args[1], (Dynamic<Tag>) args[2],
                (int) args[3], (int) args[4]);
    }

    private static CompoundTag grassStructure(String blockName) {
        var state = new CompoundTag();
        state.putString("Name", blockName);
        var palette = new ListTag();
        palette.add(state);
        var tag = new CompoundTag();
        tag.put("palette", palette);
        tag.putString("PackMetadata", "kept through conversion");
        return tag;
    }

    private static ForkJoinPool oneWorkerPool(Predicate<? super ForkJoinPool> saturate) {
        return new ForkJoinPool(1, ForkJoinPool.defaultForkJoinWorkerThreadFactory, null, true,
                1, 1, 1, saturate, 1, SECONDS);
    }

    private static void awaitParked(Thread caller) {
        long deadline = System.nanoTime() + SECONDS.toNanos(3);
        while (caller.getState() != Thread.State.WAITING && System.nanoTime() - deadline < 0) {
            LockSupport.parkNanos(MILLISECONDS.toNanos(1));
        }
        assertEquals(Thread.State.WAITING, caller.getState(), "caller did not wait for its conversion");
    }
}
