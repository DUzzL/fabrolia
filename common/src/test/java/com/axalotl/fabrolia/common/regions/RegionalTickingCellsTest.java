package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class RegionalTickingCellsTest {
    private static final int SHIFT = RegionGrid.DEFAULT_SHIFT;
    private static final int SIDE = 1 << SHIFT;
    private static final int PER_CELL = SIDE * SIDE;
    private static final long FIRST = ChunkPos.pack(-SIDE, 4 * SIDE);
    private static final long LAST_IN_CELL = ChunkPos.pack(-1, 5 * SIDE - 1);
    private static final long OTHER = ChunkPos.pack(4 * SIDE, -SIDE);
    private static final long BORDER = ChunkPos.pack(-4 * SIDE + 1, -5 * SIDE + 1);
    private static final long INNER = ChunkPos.pack(-SIDE + 1, 4 * SIDE);

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void keepsSignedCellRowOrderAndEachDuplicateSeesTheLiveHolder() {
        var builder = levels();
        var original = builder.publish();
        var cells = cells();
        var holders = new HashMap<>(java.util.Map.of(
                FIRST, "first", LAST_IN_CELL, "old", OTHER, "gone", BORDER, "border"));
        var visited = new ArrayList<Long>();
        var ticked = new ArrayList<String>();
        var nested = new ArrayList<Long>();
        Thread owner = Thread.currentThread();

        assertTrue(RegionalTickingCells.tryForEach(original, cells, SHIFT, key -> {
            assertSame(owner, Thread.currentThread());
            visited.add(key);
            String holder = holders.get(key);
            if (holder != null) ticked.add(holder);
            if (visited.size() == 1) {
                holders.put(LAST_IN_CELL, "replacement");
                holders.remove(OTHER);
                builder.set(FIRST, (byte) 32);
                builder.set(INNER, (byte) 30);
                assertTrue(RegionalTickingCells.tryForEach(builder.publish(), cells, SHIFT, nested::add));
            }
        }));

        assertEquals(List.of(FIRST, LAST_IN_CELL, OTHER, FIRST, LAST_IN_CELL, BORDER), visited);
        assertEquals(List.of("first", "replacement", "first", "replacement", "border"), ticked);
        assertEquals(List.of(INNER, LAST_IN_CELL, OTHER, INNER, LAST_IN_CELL, BORDER), nested);
    }

    @Test
    void ownerFailureStopsTheTraversalAtThatKey() {
        var snapshot = levels().publish();
        var cells = cells();
        var visited = new ArrayList<Long>();
        var ownerFailure = new IllegalArgumentException("live holder lookup failed");
        assertSame(ownerFailure, assertThrows(IllegalArgumentException.class, () ->
                RegionalTickingCells.tryForEach(snapshot, cells, SHIFT, key -> {
                    visited.add(key);
                    if (key == OTHER) throw ownerFailure;
                })));
        assertEquals(List.of(FIRST, LAST_IN_CELL, OTHER), visited);
    }

    @Test
    void defaultGridThenVisitsEvenASingleCellButOtherGridsRemainWithTheCaller() {
        var snapshot = levels().publish();
        var many = cells();
        var small = new NaturalSpawnChunks.Memo().resolveCells(many.ordered().subList(0, 1).iterator(), 1, ignored -> true);
        var visited = new ArrayList<Long>();
        assertFalse(RegionalTickingCells.tryForEach(snapshot, many, SHIFT + 1, visited::add));
        assertTrue(visited.isEmpty());
        assertTrue(RegionalTickingCells.tryForEach(snapshot, small, SHIFT, visited::add));
        assertEquals(List.of(FIRST, LAST_IN_CELL), visited);
    }

    @Test
    void missingAndPresentPagesHonorTheSignedDefaultLevel() {
        var builder = new CompletedChunkLevels.Builder((byte) -5);
        builder.set(OTHER, (byte) 32);
        var cells = cells();
        var visited = new LongArrayList();
        assertTrue(RegionalTickingCells.tryForEach(builder.publish(), cells, SHIFT, visited::add));
        assertEquals(FIRST, visited.getLong(0)); // entirely missing, and therefore all ticking
        assertEquals(LAST_IN_CELL, visited.getLong(PER_CELL - 1));
        assertEquals(ChunkPos.pack(4 * SIDE + 1, -SIDE), visited.getLong(PER_CELL)); // first bit of the next cell is not ticking
        assertFalse(visited.contains(OTHER));
        assertEquals(cells.ordered().size() * PER_CELL - 1, visited.size());
    }

    @Test
    void absentPageStillCallsTheLivePredicateBetweenVisits() {
        int[] checks = {0};
        var visited = new LongArrayList();
        var oneCell = LongArrayList.of(ChunkPos.pack(-1, 4));
        var cells = new NaturalSpawnChunks.Memo().resolveCells(oneCell.iterator(), 1, ignored -> true);
        assertTrue(RegionalTickingCells.tryForEach(CompletedChunkLevels.empty((byte) 34), cells, SHIFT,
                level -> {
                    assertEquals(34, level);
                    checks[0]++;
                    return visited.isEmpty();
                }, visited::add));
        assertEquals(PER_CELL, checks[0]);
        assertArrayEquals(new long[] {FIRST}, visited.toLongArray());
    }

    private static NaturalSpawnChunks.OwnedCells cells() {
        long first = ChunkPos.pack(-1, 4);
        var keys = new LongArrayList();
        keys.add(first);
        keys.add(ChunkPos.pack(4, -1));
        keys.add(first);
        keys.add(ChunkPos.pack(-4, -5));
        return new NaturalSpawnChunks.Memo().resolveCells(keys.iterator(), keys.size(), ignored -> true);
    }

    private static CompletedChunkLevels.Builder levels() {
        var builder = new CompletedChunkLevels.Builder((byte) 34);
        builder.set(FIRST, (byte) 31);
        builder.set(LAST_IN_CELL, (byte) 30);
        builder.set(OTHER, (byte) 31);
        builder.set(BORDER, (byte) 29);
        builder.set(ChunkPos.pack(-4 * SIDE, -5 * SIDE), (byte) 32); // present, but not entity-ticking
        builder.set(ChunkPos.pack(0, 5 * SIDE - 1), (byte) 31); // outside the cut across a region and page boundary
        return builder;
    }
}
