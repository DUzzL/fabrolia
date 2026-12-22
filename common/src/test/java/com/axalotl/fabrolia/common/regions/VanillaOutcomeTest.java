package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.RunningOnDifferentThreadException;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What a listener of another mod throws leaves Fabrolia's wrappers as a value, and vanilla's caller gets it. */
class VanillaOutcomeTest {

    private static StackTraceElement frame(String owner, String method) {
        return new StackTraceElement(owner, method, owner + ".java", 1);
    }

    private static <E extends Exception> E raisedIn(String owner, E failure) {
        failure.setStackTrace(new StackTraceElement[] {
                frame(owner, "onEvent"), frame("net.minecraft.server.level.ServerPlayer", "die")});
        return failure;
    }

    @Test
    void aNormalBodyReturnsItsResult() {
        VanillaOutcome<String> outcome = new VanillaOutcome<>();
        outcome.run(() -> "result");
        assertNull(outcome.failure());
        assertEquals("result", outcome.get());
        assertEquals(3, VanillaOutcome.callIfHealthy(() -> 3));
    }

    @Test
    void anotherModsExceptionPassesTheSuccessGateWithoutEndingTheServer() {
        IllegalStateException bug = raisedIn("some.mod.Listener", new IllegalStateException("bug"));
        assertSame(bug, assertThrows(IllegalStateException.class, () -> VanillaOutcome.runIfHealthy(() -> {
            throw bug;
        })));
        assertNull(RegionScheduler.workerFailureOrNull(), "no fatal failure was selected");
        assertDoesNotThrow(RegionScheduler::throwWorkerFailureIfAny);
    }

    @Test
    void theWrapperOfAWrapperKeepsTheSameException() {
        IllegalStateException bug = raisedIn("some.mod.Listener", new IllegalStateException("bug"));
        VanillaOutcome<Void> outer = new VanillaOutcome<>();
        outer.run(() -> VanillaOutcome.runIfHealthy(() -> {
            throw bug;
        }));
        assertSame(bug, outer.failure());
        assertSame(bug, assertThrows(IllegalStateException.class, outer::get));
    }

    @Test
    void aCheckedExceptionThrownPastTheCompilerIsKeptToo() {
        IOException bug = raisedIn("some.mod.Listener", new IOException("disk"));
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        outcome.run(() -> FailStops.<RuntimeException>rethrow(bug));
        assertSame(bug, outcome.failure());
        assertSame(bug, assertThrows(IOException.class, outcome::get));
    }

    @Test
    void errorsAndFabroliasOwnFailuresReachTheWrapper() {
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        StackOverflowError error = new StackOverflowError();
        assertSame(error, assertThrows(StackOverflowError.class, () -> outcome.run(() -> {
            throw error;
        })));
        IllegalStateException own = raisedIn("com.axalotl.fabrolia.common.regions.IslandCommands",
                new IllegalStateException("claim lost"));
        assertSame(own, assertThrows(IllegalStateException.class, () -> outcome.run(() -> {
            throw own;
        })));
        assertSame(RunningOnDifferentThreadException.RUNNING_ON_DIFFERENT_THREAD,
                assertThrows(RunningOnDifferentThreadException.class, () -> outcome.run(() -> {
                    throw RunningOnDifferentThreadException.RUNNING_ON_DIFFERENT_THREAD;
                })));
        assertNull(outcome.failure());
    }
}
