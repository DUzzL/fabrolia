package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.concurrent.locks.StampedLock;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

final class C2meHolderProbeTest {
    private static final long PRESENT = ChunkPos.pack(-1024, -2);
    private static final long MISSING = ChunkPos.pack(-1023, -2);

    @Test
    void unchangedTableUsesItsExactPositiveAndNegativeAnswers() {
        var table = new ResizeOnlyTable();
        var first = new Object();
        table.put(ChunkPos.unpack(PRESENT), first);
        var source = new C2meHolderProbe(table, new StampedLock(), ResizeOnlyTable.class);
        source.bind();
        assertTrue(source.isBound());
        RegionalLookupFixture.withBatch(source, positions(), batch -> {
            assertSame(first, lookup(batch, 0, PRESENT, table, source, unexpectedLookup()));
            assertNull(lookup(batch, 1, MISSING, table, source, unexpectedLookup()));
        });
    }

    @Test
    void removalAndReplacementOrPriorMissCannotUseAnOldStamp() {
        var table = new Object2ReferenceOpenHashMap<ChunkPos, Object>();
        table.put(ChunkPos.unpack(PRESENT), new Object());
        var lock = new StampedLock();
        var source = new C2meHolderProbe(table, lock, Object2ReferenceOpenHashMap.class);
        source.bind();
        var replacement = new Object();
        var added = new Object();
        RegionalLookupFixture.withBatch(source, positions(), batch -> {
            long write = lock.writeLock();
            try {
                table.remove(ChunkPos.unpack(PRESENT));
                table.put(ChunkPos.unpack(PRESENT), replacement);
                table.put(ChunkPos.unpack(MISSING), added);
            } finally {
                lock.unlockWrite(write);
            }
            assertSame(replacement, lookup(batch, 0, PRESENT, table, source,
                    () -> table.get(ChunkPos.unpack(PRESENT))));
            assertSame(added, lookup(batch, 1, MISSING, table, source,
                    () -> table.get(ChunkPos.unpack(MISSING))));
        });
    }

    @Test
    void aDifferentKeyOrTableCannotConsumeTheHintAndAWriteLockedTableIsNotPrepared() {
        var table = new Object2ReferenceOpenHashMap<ChunkPos, Object>();
        var other = new Object2ReferenceOpenHashMap<ChunkPos, Object>();
        var first = new Object();
        var next = new Object();
        table.put(ChunkPos.unpack(PRESENT), first);
        table.put(ChunkPos.unpack(MISSING), next);
        other.put(ChunkPos.unpack(PRESENT), next);
        var lock = new StampedLock();
        var source = new C2meHolderProbe(table, lock, Object2ReferenceOpenHashMap.class);
        source.bind();
        RegionalLookupFixture.withBatch(source, positions(), batch -> {
            assertSame(next, lookup(batch, 0, PRESENT, other, source,
                    () -> other.get(ChunkPos.unpack(PRESENT))));
            assertSame(next, lookup(batch, 0, MISSING, table, source,
                    () -> table.get(ChunkPos.unpack(MISSING))));
            assertSame(first, lookup(batch, 0, PRESENT, table, source, unexpectedLookup()));
        });

        long write = lock.writeLock();
        try {
            RegionalLookupFixture.withBatch(source, positions(), batch ->
                    assertSame(next, lookup(batch, 0, PRESENT, table, source, () -> next)));
        } finally {
            lock.unlockWrite(write);
        }
    }

    @Test
    void aTableOverrideNeverBecomesAnAvailableSource() {
        var foreignTable = new Object2ReferenceOpenHashMap<ChunkPos, Object>() {
            @Override public Object get(Object key) {
                throw new AssertionError("foreign table callback");
            }
        };
        var source = new C2meHolderProbe(foreignTable, new StampedLock(), Object2ReferenceOpenHashMap.class);
        source.bind();
        assertFalse(source.isBound());
    }

    /** The pinned FlowSched subtype has the base get and a growth-only rehash. */
    private static final class ResizeOnlyTable extends Object2ReferenceOpenHashMap<ChunkPos, Object> {
        @Override protected void rehash(int capacity) {
            if (capacity > n) super.rehash(capacity);
        }
    }

    private static LongArrayList positions() {
        var result = new LongArrayList(2048);
        for (int x = -1024; x < 1024; x++) result.add(ChunkPos.pack(x, -2));
        return result;
    }

    private static Object lookup(RegionalHolderLookup batch, int ordinal, long key,
                                 Object table, C2meHolderProbe source, Supplier<Object> nativeGet) {
        return batch.resolve(ordinal, key, packed -> {
            var active = RegionalHolderLookup.current();
            if (active != null && source.validates(active, table, ChunkPos.unpack(packed))) {
                return active.answer();
            }
            return nativeGet.get();
        });
    }

    private static Supplier<Object> unexpectedLookup() {
        return () -> { throw new AssertionError("matching validated lookup should use the recorded answer"); };
    }
}
