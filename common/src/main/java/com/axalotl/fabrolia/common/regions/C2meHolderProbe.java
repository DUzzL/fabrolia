package com.axalotl.fabrolia.common.regions;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.StampedLock;

/** Optional source for the pinned FlowSched table. Holds no ChunkHolder status or LevelChunk. */
public final class C2meHolderProbe implements RegionalHolderLookup.Source {
    private static final int TILE_SIZE = 32;

    public interface Access {
        @Nullable RegionalHolderLookup.Source fabrolia$boundRegionalHolderSource();
    }

    private final Object2ReferenceOpenHashMap<?, ?> items;
    private final StampedLock lock;
    private final Class<?> exactTableType;
    private volatile boolean bound;

    public C2meHolderProbe(Object2ReferenceOpenHashMap<?, ?> items, StampedLock lock, Class<?> exactTableType) {
        this.items = items;
        this.lock = lock;
        this.exactTableType = exactTableType;
    }

    /** Invoked by the actual optional injection. An unapplied hook offers no source. */
    public void bind() {
        if (!bound && items.getClass() == exactTableType
                && lock.getClass() == StampedLock.class) {
            bound = true;
        }
    }

    public boolean isBound() {
        return bound;
    }

    @Override
    public void prepare(RegionalHolderLookup batch, int from, int to) {
        for (int first = from; first < to;) {
            int end = first + Math.min(TILE_SIZE, to - first);
            // Fastutil can observe mixed arrays and masks during a resize.
            // A later stamp check would not make that raw access safe.
            long read;
            try {
                read = lock.tryReadLock(0, TimeUnit.NANOSECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            if (read == 0L) return;
            try {
                long stamp = lock.tryOptimisticRead();
                for (int i = first; i < end; i++) {
                    batch.record(i, items.get(ChunkPos.unpack(batch.key(i))), stamp);
                }
            } finally {
                lock.unlockRead(read);
            }
            first = end;
        }
    }

    /** At the original optimistic map read; FlowSched still validates its own stamp afterwards. */
    public Object read(Object2ReferenceOpenHashMap<?, ?> table, ChunkPos key, Operation<Object> original) {
        if (table == items) {
            bind();
            RegionalHolderLookup batch = RegionalHolderLookup.current();
            if (batch != null && batch.matches(this, key.pack()) && lock.validate(batch.stamp())) {
                return batch.answer();
            }
        }
        return original.call(table, key);
    }
}
