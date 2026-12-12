package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.LongPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class EntityChunkGateTest {
    private static final long EDGE = ChunkPos.pack(-1, -1);
    private static final long NEAR = ChunkPos.pack(-2, -1);
    private static final long MOVED = ChunkPos.pack(7, -1);
    private static final long MOVED_NEAR = ChunkPos.pack(6, -1);

    @Test
    void visitsKeepTheirFirstAnswersUntilTheNextRegionTask() {
        RegionGrid grid = new RegionGrid(3);
        Gate phase = gate(grid, EDGE);
        assertTrue(phase.permits(EDGE, key -> true));
        assertFalse(phase.permits(NEAR, key -> false));
        assertTrue(phase.permits(EDGE, EntityChunkGateTest::unexpectedRead));
        assertFalse(phase.permits(NEAR, EntityChunkGateTest::unexpectedRead));

        Gate next = gate(grid, EDGE);
        assertFalse(next.permits(EDGE, key -> false));
        assertTrue(next.permits(NEAR, key -> true));
    }

    @Test
    void movingAcrossCellsCannotAliasTheLowBitsOfAnOwnedChunk() {
        Gate phase = gate(new RegionGrid(3), EDGE);
        assertFalse(phase.permits(MOVED, key -> false));
        assertTrue(phase.permits(EDGE, key -> true));
        assertFalse(phase.permits(MOVED, EntityChunkGateTest::unexpectedRead));
        assertTrue(phase.permits(EDGE, EntityChunkGateTest::unexpectedRead));
    }

    @Test
    void widerGridKeepsFullCoordinatesInTheSameCell() {
        long first = ChunkPos.pack(1, 2);
        long second = ChunkPos.pack(9, 2);
        Gate phase = gate(new RegionGrid(4), first);
        assertTrue(phase.permits(first, key -> true));
        assertFalse(phase.permits(second, key -> false));
        assertTrue(phase.permits(first, EntityChunkGateTest::unexpectedRead));
        assertFalse(phase.permits(second, EntityChunkGateTest::unexpectedRead));
    }

    @Test
    void outerAnswerWinsAndPreservesNeighborWhenReadReenters() {
        for (boolean outer : new boolean[]{true, false}) {
            for (long target : new long[]{EDGE, MOVED}) {
                long near = target == EDGE ? NEAR : MOVED_NEAR;
                List<String> expected = reentrantReads(legacyGate(), target, near, outer);
                assertEquals(expected, reentrantReads(gate(new RegionGrid(3), EDGE), target, near, outer));
            }
        }
    }

    @Test
    void aFailedOuterReadLeavesCompletedNestedAnswersAndCanRetryAnUnansweredKey() {
        for (long target : new long[]{EDGE, MOVED}) {
            long near = target == EDGE ? NEAR : MOVED_NEAR;
            for (boolean nestedAlsoAnswersTarget : new boolean[]{false, true}) {
                List<String> expected = throwingReads(legacyGate(), target, near, nestedAlsoAnswersTarget);
                assertEquals(expected, throwingReads(gate(new RegionGrid(3), EDGE), target, near, nestedAlsoAnswersTarget));
            }
        }
    }

    private static List<String> reentrantReads(Gate gate, long target, long near, boolean outer) {
        List<String> trace = new ArrayList<>();
        boolean result = gate.permits(target, key -> {
            trace.add("outer " + key);
            boolean nested = gate.permits(target, answer(trace, "inner", !outer));
            boolean neighbor = gate.permits(near, answer(trace, "near", true));
            trace.add("nested answers " + nested + "/" + neighbor);
            return outer;
        });
        trace.add("outer answer " + result);
        trace.add("target after " + gate.permits(target, answer(trace, "target re-read", !outer)));
        trace.add("near after " + gate.permits(near, answer(trace, "near re-read", false)));
        return trace;
    }

    private static List<String> throwingReads(Gate gate, long target, long near, boolean nestedAlsoAnswersTarget) {
        List<String> trace = new ArrayList<>();
        var failure = new IllegalStateException("ticket read failed");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> gate.permits(target, key -> {
            trace.add("outer " + key);
            gate.permits(near, answer(trace, "near", true));
            if (nestedAlsoAnswersTarget) gate.permits(target, answer(trace, "inner", true));
            throw failure;
        })));
        trace.add("target after " + gate.permits(target, answer(trace, "retry", false)));
        trace.add("near after " + gate.permits(near, answer(trace, "near re-read", false)));
        return trace;
    }

    private static LongPredicate answer(List<String> trace, String label, boolean answer) {
        return key -> {
            trace.add(label + " " + key);
            return answer;
        };
    }

    private static boolean unexpectedRead(long key) {
        throw new AssertionError("ticket lookup repeated for " + key);
    }

    private static Gate gate(RegionGrid grid, long ownedChunk) {
        var memo = new EntityChunkGate(grid.shift, grid.keyFor(ownedChunk));
        return (packed, read) -> memo.permits(packed, grid.keyFor(packed), read);
    }

    private static Gate legacyGate() {
        var answers = new HashMap<Long, Boolean>();
        return (packed, read) -> {
            Boolean previous = answers.get(packed);
            if (previous != null) return previous;
            boolean result = read.test(packed);
            answers.put(packed, result);
            return result;
        };
    }

    @FunctionalInterface
    private interface Gate {
        boolean permits(long packed, LongPredicate read);
    }
}
