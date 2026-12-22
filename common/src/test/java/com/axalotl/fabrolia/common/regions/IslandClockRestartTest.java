package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.axalotl.fabrolia.common.regions.CrossDimProjection.cellKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An island whose clock left Main's tick for good gets a new identity on Main's clock at the next
 * topology rebuild: after a local sprint it stood still until Main reached its tick, and after an
 * overload it ran every tick it had missed back to back (3.3.1).
 */
class IslandClockRestartTest {
    private static final long MS = 1_000_000L;
    private static final long P = 50 * MS;
    private static final long DUE = 5_000_000 * MS;
    private static final long HERE = cellKey(0, 0);
    private static final long BESIDE = cellKey(1, 0);
    private static final long FAR = cellKey(10, 10);

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @BeforeEach
    void enabled() {
        assumeTrue(MainClock.ENABLED, "Main clock on (default)");
        MainClock.resetForTest();
    }

    @AfterEach
    void reset() {
        MainClock.resetForTest();
    }

    private static RegionizedServer runtime(long gameTime, LongArrayList... islands) throws Exception {
        RegionizedServer rs = TestUnsafe.allocate(RegionizedServer.class);
        TestUnsafe.set(RegionizedServer.class, rs, "islandRegistry", new IslandRegistry());
        TestUnsafe.set(RegionizedServer.class, rs, "temporalSessions", new CopyOnWriteArrayList<TemporalControl.Session>());
        rs.asyncActive = true;
        rs.islandRegistry.applyRebuildCells(List.of(islands), gameTime);
        return rs;
    }

    private static LongArrayList cells(long... keys) {
        return LongArrayList.wrap(keys);
    }

    @Test
    void anIslandPastMainsTickRestartsInsteadOfWaitingForMain() throws Exception {
        MainClock.publishForTest(100, DUE, P);
        RegionizedServer rs = runtime(100, cells(HERE));
        IslandRegistry.PIsland island = rs.islandRegistry.byCell(HERE);
        assertEquals(100, island.logicalTick);
        assertFalse(MainClock.restarts(rs, island, 1L), "on Main's tick");
        island.logicalTick = 101;
        assertFalse(MainClock.restarts(rs, island, 1L), "one tick ahead ends with Main's next tick");
        island.logicalTick = 1_300;
        long next = DUE + 7;
        assertEquals(next, OrderIds.completionDeadline(island, 1_300, next, DUE, P, false),
                "the pacer looks at the island after one period, not when Main reaches tick 1300");
        assertFalse(rs.topologyRebuildPending());
        assertTrue(MainClock.restarts(rs, island, 1L));
        assertTrue(island.clockRestartWanted);
        assertTrue(rs.topologyRebuildPending(), "Main's next level head replaces it");
        assertTrue(MainClock.heldForRebuild(rs, island), "Main does not wait for it meanwhile");
        assertEquals(0L, island.backlogSkippedNanos, "no backlog was skipped");
    }

    @Test
    void aBacklogIsSkippedByVanillasRule() {
        long never = Long.MAX_VALUE;
        assertFalse(MainClock.skipsBacklog(40, 5 * MS, P, never), "one second and 20 ticks are run back to back");
        assertTrue(MainClock.skipsBacklog(41, 5 * MS, P, never));
        assertFalse(MainClock.skipsBacklog(5_000, P, P, never), "still overloaded: it goes on lagging");
        assertFalse(MainClock.skipsBacklog(41, 5 * MS, P, 15_000 * MS - 1), "10 s and 100 ticks between two skips");
        assertTrue(MainClock.skipsBacklog(41, 5 * MS, P, 15_000 * MS));
        assertTrue(MainClock.skipsBacklog(31, 5 * MS, 2 * P, never), "at 10 TPS: 1 s and 20 ticks of 100 ms");
        assertFalse(MainClock.skipsBacklog(30, 5 * MS, 2 * P, never));
    }

    @Test
    void aLightIslandFarBehindRestartsAndASlowerPacedOneDoesNot() throws Exception {
        MainClock.publishForTest(5_000, DUE, P);
        RegionizedServer rs = runtime(100, cells(HERE), cells(FAR));
        IslandRegistry.PIsland island = rs.islandRegistry.byCell(HERE);
        island.paceCostNanos = 60 * MS;
        assertFalse(MainClock.restarts(rs, island, 9L), "overloaded");
        island.paceCostNanos = 5 * MS;
        long skipped = MainClock.SKIPPED_TICKS.sum();
        assertTrue(MainClock.restarts(rs, island, 9L));
        assertTrue(MainClock.restarts(rs, island, 10L), "no further unit until the rebuild");
        assertEquals(9L, island.backlogSkippedNanos);
        assertEquals(skipped + 4_900, MainClock.SKIPPED_TICKS.sum(), "counted once");

        IslandRegistry.PIsland rated = rs.islandRegistry.byCell(FAR);
        rated.paceCostNanos = 5 * MS;
        var session = new TemporalControl.Session("rate 5");
        session.rateNanos = 4 * P;
        session.cells.add(FAR);
        rs.temporalSessions.add(session);
        assertFalse(MainClock.restarts(rs, rated, 9L), "a rate session keeps it behind on purpose");
        rs.temporalSessions.clear();
        assertTrue(MainClock.restarts(rs, rated, 9L), "its backlog is skipped when the session ends");
    }

