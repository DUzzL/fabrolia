package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.block.entity.TickingBlockEntity;

import java.util.List;
import java.util.Set;

/** A cell's immutable, independently admitted chunk lists, plus its live-position remainder. */
final class BlockEntityTickerCell {
    private final Long2ObjectOpenHashMap<BlockEntityTickerList> chunks;
    private final int size;

    private BlockEntityTickerCell(Long2ObjectOpenHashMap<BlockEntityTickerList> chunks, int size) {
        this.chunks = chunks;
        this.size = size;
    }

    BlockEntityTickerCell append(long chunk, TickingBlockEntity ticker, long sequence) {
        var next = chunks.clone();
        var previous = next.get(chunk);
        next.put(chunk, previous == null
                ? BlockEntityTickerList.singleton(ticker, sequence, chunk)
                : previous.append(ticker, sequence));
        return new BlockEntityTickerCell(next, size + 1);
    }

    static BlockEntityTickerCell singleton(long chunk, TickingBlockEntity ticker, long sequence) {
        var chunks = new Long2ObjectOpenHashMap<BlockEntityTickerList>(1);
        chunks.put(chunk, BlockEntityTickerList.singleton(ticker, sequence, chunk));
        return new BlockEntityTickerCell(chunks, 1);
    }

    BlockEntityTickerCell without(Set<TickingBlockEntity> removed) {
        var next = new Long2ObjectOpenHashMap<BlockEntityTickerList>(chunks.size());
        int liveSize = 0;
        for (var entry : chunks.long2ObjectEntrySet()) {
            var live = entry.getValue().without(removed);
            if (!live.isEmpty()) next.put(entry.getLongKey(), live);
            liveSize += live.size();
        }
        return new BlockEntityTickerCell(next, liveSize);
    }

    int size() {
        return size;
    }

    boolean isEmpty() {
        return chunks.isEmpty();
    }

    boolean containsChunk(long chunk) {
        return chunks.containsKey(chunk);
    }

    BlockEntityTickerList chunk(long key) {
        return chunks.get(key);
    }

    void collect(List<BlockEntityTickerList> lists) {
        for (var it = chunks.values().iterator(); it.hasNext(); ) lists.add(it.next());
    }

    BlockEntityTickerList positionless() {
        return chunks.get(BlockEntityTickerChunk.LIVE_POSITION);
    }

    static final class Builder {
        private final Long2ObjectOpenHashMap<BlockEntityTickerList.Builder> chunks = new Long2ObjectOpenHashMap<>();
        private int size;

        void add(long chunk, TickingBlockEntity ticker, long sequence) {
            var list = chunks.get(chunk);
            if (list == null) {
                list = new BlockEntityTickerList.Builder(4);
                chunks.put(chunk, list);
            }
            list.add(ticker, sequence);
            size++;
        }

        BlockEntityTickerCell build() {
            return build(null);
        }

        BlockEntityTickerCell build(BlockEntityTickerCell previous) {
            var built = new Long2ObjectOpenHashMap<BlockEntityTickerList>(chunks.size());
            for (var entry : chunks.long2ObjectEntrySet()) {
                long chunk = entry.getLongKey();
                boolean indexed = chunk != BlockEntityTickerChunk.LIVE_POSITION;
                BlockEntityTickerList old = previous == null ? null : previous.chunk(chunk);
                var list = entry.getValue();
                built.put(chunk, old == null ? list.build(chunk, indexed) : list.build(chunk, indexed, old.sleep));
            }
            return new BlockEntityTickerCell(built, size);
        }
    }
}
