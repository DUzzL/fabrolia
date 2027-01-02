package com.axalotl.fabrolia.common.regions;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.FunctionInstantiationException;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Phaser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Model tests for candidate staging and exact live-generation activation. */
final class FunctionReloadTransactionTest {

    @AfterEach
    void clearActiveGeneration() {
        FunctionAnalyzer.clear();
    }

    @Test
    void abandonedCandidateCannotOverwriteTheActiveGeneration() {
        Identifier oldId = Identifier.parse("fabrolia_test:old");
        Identifier newId = Identifier.parse("fabrolia_test:new");
        CommandFunction<CommandSourceStack> oldFunction = function(oldId);
        CommandFunction<CommandSourceStack> newFunction = function(newId);

        FunctionAnalyzer.ReloadStage oldStage = FunctionAnalyzer.beginReload();
        FunctionAnalyzer.analyzeInto(
                oldStage, oldId, oldFunction, List.of("setblock ~ ~ ~ stone"));
        FunctionAnalyzer.activateInitial(FunctionAnalyzer.seal(
                oldStage, Map.of(oldId, oldFunction)), FunctionPlan.EMPTY);

        FunctionAnalyzer.ReloadStage abandoned = FunctionAnalyzer.beginReload();
        FunctionAnalyzer.analyzeInto(
                abandoned, newId, newFunction, List.of("setblock ~ ~ ~ dirt"));

        assertEquals(FunctionAnalyzer.Kind.PURE_LOCAL_REL,
                FunctionAnalyzer.analysisOf(oldId).kind());
        assertNull(FunctionAnalyzer.analysisOf(newId),
                "staging alone must never mutate the active generation");
    }

    @Test
    void sealKeepsOnlyTheExactFunctionObjectVanillaApplied() {
        Identifier id = Identifier.parse("fabrolia_test:identity");
        CommandFunction<CommandSourceStack> staged = function(id);
        CommandFunction<CommandSourceStack> replacement = function(id);
        FunctionAnalyzer.ReloadStage stage = FunctionAnalyzer.beginReload();
        FunctionAnalyzer.analyzeInto(
                stage, id, staged, List.of("setblock ~ ~ ~ stone"));

        FunctionAnalyzer.activateInitial(FunctionAnalyzer.seal(
                stage, Map.of(id, replacement)), FunctionPlan.EMPTY);

        assertNull(FunctionAnalyzer.analysisOf(id),
                "same id with a different returned object must fail closed");
    }

    @Test
    void analyzerFailureCrossesVanillasPerFunctionOmissionAsTheSameThrowable() {
        FunctionAnalyzer.ReloadStage stage = FunctionAnalyzer.beginReload();
        AssertionError exact = new AssertionError("exact analyzer failure");
        FunctionAnalyzer.recordFailure(stage, exact);

        Throwable observed = assertThrows(Throwable.class,
                () -> FunctionAnalyzer.seal(stage, Map.of()));

        assertSame(exact, observed);
    }

    @Test
    void failedVanillaReplacementDoesNotActivateCandidateMetadata() {
        Identifier oldId = Identifier.parse("fabrolia_test:old_commit");
        Identifier newId = Identifier.parse("fabrolia_test:new_commit");
        FunctionAnalyzer.Prepared oldPrepared = prepared(
                oldId, function(oldId), "setblock ~ ~ ~ stone");
        FunctionAnalyzer.Prepared newPrepared = prepared(
                newId, function(newId), "setblock ~ ~ ~ dirt");
        FunctionAnalyzer.activateInitial(oldPrepared, FunctionPlan.EMPTY);
        FunctionPlan newPlan = new FunctionPlan(List.of(), Map.of(),
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()),
                java.util.Set.of(), List.of("candidate plan"));
        IllegalStateException exact = new IllegalStateException("vanilla replace failed");

        Throwable observed = assertThrows(Throwable.class,
                () -> FunctionAnalyzer.replaceAndActivate(newPrepared, newPlan, () -> {
                    throw exact;
                }));

        assertSame(exact, observed);
        assertEquals(FunctionAnalyzer.Kind.PURE_LOCAL_REL,
                FunctionAnalyzer.analysisOf(oldId).kind());
        assertNull(FunctionAnalyzer.analysisOf(newId));
        assertSame(FunctionPlan.EMPTY, FunctionAnalyzer.plan(),
                "a failed library swap must not publish the candidate plan");
    }

    @Test
    void overlappingPreparationExecutorsKeepTheirExactReloadStage() {
        FunctionAnalyzer.ReloadStage first = FunctionAnalyzer.beginReload();
        FunctionAnalyzer.ReloadStage second = FunctionAnalyzer.beginReload();
        Phaser overlap = new Phaser(3);

        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Executor firstExecutor =
                    FunctionAnalyzer.scopedReloadExecutor(first, workers);
            Executor secondExecutor =
                    FunctionAnalyzer.scopedReloadExecutor(second, workers);
            CompletableFuture<FunctionAnalyzer.ReloadStage> firstObserved =
                    CompletableFuture.supplyAsync(() -> {
                        overlap.arriveAndAwaitAdvance();
                        return FunctionAnalyzer.currentReloadStage();
                    }, firstExecutor);
            CompletableFuture<FunctionAnalyzer.ReloadStage> secondObserved =
                    CompletableFuture.supplyAsync(() -> {
                        overlap.arriveAndAwaitAdvance();
                        return FunctionAnalyzer.currentReloadStage();
                    }, secondExecutor);

            overlap.arriveAndAwaitAdvance();

            assertSame(first, firstObserved.join());
            assertSame(second, secondObserved.join());
        }
    }

    @Test
    void cloneDestinationExtentCannotAcquireALocalFunctionProof() {
        // All three written coordinates fit in one cell, but the translated
        // two-block destination extends beyond its final block.
        assertEquals(FunctionAnalyzer.Kind.ROUTED, FunctionAnalyzer.analyze(List.of(
                "clone 0 64 0 1 64 0 127 64 0")).kind());
        assertEquals(FunctionAnalyzer.Kind.ROUTED, FunctionAnalyzer.analyze(List.of(
                "clone ~ ~ ~ ~1 ~ ~ ~63 ~ ~")).kind());
    }

    @Test
    void aSecondPlanStillKnowsTheTextOfMacros() {
        Identifier id = Identifier.parse("fabrolia_test:macro");
        CommandFunction<CommandSourceStack> macro = function(id);
        FunctionAnalyzer.Prepared prepared = prepared(id, macro, "$tag @s add $(tag)");

        assertEquals(List.of("$tag @s add $(tag)"), prepared.takeIrs(Map.of(id, macro)).get(id).text());
        assertEquals(List.of("$tag @s add $(tag)"), prepared.takeIrs(Map.of(id, macro)).get(id).text());
    }

    private static FunctionAnalyzer.Prepared prepared(
            Identifier id, CommandFunction<CommandSourceStack> function, String line) {
        FunctionAnalyzer.ReloadStage stage = FunctionAnalyzer.beginReload();
        FunctionAnalyzer.analyzeInto(stage, id, function, List.of(line));
        return FunctionAnalyzer.seal(stage, Map.of(id, function));
    }

    private static CommandFunction<CommandSourceStack> function(Identifier id) {
        return new CommandFunction<>() {
            @Override
            public Identifier id() {
                return id;
            }

            @Override
            public InstantiatedFunction<CommandSourceStack> instantiate(CompoundTag arguments)
                    throws FunctionInstantiationException {
                return null;
            }
        };
    }
}
