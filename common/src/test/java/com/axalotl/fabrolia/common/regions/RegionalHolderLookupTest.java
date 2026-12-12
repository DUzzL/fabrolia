package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class RegionalHolderLookupTest {
    @Test void disabledCalculationsLeaveBothChunkSourcesToTheOriginalLookups() {
        var grid = new RegionGrid(3);
        var memo = new NaturalSpawnChunks.Memo();
        var candidates = memo.expand(new LongArrayList(new long[] {
                ChunkPos.pack(0, 0), ChunkPos.pack(32, 0), ChunkPos.pack(0, 32), ChunkPos.pack(32, 32)
        }));
        var positions = new LongArrayList(candidates.iterator());
        var cells = new LongOpenHashSet();
        for (long key : positions) cells.add(grid.keyFor(key));
        var owned = memo.resolveCells(cells.iterator(), cells.size(), x -> true);

        RegionalLookupFixture.onWorker(() -> {
            boolean previous = FabroliaConfig.islandEntityParallel;
            try {
                FabroliaConfig.islandEntityParallel = false;
                RegionalHolderLookup.Provider provider =
                        () -> fail("C2ME source was consulted with calculation fan-out disabled");
                assertNull(RegionalHolderLookup.forSpawn(provider, candidates, grid, owned));
                assertNull(RegionalHolderLookup.forChunks(provider, positions, grid, owned));
            } finally {
                FabroliaConfig.islandEntityParallel = previous;
            }
        });
    }

    @Test void orderDuplicatesScopeAndFailureSurviveCrossWorkerProbes() {
        var keys = new LongArrayList();
        for (int i = 0; i < 2048; i++) keys.add((long) ((i * 43) % 521 - 219));
        var concurrent = new CyclicBarrier(2);
        RegionalHolderLookup.Source source = (batch, from, to) -> {
            try { concurrent.await(4, TimeUnit.SECONDS); }
            catch (Exception e) { throw new AssertionError(e); }
            assertNull(RegionalHolderLookup.current());
            for (int i = from; i < to; i++) {
                long key = batch.key(i);
                if (key % 3 != 0) batch.record(i, key % 5 == 0 ? null : key, 9L);
            }
        };
        RegionalLookupFixture.withBatch(source, keys, batch -> {
            for (int i = 0; i < keys.size(); i++) {
                long key = keys.getLong(i);
                assertTrue(batch.owned(i));
                assertEquals(key, batch.originalKey(i));
                Object value = batch.resolve(i, key, k -> {
                    var hint = RegionalHolderLookup.current();
                    if (k % 3 == 0) { assertNull(hint); return "original"; }
                    assertSame(batch, hint);
                    assertTrue(hint.matches(source, k));
                    assertFalse(hint.matches(source, ~k));
                    assertEquals(9L, hint.stamp());
                    var failure = new IllegalStateException("nested lookup");
                    assertSame(failure, assertThrows(IllegalStateException.class, () ->
                            batch.resolve(0, keys.getLong(0), nested -> { throw failure; })));
                    assertTrue(RegionalHolderLookup.current().matches(source, k));
                    return hint.answer();
                });
                assertEquals(key % 3 == 0 ? "original" : key % 5 == 0 ? null : Long.valueOf(key), value);
                assertNull(RegionalHolderLookup.current());
            }
        });
    }
}
