package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Design 11: Main transfers every queued island block event of one pass under a single hold of
 * the level's block-event lock, so a concurrently running unit of the receiving island takes all
 * of them or none (vanilla runs them in one runBlockEvents call). Ownerless events still leave the
 * shared queue, and the dedup set, one at a time just before they run.
 */
class BlockEventTransferAtomicityWiringTest {
    private static String section() throws Exception {
        String src = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/IslandBlockEvents.java"));
        int start = src.indexOf("private static void runPartitionedBatched(");
        int end = src.indexOf("static void runIslandEvents(", start);
        assertTrue(start >= 0 && end > start);
        return src.substring(start, end);
    }

    @Test
    void theBatchedTransferRunsOnlyWithTheFeatureOn() throws Exception {
        String src = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/IslandBlockEvents.java"));
        int entered = src.indexOf("private static void runPartitionedEntered(");
        int gate = src.indexOf("if (OrderIds.ENABLED) {", entered);
        int batched = src.indexOf("runPartitionedBatched(level, rs);", gate);
        int base = src.indexOf("runPartitionedPerEvent(level, rs);", batched);
        assertTrue(entered >= 0 && gate > entered && batched > gate && base > batched,
                "feature off keeps the base per-event transfer");
    }

    @Test
    void everyIslandEventOfAPassMovesUnderOneLockHold() throws Exception {
        String s = section();
        int lock = s.indexOf("synchronized (lock) {");
        int scan = s.indexOf("while (it.hasNext())", lock);
        int stash = s.indexOf("owner.stashBlockEvent(queued", scan);
        int take = s.indexOf("ev = set.removeFirst();", stash);
        int identity = s.indexOf("pendingBlockEventIdentities().remove(ev)", take);
        int run = s.indexOf("level.doBlockEvent(ev)", identity);
        assertTrue(lock >= 0 && scan > lock && stash > scan && take > stash && identity > take && run > identity,
                "scan and stash all island events, then take one ownerless event, inside one lock hold");
        assertEquals(1, s.split("synchronized \\(lock\\)", -1).length - 1, "one lock hold per pass");
    }
}
