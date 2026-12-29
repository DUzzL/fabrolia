package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.testsupport.TestSources.commonRegionsSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.fabroliaSourceOrThrow;
import static com.axalotl.fabrolia.common.testsupport.TestSources.occurrences;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * On macOS every {@code System.nanoTime()} CASes one JVM-wide word, so island workers that
 * read the clock for every entity stall each other. The per-entity paths read it only where
 * a measurement needs it.
 */
class EntityTickClockWiringTest {

    @Test
    void theGuardedEntityTickReadsTheClockOnlyWhileRecording() throws Exception {
        String processor = fabroliaSourceOrThrow("common/ParallelProcessor.java");
        String guarded = section(processor, "private static void tickVanillaGuarded(",
                "private static final Runnable NO_METRIC_COMMIT");
        assertEquals(2, occurrences(guarded, "System.nanoTime()"));
        int recording = guarded.indexOf("TickStats.Recording recording = TickStats.currentRecording();");
        int start = guarded.indexOf("long start = recording == null ? 0L : System.nanoTime();");
        int body = guarded.indexOf("guardedBody.run();");
        int metric = guarded.indexOf("if (recording != null && TickStats.currentRecording() == recording) {");
        int end = guarded.indexOf("System.nanoTime() - start", metric);
        assertTrue(recording >= 0 && start > recording && body > start && metric > body
                        && end > metric,
                "only a recording entity tick reads the clock, before and after its body");
    }

    @Test
    void theIslandEntityPassReadsTheClockOncePerRegionChange() throws Exception {
        String server = commonRegionsSource("RegionizedServer.java");
        String pass = section(server, "for (int i = 0, n = visits.size; i < n; i++) {",
                "RegionTickHooks.firePost(phase.region)");
        assertEquals(2, occurrences(pass, "System.nanoTime()"));
        int change = pass.indexOf("if (phase != timed) {");
        int read = pass.indexOf("long now = System.nanoTime();");
        int close = pass.indexOf("if (timed != null) timed.nanos += now - mark;");
        int tick = pass.indexOf("tickOne(phase.region, entity, level, tickRate, readTickingRange, phase.gate);");
        int last = pass.indexOf("if (timed != null) timed.nanos += System.nanoTime() - mark;");
        assertTrue(change >= 0 && read > change && close > read && tick > close && last > tick,
                "a region's time is closed when the next region's first entity starts and after the pass");
    }
}
