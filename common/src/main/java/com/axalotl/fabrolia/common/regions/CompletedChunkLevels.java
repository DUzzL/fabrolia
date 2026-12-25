package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongConsumer;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.ChunkPos;

import java.util.Arrays;
import java.util.function.IntPredicate;

/**
 * Immutable snapshot of per-chunk levels from one completed propagation wave, stored as copy-on-write
 * 32x32-chunk pages so untouched pages stay shared and cache-warm across ticks. Keys are packed chunk
 * positions ({@code ChunkPos.pack}); absent chunks return {@link #defaultLevel}.
 */
public final class CompletedChunkLevels {
    static final int PAGE_SHIFT = 5;
    static final int PAGE_SIDE = 1 << PAGE_SHIFT;
    static final int PAGE_MASK = PAGE_SIDE - 1;
    static final int PAGE_AREA = PAGE_SIDE * PAGE_SIDE;

    private final Long2ObjectOpenHashMap<byte[]> pages;
    private final byte defaultLevel;

    private CompletedChunkLevels(Long2ObjectOpenHashMap<byte[]> pages, byte defaultLevel) {
        this.pages = pages;
        this.defaultLevel = defaultLevel;
    }

    public static CompletedChunkLevels empty(byte defaultLevel) {
        return new CompletedChunkLevels(new Long2ObjectOpenHashMap<>(), defaultLevel);
    }

    public int defaultLevel() {
        return defaultLevel;
    }

    /** Whether the chunk has a non-default level (present in vanilla's level map). */
    public boolean holds(long chunkPos) {
        return get(chunkPos) != defaultLevel;
    }

    /** Memoizes the last page lookup per region worker thread since published snapshots are immutable. */
    public int get(long chunkPos) {
        int x = (int) chunkPos;
        int z = (int) (chunkPos >>> 32);
        long key = pageKey(x, z);
        byte[] page;
        if (Thread.currentThread() instanceof RegionWorkerThread worker) {
            if (worker.levelsMemoSnapshot == this && worker.levelsMemoPageKey == key) {
                page = worker.levelsMemoPage;
            } else {
                page = pages.get(key);
                worker.levelsMemoSnapshot = this;
                worker.levelsMemoPageKey = key;
                worker.levelsMemoPage = page;
            }
        } else {
            page = pages.get(key);
        }
        return page == null ? defaultLevel : page[slot(x, z)];
    }

    public Reader reader() {
        return new Reader(this);
    }

    /** Single-thread cursor that caches the last resolved 32x32 page across lookups. */
    public static final class Reader {
        private final CompletedChunkLevels levels;
        private boolean resolved;
        private long pageKey;
        private byte[] page;

        private Reader(CompletedChunkLevels levels) {
            this.levels = levels;
        }

        public int get(long chunkPos) {
            int x = (int) chunkPos;
            int z = (int) (chunkPos >>> 32);
            byte[] data = pageAt(x, z);
            return data == null ? levels.defaultLevel : data[slot(x, z)];
        }

        /**
         * One aligned 8x8 cell fits in a single 32x32 page. Keeps predicate calls interleaved with
         * visits, including when a page is absent.
         */
        void forEachInCell(long cellKey, IntPredicate include, java.util.function.LongConsumer visit) {
            final int shift = RegionGrid.DEFAULT_SHIFT;
            final int side = 1 << shift;
            int x = (int) cellKey << shift;
            int z = (int) (cellKey >>> 32) << shift;
            byte[] data = pageAt(x, z);
            for (int row = 0, offset = slot(x, z); row < side; row++, offset += PAGE_SIDE) {
                for (int col = 0; col < side; col++) {
                    long key = ChunkPos.pack(x + col, z + row);
                    int level = data == null ? levels.defaultLevel : data[offset + col];
                    if (include.test(level)) visit.accept(key);
                }
            }
        }

        private byte[] pageAt(int x, int z) {
            long key = pageKey(x, z);
            if (!resolved || key != pageKey) {
                page = levels.pages.get(key);
                pageKey = key;
                resolved = true;
            }
            return page;
        }
    }

    /** Visits every non-default chunk whose level matches {@code levelFilter}, page by page. */
    public void forEach(IntPredicate levelFilter, LongConsumer consumer) {
        for (Long2ObjectMap.Entry<byte[]> entry : Long2ObjectMaps.fastIterable(pages)) {
            long pageKey = entry.getLongKey();
            int baseX = ((int) pageKey) << PAGE_SHIFT;
            int baseZ = ((int) (pageKey >>> 32)) << PAGE_SHIFT;
            byte[] page = entry.getValue();
            for (int i = 0; i < PAGE_AREA; i++) {
                byte level = page[i];
                if (level != defaultLevel && levelFilter.test(level)) {
                    consumer.accept(pack(baseX + (i & PAGE_MASK), baseZ + (i >>> PAGE_SHIFT)));
                }
            }
        }
    }

