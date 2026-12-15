package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Audit C-09: the region path clears the islands' ServerCore random-tick snapshots. */
final class ServerCoreSnapshotClearTest {

    @Test
    void regionPathClearsTheServerCoreSnapshotBeforeReturning() throws Exception {
        String text = TestSources.fabroliaSource("common/mixin/server/ServerChunkCacheMixin.java");
        int gate = text.indexOf("if (!fabrolia$servercoreRandomTickDistanceAffectsRandomTicks()) {");
        int clear = text.indexOf("fabrolia$publishIslandRandomTickSnapshots(List.of());", gate);
        int positions = text.indexOf("forEachEntityTickingChunk(", clear);
        assertTrue(gate >= 0 && clear > gate && positions > clear);
    }
}