    @Test
    void theRebuildPutsTheSameAreaOnANewClock() {
        IslandRegistry registry = new IslandRegistry();
        registry.applyRebuildCells(List.of(cells(HERE, BESIDE), cells(FAR)), 100);
        IslandRegistry.PIsland old = registry.byCell(HERE);
        IslandRegistry.PIsland other = registry.byCell(FAR);
        old.logicalTick = 1_300;
        old.alias = "farm";
        old.backlogSkippedNanos = 77L;
        old.domain.epoch = 12;
        long token = old.domain.tickToken();
        old.clockRestartWanted = true;

        registry.applyRebuildCells(List.of(cells(HERE, BESIDE), cells(FAR)), 200);

        IslandRegistry.PIsland fresh = registry.byCell(HERE);
        assertNotSame(old, fresh);
        assertTrue(fresh.id != old.id, "timers move clocks by the identity in their tag");
        assertSame(fresh, registry.byCell(BESIDE));
        assertEquals(200, fresh.logicalTick);
        assertFalse(fresh.clockRestartWanted);
        assertEquals("farm", fresh.alias);
        assertEquals(77L, fresh.backlogSkippedNanos);
        assertEquals(token, fresh.domain.tickToken(), "an entity that ran its tick does not run it again");
        assertTrue(old.retired);
        assertEquals(200, old.retiredWallTime);
        assertSame(other, registry.byCell(FAR), "no other island is touched");
        assertFalse(other.retired);
        var restart = registry.recentEvents().stream().filter(e -> e.type().equals("RESTART")).findFirst().orElseThrow();
        assertEquals(fresh.id, restart.survivorId());
        assertEquals(old.id, restart.otherIds()[0]);

        registry.applyRebuildCells(List.of(cells(HERE, BESIDE), cells(FAR)), 300);
        assertSame(fresh, registry.byCell(HERE), "once");
        assertEquals(200, fresh.logicalTick);
    }

    @Test
    void aRestartingIslandNeverSurvivesAMergeOrASplit() {
        IslandRegistry registry = new IslandRegistry();
        registry.applyRebuildCells(List.of(cells(HERE, BESIDE), cells(FAR)), 100);
        IslandRegistry.PIsland big = registry.byCell(HERE);
        IslandRegistry.PIsland small = registry.byCell(FAR);
        big.logicalTick = 1_300;
        big.clockRestartWanted = true;
        registry.applyRebuildCells(List.of(cells(HERE, BESIDE, FAR)), 200);
        assertSame(small, registry.byCell(HERE), "the island on Main's clock survives, however small");
        assertEquals(100, small.logicalTick);
        assertTrue(big.retired);

        small.clockRestartWanted = true;
        registry.applyRebuildCells(List.of(cells(HERE, BESIDE), cells(FAR)), 300);
        IslandRegistry.PIsland left = registry.byCell(HERE);
        IslandRegistry.PIsland right = registry.byCell(FAR);
        assertNotSame(small, left);
        assertNotSame(small, right);
        assertNotSame(left, right);
        assertEquals(300, left.logicalTick);
        assertEquals(300, right.logicalTick);
        assertTrue(small.retired);
        assertNull(left.alias);
    }

    @Test
    void wiring() throws Exception {
        String pacer = TestSources.fabroliaSource("common/regions/TemporalControl.java");
        int fire = pacer.indexOf("private IslandTickUnit.AttemptReceipt fireLanding(Entry e)");
        int restart = pacer.indexOf("if (MainClock.restarts(e.rs, e.island, now)) {", fire);
        int gate = pacer.indexOf("long wait = MainClock.gate(e.island, now);", fire);
        assertTrue(fire > 0 && restart > fire && gate > restart, "before the island waits for Main's tick");
        String server = TestSources.fabroliaSource("common/regions/RegionizedServer.java");
        int on = server.indexOf("                asyncActive = true;\n");
        int flag = server.indexOf("islandRegistry.islands()) island.clockRestartWanted = true;", on);
        assertTrue(on > 0 && flag > on && flag < server.indexOf("force a rebuild", on),
                "islands kept from sync mode start on Main's clock");
        assertTrue(TestSources.fabroliaSource("common/mixin/orderid/IslandTopologyOrderMixin.java").contains("type.equals(\"RESTART\")"),
                "order ids follow the new identity as after a merge");
    }
}