    static long pageKey(int chunkX, int chunkZ) {
        return pack(chunkX >> PAGE_SHIFT, chunkZ >> PAGE_SHIFT);
    }

    static int slot(int chunkX, int chunkZ) {
        return ((chunkZ & PAGE_MASK) << PAGE_SHIFT) | (chunkX & PAGE_MASK);
    }

    static long pack(int x, int z) {
        return (x & 0xFFFFFFFFL) | ((z & 0xFFFFFFFFL) << 32);
    }

    /** Single-writer live mirror producing snapshots that share untouched pages. */
    public static final class Builder {
        private final byte defaultLevel;
        private final Long2ObjectOpenHashMap<Page> live = new Long2ObjectOpenHashMap<>();
        private final LongOpenHashSet dirty = new LongOpenHashSet();
        private int present;
        private CompletedChunkLevels published;

        public Builder(byte defaultLevel) {
            this.defaultLevel = defaultLevel;
            published = empty(defaultLevel);
        }

        public int size() {
            return present;
        }

        /** Rebuilds the mirror from {@code source}; the next publish rewrites every affected page. */
        public void resetFrom(Long2ByteMap source) {
            for (LongIterator it = live.keySet().iterator(); it.hasNext(); ) dirty.add(it.nextLong());
            live.clear();
            present = 0;
            for (Long2ByteMap.Entry e : source.long2ByteEntrySet()) {
                set(e.getLongKey(), e.getByteValue());
            }
        }

        public CompletedChunkLevels published() {
            return published;
        }

        public void set(long chunkPos, byte level) {
            int x = (int) chunkPos;
            int z = (int) (chunkPos >>> 32);
            long key = pageKey(x, z);
            int slot = slot(x, z);
            Page page = live.get(key);
            if (level == defaultLevel) {
                if (page == null || page.levels[slot] == defaultLevel) return;
                page.levels[slot] = defaultLevel;
                present--;
                if (--page.present == 0) live.remove(key);
            } else {
                if (page == null) {
                    page = new Page(defaultLevel);
                    live.put(key, page);
                }
                byte previous = page.levels[slot];
                if (previous == level) return;
                if (previous == defaultLevel) {
                    page.present++;
                    present++;
                }
                page.levels[slot] = level;
            }
            dirty.add(key);
        }

        public CompletedChunkLevels publish() {
            return publish(null, null);
        }

        /**
         * Publishes the mirror and notifies {@code entered} of chunks newly matching {@code entering}
         * before returning the snapshot, so {@link NewlyTickingChunks} stamps chunks before workers see them.
         */
        public CompletedChunkLevels publish(IntPredicate entering, LongConsumer entered) {
            if (dirty.isEmpty()) return published;
            // clone() copies the table as-is: no rehash, and no fastutil
            // primary-clustering blowup from re-inserting in table order.
            Long2ObjectOpenHashMap<byte[]> next = published.pages.clone();
            for (LongIterator it = dirty.iterator(); it.hasNext(); ) {
                long key = it.nextLong();
                Page page = live.get(key);
                if (entering != null) {
                    reportEntering(key, published.pages.get(key), page == null ? null : page.levels, defaultLevel,
                            entering, entered);
                }
                if (page == null) next.remove(key);
                else next.put(key, page.levels.clone());
            }
            dirty.clear();
            published = new CompletedChunkLevels(next, defaultLevel);
            return published;
        }
    }

    /** A missing page holds the default level everywhere. */
    private static void reportEntering(long pageKey, byte[] before, byte[] after, byte defaultLevel,
                                       IntPredicate entering, LongConsumer entered) {
        int baseX = ((int) pageKey) << PAGE_SHIFT;
        int baseZ = ((int) (pageKey >>> 32)) << PAGE_SHIFT;
        for (int i = 0; i < PAGE_AREA; i++) {
            boolean was = entering.test(before == null ? defaultLevel : before[i]);
            boolean is = entering.test(after == null ? defaultLevel : after[i]);
            if (is && !was) entered.accept(pack(baseX + (i & PAGE_MASK), baseZ + (i >>> PAGE_SHIFT)));
        }
    }

    private static final class Page {
        final byte[] levels = new byte[PAGE_AREA];
        int present;

        Page(byte defaultLevel) {
            Arrays.fill(levels, defaultLevel);
        }
    }
}
