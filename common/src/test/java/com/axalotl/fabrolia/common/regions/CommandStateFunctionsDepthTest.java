package com.axalotl.fabrolia.common.regions;

import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 c2 (review M3): the command-state analysis recurses nowhere and is linear in the call edges.
 * Before c2 a 20,000-deep call chain overflowed a 1 MB planner stack (the reload failed), and a chain
 * ending in a function that is not command state took one fixed-point pass per level.
 */
class CommandStateFunctionsDepthTest {

    /** Seconds on a slow, busy machine. One pass per level would be 10^10 function checks: minutes on a fast one. */
    private static final long LINEAR_MS = 30_000L;

    /** f0 -> f1 -> ... -> f(n-1); the last one writes storage, so every verdict needs the closure. */
    private static LinkedHashMap<Identifier, FunctionIR.Function> chain(String prefix, int n, String last) {
        LinkedHashMap<Identifier, FunctionIR.Function> pack = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            Identifier id = Identifier.parse("t:" + prefix + i);
            String line = i + 1 < n ? "function t:" + prefix + (i + 1) : last;
            pack.put(id, new FunctionIR.Function(id, false,
                    List.of(new FunctionIR.Line(1, "scoreboard players add #a o 1", List.of()),
                            new FunctionIR.Line(2, line, List.of()))));
        }
        return pack;
    }

    private static Map<Identifier, CommandStateFunctions.Verdict> onSmallStack(
            LinkedHashMap<Identifier, FunctionIR.Function> pack) throws InterruptedException {
        Object[] out = new Object[1];
        Thread t = new Thread(null, () -> {
            try {
                out[0] = CommandStateFunctions.compute(pack.keySet(), pack::get);
            } catch (Throwable e) {
                out[0] = e;
            }
        }, "planner-like", 1L << 20);
        t.start();
        t.join();
        if (out[0] instanceof Throwable e) throw new AssertionError("analysis failed", e);
        @SuppressWarnings("unchecked")
        Map<Identifier, CommandStateFunctions.Verdict> v = (Map<Identifier, CommandStateFunctions.Verdict>) out[0];
        return v;
    }

    @Test
    void aDeepAcyclicChainGetsItsVerdictOnAOneMegabyteStack() throws Exception {
        int n = 100_000;
        long t0 = System.nanoTime();
        Map<Identifier, CommandStateFunctions.Verdict> v =
                onSmallStack(chain("f", n, "data modify storage t:s p set value 1"));
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        CommandStateFunctions.Verdict root = v.get(Identifier.parse("t:f0"));
        assertTrue(root.ok(), root.reason());
        assertArrayEquals(new String[]{"#a"}, root.holders());
        assertArrayEquals(new String[]{"t:s"}, root.storages());
        assertEquals(1L, root.storageLines());
        assertTrue(ms < LINEAR_MS, "linear analysis, took " + ms + " ms");
    }

    @Test
    void aDeepChainEndingOutsideTheGrammarDropsEveryLevelInOnePass() throws Exception {
        int n = 100_000;
        long t0 = System.nanoTime();
        Map<Identifier, CommandStateFunctions.Verdict> v = onSmallStack(chain("g", n, "say hi"));
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals("L2:say", v.get(Identifier.parse("t:g" + (n - 1))).reason());
        assertEquals("calls t:g1", v.get(Identifier.parse("t:g0")).reason());
        for (CommandStateFunctions.Verdict x : v.values()) assertFalse(x.ok());
        assertTrue(ms < LINEAR_MS, "linear fixed point, took " + ms + " ms");
    }

    @Test
    void aDeepCycleIsOneComponent() throws Exception {
        int n = 50_000;
        LinkedHashMap<Identifier, FunctionIR.Function> pack = chain("c", n, "function t:c0");
        Map<Identifier, CommandStateFunctions.Verdict> v = onSmallStack(pack);
        assertTrue(v.get(Identifier.parse("t:c0")).ok(), "a cycle of score lines is command state");
        // The same cycle with a storage line anywhere in it is a storage loop for every member.
        LinkedHashMap<Identifier, FunctionIR.Function> withStorage = chain("d", n, "function t:d0");
        Identifier mid = Identifier.parse("t:d" + (n / 2));
        withStorage.put(mid, new FunctionIR.Function(mid, false,
                List.of(new FunctionIR.Line(1, "data modify storage t:s p set value 1", List.of()),
                        new FunctionIR.Line(2, "function t:d" + (n / 2 + 1), List.of()))));
        Map<Identifier, CommandStateFunctions.Verdict> w = onSmallStack(withStorage);
        assertEquals("storage-loop", w.get(Identifier.parse("t:d0")).reason());
        assertEquals("storage-loop", w.get(Identifier.parse("t:d" + (n - 1))).reason());
    }

    @Test
    void aClosureNamingMoreThanTheCapKeepsTheFence() {
        LinkedHashMap<Identifier, FunctionIR.Function> pack = new LinkedHashMap<>();
        int n = CommandStateFunctions.CLOSURE_CAP + 10;
        for (int i = 0; i < n; i++) {
            Identifier id = Identifier.parse("t:h" + i);
            String line = i + 1 < n ? "function t:h" + (i + 1) : "scoreboard players set #end o 0";
            pack.put(id, new FunctionIR.Function(id, false,
                    List.of(new FunctionIR.Line(1, "scoreboard players add #h" + i + " o 1", List.of()),
                            new FunctionIR.Line(2, line, List.of()))));
        }
        Map<Identifier, CommandStateFunctions.Verdict> v = CommandStateFunctions.compute(pack.keySet(), pack::get);
        assertEquals("closure-too-large", v.get(Identifier.parse("t:h0")).reason());
        CommandStateFunctions.Verdict tail = v.get(Identifier.parse("t:h" + (n - 1)));
        assertTrue(tail.ok());
        assertArrayEquals(new String[]{"#h" + (n - 1), "#end"}, tail.holders());
    }

    @Test
    void noVerdictsWithoutTheSwitchIsWiredInThePlanner() throws Exception {
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/FunctionPlanner.java"));
        assertTrue(src.contains("CommandState.FUNCTIONS_ENABLED\n                ? CommandStateFunctions.compute("),
                "the analysis runs only with the function switch on");
    }
}
