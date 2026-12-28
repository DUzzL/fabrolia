package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 c2 (A): an island that is not overloaded runs at L = W. Two causes were found with the clock
 * trace of f11_dims_fresh (FIX11-IMPL.md): the birth label of every level after the overworld was one
 * tick ahead, and an island held for several ticks (an all-island fence) re-anchored its grid and lost
 * the ticks Main then caught up.
 */
class IslandClockAlignmentTest {
    private static final long MS = 1_000_000L;
    private static final long P = 50 * MS;

    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void frozenBirthInEveryDimensionLeavesTheFirstStepOnTheNextGameTick() throws Exception {
        TestDedicatedServer server = TestUnsafe.allocate(TestDedicatedServer.class);
        ServerTickRateManager rate = new ServerTickRateManager(server);
        TestUnsafe.set(MinecraftServer.class, server, "tickRateManager", rate);
        TestUnsafe.set(TickRateManager.class, rate, "isFrozen", true);
        rate.tick();
        ClockLevel level = TestUnsafe.allocate(ClockLevel.class);
        level.server = server;
        level.fabricatedGameTime = 100;
        for (ResourceKey<Level> dimension : List.of(Level.OVERWORLD, Level.NETHER, Level.END)) {
            level.key = dimension;
            IslandRegistry registry = new IslandRegistry();
            long lead = BirthClock.leadTicks(level);
            registry.applyRebuild(List.of(new RegionizedServer.Island(0,
                            new ArrayList<>(List.of(new Region(level, 0L))), 0L)),
                    level.getGameTime(), lead, BirthClock.firstDeadline(level, lead));
            assertEquals(101L, registry.byCell(0L).logicalTick + 1L,
                    () -> dimension.identifier() + ": first manual step after a frozen birth");
        }
    }

    private static final class ClockLevel extends TickDomainsProductionPathTest.TestLevel {
        MinecraftServer server;
        ResourceKey<Level> key;

        @Override public MinecraftServer getServer() { return server; }
        @Override public ResourceKey<Level> dimension() { return key; }
    }

    /** Label of an island born at a level head that reads {@code headGameTime}. */
    private static long label(long headGameTime, boolean overworld, long behind) {
        return headGameTime + BirthClock.lead(behind, P, overworld ? 0L : -1L);
    }

    @Test
    void theNetherIslandOfTheTraceIsLabelledOnW() {
        // Trace: nether head of Main tick 25 reads 25, Main 304.969 ms behind; Main then ran 26..32
        // back to back and 33 on schedule. The island's first unit (L0 + 1) runs now and its next one
        // in tick 33's slot, so L0 = 31 (c1: 32, the island stayed at L = W + 1).
        assertEquals(31L, label(25L, false, 304_969_000L));
    }

    @Test
    void theOverworldIslandOfTheTraceKeepsItsLabel() {
        // Trace: overworld head of Main tick 24 reads 23, Main 7.685 ms behind (tick 25 already due).
        assertEquals(24L, label(23L, true, 7_685_000L));
    }

    @Test
    void onScheduleTheFirstUnitRunsInTheCurrentTicksSlot() {
        // Main tick T = 100: the overworld head reads 99, later levels read 100. Label T - 1 = 99 in both.
        assertEquals(99L, label(99L, true, -40 * MS));
        assertEquals(99L, label(100L, false, -40 * MS));
    }

    @Test
    void aBacklogBeyondTheCapGetsTheOnScheduleLabel() {
        long behind = (BirthClock.MAX_LEAD + 5) * P;
        assertEquals(99L, label(99L, true, behind));
        assertEquals(99L, label(100L, false, behind));
    }

    @Test
    void aNewbornIslandsFirstUnitIsDueInMainsSlotOfItsTick() {
        long next = 10_000 * MS; // due time of Main tick T + 1
        // Overworld head of tick T = 24 reads 23, on schedule: L0 = 23, unit 24 due at due(24) = next - P.
        assertEquals(next - P, BirthClock.firstDeadline(next, P, 0L, false));
        // Nether head of tick T = 25 reads 25, 305 ms behind: lead 6, L0 = 31, unit 32 due at due(32) = next + 6P.
        assertEquals(next + 6 * P, BirthClock.firstDeadline(next, P, 6L, true));
        // Nether on schedule: lead -1, L0 = T - 1, unit T due at due(T) = next - P.
        assertEquals(next - P, BirthClock.firstDeadline(next, P, -1L, true));
    }

    @Test
    void anIslandBornBetweenTwoMainTicksStartsWithTheNextTick() throws Exception {
        // Main has run tick T = 100 and holds 101 for a queued Nether cohort: every level reads 100.
        // The newborn's first unit is 101: label 100 and deadline due(101) = nextTickTime, in every level.
        long next = 10_000 * MS;
        assertEquals(100L, 100L + BirthClock.lead(-10 * MS, P, 0L));
        assertEquals(next, BirthClock.firstDeadline(next, P, 0L, true));
        String clock = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/BirthClock.java"));
        assertTrue(clock.contains("leadTicks(level.getServer(), betweenTicks || !timeAdvancedAtHead(level))"),
                "between ticks the label is on schedule at the read game time in every level");
        assertTrue(clock.contains("betweenTicks || timeAdvancedAtHead(level))"),
                "between ticks the first deadline is nextTickTime in every level");
    }

    @Test
    void aHeldIslandKeepsItsGridWithinVanillasCatchUpBound() {
        // Trace: site A held 342 ms by an all-island fence while Main caught up 7 ticks.
        assertTrue(IslandTickUnit.catchUp(342 * MS, P));
        // Vanilla's Main skips a backlog of more than 1 s + 20 ticks.
        assertTrue(IslandTickUnit.catchUp(2_000 * MS, P));
        assertFalse(IslandTickUnit.catchUp(2_000 * MS + 1, P));
    }

    @Test
    void theDeadlineRollUsesTheCatchUpRule() throws Exception {
        String src = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/IslandTickUnit.java"));
        int keep = src.indexOf("if (end - next >= tickNanos && catchUp(end - next, tickNanos)) {");
        int reanchor = src.indexOf("} else if (end - next >= tickNanos) {", keep);
        assertTrue(keep > 0 && reanchor > keep, "kept grid first, re-anchor only beyond the bound");
        assertTrue(src.substring(keep, reanchor).indexOf("next = end") < 0, "a kept grid is not re-anchored");
        String rs = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/RegionizedServer.java"));
        assertTrue(rs.contains("long birthLead = BirthClock.leadTicks(level);"), "the label knows the level");
        assertTrue(rs.contains("BirthClock.firstDeadline(level, birthLead)"), "the first deadline is on Main's grid");
        String reg = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/IslandRegistry.java"));
        assertTrue(reg.contains("born.nextDeadlineNanos = birthDeadline;"));
        assertTrue(reg.contains("p.nextDeadlineNanos = src.nextDeadlineNanos;"), "a split fragment keeps the grid");
    }
}
