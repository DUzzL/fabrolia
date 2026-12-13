package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

final class RegionalLookupFixture {
    static void withBatch(RegionalHolderLookup.Source source, LongArrayList positions,
                          Consumer<RegionalHolderLookup> verify) {
        var grid = new RegionGrid(3);
        var cells = new LongOpenHashSet();
        for (long key : positions) cells.add(grid.keyFor(key));
        var owned = new NaturalSpawnChunks.Memo().resolveCells(cells.iterator(), cells.size(), x -> true);
        onWorker(() -> {
            var provider = (RegionalHolderLookup.Provider) () -> source;
            try (var batch = RegionalHolderLookup.forChunks(provider, positions, grid, owned)) {
                assertNotNull(batch, "fixture did not enter the parallel path");
                verify.accept(batch);
            }
            assertNull(RegionalHolderLookup.current());
        });
    }

    static void onWorker(Runnable body) {
        var pool = new RegionWorkerPool(2);
        var done = new FutureTask<Void>(body, null);
        pool.start();
        try {
            assertTrue(pool.enqueueUnit(done));
            done.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("regional lookup fixture failed", e);
        } finally { pool.stop(); }
    }
}
