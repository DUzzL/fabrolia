package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.level.block.entity.TickingBlockEntity;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.Set;
import java.util.function.Function;

/** Immutable cell snapshot: a wrapper and its registration order are published together. */
public final class BlockEntityTickerList extends AbstractList<TickingBlockEntity> implements RandomAccess {
    private final TickingBlockEntity[] tickers;
    private final long[] sequences;
    final long chunk;
    /** The pass owning this chunk looks once for tickers that were removed before they were listed. */
    volatile boolean checkAfterRebuild;

    private BlockEntityTickerList(TickingBlockEntity[] tickers, long[] sequences, long chunk,
                                  boolean checkAfterRebuild) {
        this.tickers = tickers;
        this.sequences = sequences;
        this.chunk = chunk;
        this.checkAfterRebuild = checkAfterRebuild;
    }

    @Override public TickingBlockEntity get(int index) { return tickers[index]; }
    @Override public int size() { return tickers.length; }

    BlockEntityTickerList append(TickingBlockEntity ticker, long sequence) {
        int size = tickers.length;
        TickingBlockEntity[] nextTickers = Arrays.copyOf(tickers, size + 1);
        long[] nextSequences = Arrays.copyOf(sequences, size + 1);
        nextTickers[size] = ticker;
        nextSequences[size] = sequence;
        return new BlockEntityTickerList(nextTickers, nextSequences, chunk, chunk != BlockEntityTickerChunk.LIVE_POSITION);
    }

    static BlockEntityTickerList singleton(TickingBlockEntity ticker, long sequence) {
        return singleton(ticker, sequence, BlockEntityTickerChunk.LIVE_POSITION);
    }

    static BlockEntityTickerList singleton(TickingBlockEntity ticker, long sequence, long chunk) {
        return new BlockEntityTickerList(new TickingBlockEntity[]{ticker}, new long[]{sequence}, chunk,
                chunk != BlockEntityTickerChunk.LIVE_POSITION);
    }

    BlockEntityTickerList without(Set<TickingBlockEntity> removed) {
        Builder next = new Builder(tickers.length);
        for (int i = 0; i < tickers.length; i++) {
            if (!removed.contains(tickers[i])) next.add(tickers[i], sequences[i]);
        }
        return next.size == tickers.length ? this : next.build(chunk, checkAfterRebuild);
    }

    /** Main-only bulk builder. A build never lends its mutable arrays to readers. */
    static final class Builder {
        private TickingBlockEntity[] tickers;
        private long[] sequences;
        private int size;

        Builder(int capacity) {
            tickers = new TickingBlockEntity[capacity];
            sequences = new long[capacity];
        }

        void add(TickingBlockEntity ticker, long sequence) {
            if (size == tickers.length) {
                int capacity = Math.max(8, size + (size >> 1));
                tickers = Arrays.copyOf(tickers, capacity);
                sequences = Arrays.copyOf(sequences, capacity);
            }
            tickers[size] = ticker;
            sequences[size++] = sequence;
        }

        BlockEntityTickerList build() {
            return build(BlockEntityTickerChunk.LIVE_POSITION, false);
        }

        BlockEntityTickerList build(long chunk, boolean checkAfterRebuild) {
            return new BlockEntityTickerList(Arrays.copyOf(tickers, size), Arrays.copyOf(sequences, size),
                    chunk, checkAfterRebuild);
        }
    }

    public long sequenceAt(int index) {
        return sequences[index];
    }

    enum Admission { SKIP, REMOVAL_ONLY, TICK }

    /** K-way merge with one reusable head per cell, not one allocation per wrapper.
     * Generic/foreign lists retain the historical missing-sequence MIN_VALUE rule.
     * Equal heads use the same PriorityQueue poll/reinsert discipline as before. */
    public static final class Merge {
        private Head[] heap;
        private int size;
        private final Map<TickingBlockEntity, Long> fallbackSequences;
        private Head current;

        Merge(List<? extends List<TickingBlockEntity>> lists, Map<TickingBlockEntity, Long> fallbackSequences) {
            this(lists, fallbackSequences, list -> Admission.TICK, Long.MIN_VALUE);
        }

        Merge(List<? extends List<TickingBlockEntity>> lists, Map<TickingBlockEntity, Long> fallbackSequences,
              Function<List<TickingBlockEntity>, Admission> admit, long after) {
            this.fallbackSequences = fallbackSequences;
            heap = new Head[Math.max(1, lists.size())];
            for (int i = 0; i < lists.size(); i++) {
                List<TickingBlockEntity> list = lists.get(i);
                if (list == null || list.isEmpty()) continue;
                Admission admission = admit.apply(list);
                if (admission == Admission.SKIP) continue;
                Head head = new Head(list, admission == Admission.REMOVAL_ONLY);
                if (after != Long.MIN_VALUE) {
                    int cut = Arrays.binarySearch(head.indexed.sequences, after);
                    head.index = cut >= 0 ? cut + 1 : -cut - 1;
                }
                if (head.index < list.size()) {
                    head.sequence = sequence(head);
                    offer(head);
                }
            }
        }

        boolean advance() {
            if (current != null && ++current.index < current.list.size()) {
                current.sequence = sequence(current);
                offer(current);
            }
            current = poll();
            return current != null;
        }

        public long sequence() {
            return current.sequence;
        }

        TickingBlockEntity ticker() {
            return current.indexed == null
                    ? current.list.get(current.index)
                    : current.indexed.tickers[current.index];
        }

        List<TickingBlockEntity> list() {
            return current.list;
        }

        boolean removalOnly() {
            return current.removalOnly;
        }

        private long sequence(Head head) {
            if (head.indexed != null) return head.indexed.sequences[head.index];
            Long sequence = fallbackSequences.get(head.list.get(head.index));
            return sequence == null ? Long.MIN_VALUE : sequence;
        }

        private void offer(Head head) {
            if (size == heap.length) heap = Arrays.copyOf(heap, size + (size >> 1) + 1);
            int at = size++;
            while (at > 0) {
                int parent = (at - 1) >>> 1;
                Head previous = heap[parent];
                if (head.sequence >= previous.sequence) break;
                heap[at] = previous;
                at = parent;
            }
            heap[at] = head;
        }

        private Head poll() {
            if (size == 0) return null;
            Head first = heap[0];
            Head last = heap[--size];
            heap[size] = null;
            if (size != 0) {
                int at = 0;
                int half = size >>> 1;
                while (at < half) {
                    int child = (at << 1) + 1;
                    Head smaller = heap[child];
                    int right = child + 1;
                    // Preserve PriorityQueue's left-child choice for equal keys.
                    if (right < size && smaller.sequence > heap[right].sequence) {
                        child = right;
                        smaller = heap[right];
                    }
                    if (last.sequence <= smaller.sequence) break;
                    heap[at] = smaller;
                    at = child;
                }
                heap[at] = last;
            }
            return first;
        }

        private static final class Head {
            final List<TickingBlockEntity> list;
            final BlockEntityTickerList indexed;
            final boolean removalOnly;
            int index;
            long sequence;

            Head(List<TickingBlockEntity> list, boolean removalOnly) {
                this.list = list;
                this.removalOnly = removalOnly;
                indexed = list instanceof BlockEntityTickerList snapshot ? snapshot : null;
            }
        }
    }
}
