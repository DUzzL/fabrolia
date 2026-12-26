package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongConsumer;

/** Main collects a single simulation wave. No ownership is resolved until the deferred arm.
 * Each published cell stays read-only for the lifetime of its worker task. */
public final class BlockTickPositions implements LongConsumer {
    private final RegionGrid grid;
    private final Long2ObjectOpenHashMap<Cell> cells = new Long2ObjectOpenHashMap<>(64);
    private long lastKey;
    private Cell last;

    public BlockTickPositions(RegionGrid grid) {
        this.grid = grid;
    }

    @Override
    public void accept(long pos) {
        long key = grid.keyFor(pos);
        if (last == null || key != lastKey) {
            last = cells.get(key);
            if (last == null) {
                last = new Cell(grid.shift);
                cells.put(key, last);
            }
            lastKey = key;
        }
        last.add(pos);
    }

    public int size() {
        return cells.size();
    }

    public Iterable<Long2ObjectMap.Entry<Cell>> entries() {
        return Long2ObjectMaps.fastIterable(cells);
    }

    public static final class Cell {
        private long base;
        private long bits;
        private LongArrayList ordered;

        private Cell(int shift) {
            if (shift != RegionGrid.DEFAULT_SHIFT) ordered = new LongArrayList(8);
        }

        private void add(long pos) {
            if (ordered == null) {
                // CompletedChunkLevels walks a 32x32 page row by row. Each aligned cell
                // (8x8 at most) lies entirely in one page, even for negative chunk coordinates.
                int x = (int) pos & 7;
                int z = (int) (pos >>> 32) & 7;
                int slot = (z << 3) | x;
                if (bits == 0) base = pos & ~0x00000007_00000007L;
                if ((bits >>> slot) == 0) {
                    bits |= 1L << slot;
                    return;
                }
                // Another chunk source can emit duplicates or a different order. Preserve
                // the entire prefix before switching this cell to an explicit sequence.
                var prefix = new LongArrayList(Long.bitCount(bits) + 1);
                forEach(prefix::add);
                ordered = prefix;
            }
            ordered.add(pos);
        }

        public int size() {
            return ordered == null ? Long.bitCount(bits) : ordered.size();
        }

        public void forEach(java.util.function.LongConsumer visit) {
            if (ordered != null) {
                for (int i = 0, n = ordered.size(); i < n; i++) visit.accept(ordered.getLong(i));
                return;
            }
            for (long remaining = bits; remaining != 0; remaining &= remaining - 1) {
                int slot = Long.numberOfTrailingZeros(remaining);
                visit.accept(base | (slot & 7) | ((long) (slot >>> 3) << 32));
            }
        }
    }
}
