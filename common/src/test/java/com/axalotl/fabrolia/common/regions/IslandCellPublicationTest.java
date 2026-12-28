package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

import static com.axalotl.fabrolia.common.regions.CrossDimProjection.cellKey;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IslandCellPublicationTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        TickDomainsProductionPathTest.bootstrapMinecraft();
    }

    @Test
    void aShrinkingIslandKeepsItsRandomTickEncounterOrder() {
        var registry = new IslandRegistry();
        var memo = new NaturalSpawnChunks.Memo();
        var small = List.of(LongArrayList.of(2, 4));
        registry.applyRebuildCells(small, 100L);
        var island = registry.byCell(2);
        assertEquals(LongArrayList.of(4, 2),
                memo.resolveCells(island.cells.iterator(), 2, cell -> true).ordered(), "a new island's order");

        var large = new LongArrayList();
        for (long cell = 2; cell <= 30; cell++) large.add(cell);
        registry.applyRebuildCells(List.of(large), 101L);
        registry.applyRebuildCells(small, 102L);
        assertEquals(LongArrayList.of(2, 4),
                memo.resolveCells(island.cells.iterator(), 2, cell -> true).ordered(), "order after growth and shrinkage");
    }

    @Test
    void aChangedBfsOrderCanReorderCollidingCellsWithoutChangingMembership() {
        var registry = new IslandRegistry();
        var memo = new NaturalSpawnChunks.Memo();
        registry.applyRebuildCells(List.of(LongArrayList.of(4, 5, 7, 9)), 100L);
        var island = registry.byCell(4);
        assertEquals(LongArrayList.of(7, 5, 9, 4),
                memo.resolveCells(island.cells.iterator(), 4, cell -> true).ordered());

        registry.applyRebuildCells(List.of(LongArrayList.of(9, 7, 5, 4)), 101L);
        assertEquals(LongArrayList.of(7, 5, 4, 9),
                memo.resolveCells(island.cells.iterator(), 4, cell -> true).ordered(), "the new BFS order wins collisions");
    }

    @Test
    void aPacingDecisionPinsTheMembershipItStartedReading() throws Exception {
        var runtime = new RegionizedServer(TickDomainsProductionPathTest.TestLevel.alloc(), new RegionGrid(2));
        long retained = cellKey(0, 0);
        long old = cellKey(1, 0);
        var registry = runtime.islandRegistry;
        registry.applyRebuildCells(List.of(LongArrayList.of(retained, old)), 100L);
        var island = registry.byCell(retained);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        var session = new TemporalControl.Session("pin");
        session.coherent = true;
        // The pin is larger than the island, so intersects iterates the island and tests the pin.
        session.cells = new LongOpenHashSet(new long[]{old, cellKey(2, 0), cellKey(3, 0)}) {
            @Override
            public boolean contains(long cell) {
                if (cell == retained) {
                    entered.countDown();
                    try {
                        if (!resume.await(5, SECONDS)) throw new AssertionError("rebuild did not complete");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
                return super.contains(cell);
            }
        };
        runtime.temporalSessions.add(session);
        FutureTask<Boolean> read = new FutureTask<>(() -> TemporalControl.isCoherent(runtime, island));
        Thread.ofPlatform().daemon().start(read);
        try {
            assertTrue(entered.await(5, SECONDS), "the pacer must pause after reading the first cell");
            registry.applyRebuildCells(List.of(LongArrayList.of(retained, cellKey(0, 1))), 101L);
        } finally {
            resume.countDown();
        }
        assertTrue(read.get(5, SECONDS), "the old snapshot still includes the pinned cell");
        assertFalse(TemporalControl.isCoherent(runtime, island), "the next decision sees the new cells");
    }
}
