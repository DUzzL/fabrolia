package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;

/** Source pins for command work published to Minecraft's raw Main queue. */
final class CommandMainPublicationFailStopWiringTest {


    @Test
    void wedgeDebugScheduleEntryAndReleasedDiagnosticAreSeparateStages()
            throws Exception {
        String source = TestSources.fabroliaSourceOrSkip("common/commands/RegionCommand.java");
        String command = section(source, "literal(\"wedgemain\")",
                "literal(\"softcutlate\")");
        int scheduleCut = command.indexOf("RegionScheduler.runSuccessBodyIfHealthy");
        int schedule = command.indexOf("server.schedule(new net.minecraft.server.TickTask(");
        int callback = command.indexOf("fabrolia$runWedgeMainTask(ms)", schedule);
        assertTrue(scheduleCut >= 0 && schedule > scheduleCut && callback > schedule,
                "the debug TickTask publication itself must refuse peer W");

        String task = section(source,
                "private static void fabrolia$runWedgeMainTask(int ms)",
                "// ------------------------------------------------------------------\n"
                        + "    // runtime toggle");
        int entry = task.indexOf("RegionScheduler.runSuccessBodyIfHealthy(() -> {");
        int park = task.indexOf("LockSupport.parkNanos", entry);
        int terminal = task.indexOf("RegionScheduler.runSuccessBodyIfHealthy", park);
        int released = task.indexOf("[wedgemain] released", terminal);
        assertTrue(entry >= 0 && park > entry && terminal > park && released > terminal,
                "peer W selected during the park must surface before the released diagnostic");
    }

    /**
     * The report of a recording comes from the server tick that ends it. The command used to
     * queue itself again and again until the recording was over; while Main waited for work,
     * that filled every idle moment with polling.
     */
    @Test
    void aRecordingReportsFromTheServerTickAndItsScanHasSeparateStages()
            throws Exception {
        String source = TestSources.fabroliaSourceOrSkip("common/commands/StatsCommand.java");

        String recording = section(source, "private static int startRecordingAndShow(",
                "private static void showGeneralStats(");
        assertTrue(recording.contains("RegionScheduler.callSuccessBooleanIfHealthy(() -> TickStats.startRecording("),
                "a recording may not start past a peer W");
        assertTrue(recording.contains("ticks, () -> showEntityStats(source, topCount, true, ticks))"),
                "the report is the recording's own end");
        assertFalse(recording.contains("server.execute("), "nothing may poll for the end of a recording");

        String tick = section(TestSources.fabroliaSourceOrSkip("common/mixin/server/MinecraftServerMixin.java"),
                "private void fabrolia$regionalPlayerServerPhase(", "\n    }\n");
        int levels = tick.indexOf("original.call(");
        int clock = tick.indexOf("RegionScheduler.runSuccessBodyIfHealthy(TickStats::endServerTick)", levels);
        assertTrue(levels >= 0 && clock > levels, "one completed server tick is one recorded tick");

        String entity = section(source, "private static void showEntityStats(", "\n}");
        int entityPublishCut = entity.indexOf("RegionScheduler.runSuccessBodyIfHealthy");
        int entityExecute = entity.indexOf("server.execute(", entityPublishCut);
        int scanEntry = entity.indexOf("private static void fabrolia$runEntityStatsTask(",
                entityExecute);
        int scanCut = entity.indexOf("RegionScheduler.runSuccessBodyIfHealthy(() -> {",
                scanEntry);
        int scan = entity.indexOf("server.getAllLevels().forEach", scanCut);
        int resetCut = entity.indexOf("RegionScheduler.runSuccessBodyIfHealthy",
                scan + 1);
        int reset = entity.indexOf("resetEntityTickStats()", resetCut);
        int replyCut = entity.indexOf("RegionScheduler.runSuccessBodyIfHealthy", reset + 1);
        // The reply is a system message: sendSuccess is dropped for players
        // while the sendCommandFeedback gamerule is off.
        int reply = entity.indexOf("source.sendSystemMessage", replyCut);
        assertTrue(entityPublishCut >= 0 && entityExecute > entityPublishCut
                        && scanEntry > entityExecute && scanCut > scanEntry && scan > scanCut
                        && resetCut > scan && reset > resetCut
                        && replyCut > reset && reply > replyCut,
                "scan, reset and reply must not collapse into one post-W continuation");
    }
}
