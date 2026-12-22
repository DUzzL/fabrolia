package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.method;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Alternate Current's wire state is confined to the executing thread and to its level. */
final class PerThreadWireHandlersTest {

    /** Like a WireHandler: reaches its level, which reaches every handler of the level. */
    private static final class Level {
        final PerThreadWireHandlers<Handler> handlers =
                new PerThreadWireHandlers<>(new Handler(this), () -> new Handler(this));
    }

    private record Handler(Level level) {
    }

    @Test
    void eachThreadKeepsItsOwnHandlerPerLevel() throws Exception {
        Handler own = new Handler(null);
        PerThreadWireHandlers<Handler> first = new PerThreadWireHandlers<>(own, newHandler());
        PerThreadWireHandlers<Handler> second = new PerThreadWireHandlers<>(new Handler(null), newHandler());
        try (ExecutorService a = Executors.newSingleThreadExecutor();
             ExecutorService b = Executors.newSingleThreadExecutor()) {
            Handler onA = a.submit(first::current).get();
            Handler onB = b.submit(first::current).get();

            assertSame(own, first.current(), "the constructing thread keeps the level's handler");
            assertNotSame(own, onA);
            assertNotSame(own, onB);
            assertNotSame(onA, onB, "two islands never share cascade state");
            assertSame(onA, a.submit(first::current).get(), "a nested update joins its thread's cascade");
            assertNotSame(onA, a.submit(second::current).get(), "levels never share cascade state");
        }
    }

    @Test
    void switchingLevelsOnOneWorkerRestoresTheOuterCascade() throws Exception {
        try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
            Level first = new Level();
            Level second = new Level();
            Handler a = worker.submit(first.handlers::current).get();
            Handler b = worker.submit(second.handlers::current).get();
            assertSame(first, a.level());
            assertSame(second, b.level());
            assertSame(a, worker.submit(first.handlers::current).get());
        }
    }

    /** What the mixin relies on in the pinned artifact: a new entry point would bypass the isolation. */
    @Test
    void pinnedAlternateCurrentHasOnlyTheIsolatedEntryPoints() throws Exception {
        ClassNode handler = readClass("alternate/current/wire/WireHandler");
        Set<String> entryPoints = handler.methods.stream()
                .filter(method -> (method.access & Opcodes.ACC_PUBLIC) != 0 && !method.name.equals("<init>"))
                .map(method -> method.name)
                .collect(Collectors.toSet());
        assertEquals(Set.of("getConfig", "onWireUpdated", "onWireAdded", "onWireRemoved"), entryPoints);
        assertEquals(1, callCount(method(handler, "<init>"), "alternate/current/wire/Config", "forLevel"));

        long loadInstructions = 0;
        for (var instruction : method(readClass("alternate/current/wire/Config$Derived"), "load").instructions) {
            if (instruction.getOpcode() >= 0) loadInstructions++;
        }
        assertEquals(1, loadInstructions, "a per-thread handler must not reload the config file");
    }

    private static Supplier<Handler> newHandler() {
        // Records compare by value; the assertions above compare identity.
        return () -> new Handler(null);
    }
}
