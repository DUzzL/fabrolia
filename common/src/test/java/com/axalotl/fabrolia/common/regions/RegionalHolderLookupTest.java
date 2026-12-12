package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RegionalHolderLookupTest {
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
