package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.utils.VisibleChunkReadSnapshot;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class RegionalTickingCellsTest {
    private static final long FIRST = ChunkPos.pack(-8, 32);
    private static final long LAST_IN_CELL = ChunkPos.pack(-1, 39);
    private static final long OTHER = ChunkPos.pack(32, -8);
    private static final long BORDER = ChunkPos.pack(-31, -39);
    private static final long INNER = ChunkPos.pack(-7, 32);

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

        assertTrue(RegionalTickingCells.tryForEach(original, cells, 3, key -> {
            assertSame(owner, Thread.currentThread());
            visited.add(key);
            String holder = holders.get(key);
            if (holder != null) ticked.add(holder);
            if (visited.size() == 1) {
                holders.put(LAST_IN_CELL, "replacement");
                holders.remove(OTHER);
                builder.set(FIRST, (byte) 32);
                builder.set(INNER, (byte) 30);
                assertTrue(RegionalTickingCells.tryForEach(builder.publish(), cells, 3, nested::add));
            }
        }));

        assertEquals(List.of(FIRST, LAST_IN_CELL, OTHER, FIRST, LAST_IN_CELL, BORDER), visited);
        assertEquals(List.of("first", "replacement", "first", "replacement", "border"), ticked);
        assertEquals(List.of(INNER, LAST_IN_CELL, OTHER, INNER, LAST_IN_CELL, BORDER), nested);
    }

    @Test
    void parallelCellReplayUsesTheOriginalWaveButNotStaleHolders() {
        var builder = levels();
        var wave = builder.publish();
        var keys = new LongArrayList(cells().ordered());
        for (int i = 0; i < 80; i++) keys.add(ChunkPos.pack(i + 40, 7));
        var many = new NaturalSpawnChunks.Memo().resolveCells(keys.iterator(), keys.size(), k -> true);
        var first = new Long2ObjectLinkedOpenHashMap<String>();
        first.put(FIRST, "first");
        first.put(LAST_IN_CELL, "old");
        var next = new Long2ObjectLinkedOpenHashMap<String>();
        next.put(LAST_IN_CELL, "new");
        next.put(OTHER, "arrived");
        var initialMap = VisibleChunkReadSnapshot.of(first);
        var replacement = VisibleChunkReadSnapshot.of(next);
        RegionalLookupFixture.onWorker(() -> {
            var owner = (RegionWorkerThread) Thread.currentThread();
            var observed = new ArrayList<String>();
            var nested = new LongArrayList();
            assertTrue(RegionalTickingCells.tryForEach(wave, many, 3, initialMap, key -> {
                assertSame(owner, Thread.currentThread());
                // Even after the nested wave, the next original key must carry
                // its own prediction. Only a lookup on the same map may use it.
                assertSame(initialMap, owner.visibleMemoSnapshot);
                assertEquals(key, owner.visibleMemoKey);
                assertSame(first.get(key), owner.visibleMemoValue);
                if (observed.isEmpty()) {
                    observed.add(initialMap.get(key));
                    builder.set(FIRST, (byte) 32);
                    builder.set(INNER, (byte) 30);
                    assertTrue(RegionalTickingCells.tryForEach(builder.publish(), many, 3, replacement, nested::add));
                } else {
                    assertFalse(initialMap.covers(next));
                    observed.add(replacement.get(key));
                }
            }));
            assertEquals(java.util.Arrays.asList("first", "new", "arrived", null, "new", null), observed);
            assertArrayEquals(new long[]{INNER, LAST_IN_CELL, OTHER, INNER, LAST_IN_CELL, BORDER}, nested.toLongArray());
        });
    }

    @Test
    void ownerFailureStopsTheTraversalAtThatKey() {
        var snapshot = levels().publish();
        var cells = cells();
        var visited = new ArrayList<Long>();
        var ownerFailure = new IllegalArgumentException("live holder lookup failed");
        assertSame(ownerFailure, assertThrows(IllegalArgumentException.class, () ->
                RegionalTickingCells.tryForEach(snapshot, cells, 3, key -> {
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
        assertFalse(RegionalTickingCells.tryForEach(snapshot, many, 4, visited::add));
        assertTrue(visited.isEmpty());
        assertTrue(RegionalTickingCells.tryForEach(snapshot, small, 3, visited::add));
        assertEquals(List.of(FIRST, LAST_IN_CELL), visited);
    }

    @Test
    void missingAndPresentPagesHonorTheSignedDefaultLevel() {
        var builder = new CompletedChunkLevels.Builder((byte) -5);
        builder.set(OTHER, (byte) 32);
        var cells = cells();
        var visited = new LongArrayList();
        assertTrue(RegionalTickingCells.tryForEach(builder.publish(), cells, 3, visited::add));
        assertEquals(FIRST, visited.getLong(0)); // entirely missing, and therefore all ticking
        assertEquals(LAST_IN_CELL, visited.getLong(63));
        assertEquals(ChunkPos.pack(33, -8), visited.getLong(64)); // first bit of the next cell is not ticking
        assertFalse(visited.contains(OTHER));
        assertEquals(cells.ordered().size() * 64 - 1, visited.size());
    }

    @Test
    void absentPageStillCallsTheLivePredicateBetweenVisits() {
        int[] checks = {0};
        var visited = new LongArrayList();
        var oneCell = LongArrayList.of(ChunkPos.pack(-1, 4));
        var cells = new NaturalSpawnChunks.Memo().resolveCells(oneCell.iterator(), 1, ignored -> true);
        assertTrue(RegionalTickingCells.tryForEach(CompletedChunkLevels.empty((byte) 34), cells, 3,
                level -> {
                    assertEquals(34, level);
                    checks[0]++;
                    return visited.isEmpty();
                }, visited::add));
        assertEquals(64, checks[0]);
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
        builder.set(ChunkPos.pack(-32, -40), (byte) 32); // present, but not entity-ticking
        builder.set(ChunkPos.pack(0, 39), (byte) 31); // outside the cut across a region and page boundary
        return builder;
    }
}
