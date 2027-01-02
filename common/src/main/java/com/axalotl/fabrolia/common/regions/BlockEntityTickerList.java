package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.level.block.entity.TickingBlockEntity;

import java.lang.invoke.VarHandle;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/** Immutable cell snapshot: a wrapper and its registration order are published together. */
public final class BlockEntityTickerList extends AbstractList<TickingBlockEntity> implements RandomAccess {
    private final TickingBlockEntity[] tickers;
    private final long[] sequences;
    final long chunk;
    final SleepState sleep;
    private int[] awake;
    private long scannedWakes = -1;
    private static final int[] NO_AWAKE = new int[0];
    // Walk small lists; refresh a cached head when a quarter of its candidates sleep.
    private static final int MIN_SLEEP_LIST = 32;
    /** The pass owning this chunk looks once for tickers that were removed before they were listed. */
    volatile boolean checkAfterRebuild;

    private BlockEntityTickerList(TickingBlockEntity[] tickers, long[] sequences, long chunk,
                                  boolean checkAfterRebuild, SleepState sleep) {
        this.tickers = tickers;
        this.sequences = sequences;
        this.chunk = chunk;
        this.checkAfterRebuild = checkAfterRebuild;
        this.sleep = sleep;
    }

    @Override public TickingBlockEntity get(int index) { return tickers[index]; }
    @Override public int size() { return tickers.length; }

    BlockEntityTickerList append(TickingBlockEntity ticker, long sequence) {
        int size = tickers.length;
        TickingBlockEntity[] nextTickers = Arrays.copyOf(tickers, size + 1);
        long[] nextSequences = Arrays.copyOf(sequences, size + 1);
        nextTickers[size] = ticker;
        nextSequences[size] = sequence;
        return new BlockEntityTickerList(nextTickers, nextSequences, chunk, chunk != BlockEntityTickerChunk.LIVE_POSITION, sleep);
    }

    static BlockEntityTickerList singleton(TickingBlockEntity ticker, long sequence) {
        return singleton(ticker, sequence, BlockEntityTickerChunk.LIVE_POSITION);
    }

    static BlockEntityTickerList singleton(TickingBlockEntity ticker, long sequence, long chunk) {
        return new BlockEntityTickerList(new TickingBlockEntity[]{ticker}, new long[]{sequence}, chunk,
                chunk != BlockEntityTickerChunk.LIVE_POSITION, newSleepState(chunk));
    }

    BlockEntityTickerList without(Set<TickingBlockEntity> removed) {
        Builder next = new Builder(tickers.length);
        for (int i = 0; i < tickers.length; i++) {
            if (!removed.contains(tickers[i])) next.add(tickers[i], sequences[i]);
        }
        return next.size == tickers.length ? this : next.build(chunk, checkAfterRebuild, sleep);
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
            return build(chunk, checkAfterRebuild, newSleepState(chunk));
        }

        BlockEntityTickerList build(long chunk, boolean checkAfterRebuild, SleepState sleep) {
            return new BlockEntityTickerList(Arrays.copyOf(tickers, size), Arrays.copyOf(sequences, size),
                    chunk, checkAfterRebuild, sleep);
        }
    }

    public long sequenceAt(int index) {
        return sequences[index];
    }

    private static SleepState newSleepState(long chunk) {
        return chunk == BlockEntityTickerChunk.LIVE_POSITION ? null : new SleepState();
    }

    private int[] awakeIndexes() {
        long wakes = sleep.wakes.get();
        if (scannedWakes == wakes) return awake;
        int first = 0;
        while (first < tickers.length && !canOmit(first)) first++;
        if (first == tickers.length) {
            awake = null;
        } else {
            int[] indexes = null;
            int count = first;
            for (int i = first + 1; i < tickers.length; i++) {
                if (canOmit(i)) continue;
                if (indexes == null) {
                    indexes = new int[tickers.length - 1];
                    for (int j = 0; j < first; j++) indexes[j] = j;
                }
                indexes[count++] = i;
            }
            if (count == 0) {
                awake = NO_AWAKE;
            } else if (indexes == null) {
                awake = new int[first];
                for (int i = 0; i < first; i++) awake[i] = i;
            } else {
                awake = count == indexes.length ? indexes : Arrays.copyOf(indexes, count);
            }
            for (int i = 0, next = 0; i < tickers.length; i++) {
                if (next < awake.length && awake[next] == i) next++;
                else LithiumBlockEntityTickTime.defer(tickers[i], sleep, sequences[i]);
            }
            // Paired with wake: an unowned wake sees its visit, or this recheck sees its cleared flag.
            VarHandle.fullFence();
            boolean woke = false;
            for (int i = 0, next = 0; i < tickers.length; i++) {
                if (next < awake.length && awake[next] == i) {
                    next++;
                } else if (!LithiumBlockEntityTickTime.isSleeping(tickers[i])) {
                    LithiumBlockEntityTickTime.wake((LithiumBlockEntityTickTime.Ticker) tickers[i]);
                    woke = true;
                }
            }
            if (woke) {
                scannedWakes = -1;
                return awake;
            }
        }
        scannedWakes = wakes;
        return awake;
    }

    private boolean canOmit(int i) {
        return LithiumBlockEntityTickTime.canOmit(tickers[i]);
    }

    enum Admission { SKIP, REMOVAL_ONLY, FULL_TICK, TICK }

    /** Pass data is guarded by chunk ownership. The active pass publishes its mutation inbox. */
    static final class SleepState {
        final AtomicLong wakes = new AtomicLong();
        volatile Merge active;
        BlockEntityTickerList list;
        int[] indexes;
        long serial;
        long latestTime;
        long latestThrough;
        long previousTime;
        long previousThrough;

        void open(Merge pass, BlockEntityTickerList list, int[] indexes) {
            previousTime = latestTime;
            previousThrough = latestThrough;
            latestTime = pass.passTime;
            serial++;
            this.list = list;
            this.indexes = indexes;
            active = pass;
        }

        void close(long through) {
            latestThrough = through;
            active = null;
            list = null;
            indexes = null;
        }

        long visited(long sequence) {
            Merge pass = active;
            if (serial != 0 && sequence <= (pass == null ? latestThrough : pass.last)) return serial;
            return serial > 1 && sequence <= previousThrough ? serial - 1 : 0;
        }

        void signal(long sequence) {
            Merge pass = active;
            if (pass != null) pass.mutations.add(new Mutation(this, sequence));
        }
    }

    private record Mutation(SleepState state, long sequence) {}

    /** K-way merge with one reusable head per cell, not one allocation per wrapper.
     * Generic/foreign lists retain the historical missing-sequence MIN_VALUE rule.
     * Equal heads use the same PriorityQueue poll/reinsert discipline as before. */
    public static final class Merge {
        private Head[] heap;
        private int size;
        private final Map<TickingBlockEntity, Long> fallbackSequences;
        private Head current;
        private final long passTime;
        private ConcurrentLinkedQueue<Mutation> mutations;
        private long last;

        Merge(List<? extends List<TickingBlockEntity>> lists, Map<TickingBlockEntity, Long> fallbackSequences) {
            this(lists, fallbackSequences, list -> Admission.TICK, Long.MIN_VALUE);
        }

        Merge(List<? extends List<TickingBlockEntity>> lists, Map<TickingBlockEntity, Long> fallbackSequences,
              Function<List<TickingBlockEntity>, Admission> admit, long after) {
            this(lists, fallbackSequences, admit, after, LithiumBlockEntityTickTime.NONE);
        }

        Merge(List<? extends List<TickingBlockEntity>> lists, Map<TickingBlockEntity, Long> fallbackSequences,
              Function<List<TickingBlockEntity>, Admission> admit, long after, long passTime) {
            this.fallbackSequences = fallbackSequences;
            this.passTime = passTime;
            last = after;
            heap = new Head[Math.max(1, lists.size())];
            for (int i = 0; i < lists.size(); i++) {
                List<TickingBlockEntity> list = lists.get(i);
                if (list == null || list.isEmpty()) continue;
                Admission admission = admit.apply(list);
                if (admission == Admission.SKIP) continue;
                Head head = new Head(list, admission == Admission.REMOVAL_ONLY);
                if (passTime != LithiumBlockEntityTickTime.NONE && head.indexed != null && head.indexed.sleep != null
                        && head.indexed.size() >= MIN_SLEEP_LIST) {
                    if (admission == Admission.TICK) {
                        head.compacting = true;
                        head.indexes = head.indexed.awakeIndexes();
                        if (head.indexes != null) {
                            if (mutations == null) mutations = new ConcurrentLinkedQueue<>();
                            head.indexed.sleep.open(this, head.indexed, head.indexes);
                        }
                    } else {
                        head.indexed.scannedWakes = -1;
                    }
                }
                if (after != Long.MIN_VALUE) head.index = after(head.indexed, after);
                offerNext(head);
            }
        }

        boolean advance() {
            if (mutations != null) drainMutations();
            if (current != null && !current.single) {
                current.index++;
                offerNext(current);
            }
            do {
                current = poll();
                if (current == null) return false;
            } while (current.indexes != null && current.indexed.sleep.active != this
                    || current.single && (current.sequence <= last || current.indexed.sleep.active != this));
            last = current.sequence;
            return true;
        }

        private static int after(BlockEntityTickerList list, long sequence) {
            int cut = Arrays.binarySearch(list.sequences, sequence);
            return cut >= 0 ? cut + 1 : -cut - 1;
        }

        private void offerNext(Head head) {
            if (head.indexes != null && head.indexed.sleep.active != this) return;
            int limit = head.indexes == null ? head.list.size() : head.indexes.length;
            if (head.index >= limit) return;
            head.sequence = sequence(head);
            offer(head);
        }

        private void drainMutations() {
            Mutation mutation;
            while ((mutation = mutations.poll()) != null) {
                SleepState state = mutation.state;
                if (state.active != this) continue;
                var list = state.list;
                long sequence = mutation.sequence;
                if (sequence == Long.MIN_VALUE) {
                    state.close(last);
                    list.scannedWakes = -1;
                    var head = new Head(list, false);
                    head.index = after(list, last);
                    offerNext(head);
                } else if (sequence > last) {
                    int index = Arrays.binarySearch(list.sequences, sequence);
                    if (index < 0 || Arrays.binarySearch(state.indexes, index) >= 0) continue;
                    var head = new Head(list, false);
                    head.single = true;
                    head.index = index;
                    head.sequence = sequence;
                    offer(head);
                }
            }
        }

        void close(List<? extends List<TickingBlockEntity>> lists, boolean completed) {
            if (mutations == null) return;
            for (var list : lists) {
                if (list instanceof BlockEntityTickerList indexed && indexed.sleep != null
                        && indexed.sleep.active == this) {
                    indexed.sleep.close(completed ? Long.MAX_VALUE : last);
                }
            }
        }

        void noteSleep(TickingBlockEntity ticker) {
            if (current.compacting && LithiumBlockEntityTickTime.isSleeping(ticker)
                    && ++current.sleepers >= Math.max(1, (current.indexes == null
                            ? current.list.size() : current.indexes.length) / 4)) {
                current.indexed.scannedWakes = -1;
                current.compacting = false;
            }
        }

        public long sequence() {
            return current.sequence;
        }

        TickingBlockEntity ticker() {
            return current.indexed == null
                    ? current.list.get(current.index)
                    : current.indexed.tickers[current.tickerIndex()];
        }

        List<TickingBlockEntity> list() {
            return current.list;
        }

        boolean removalOnly() {
            return current.removalOnly;
        }

        private long sequence(Head head) {
            if (head.indexed != null) return head.indexed.sequences[head.tickerIndex()];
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
            int[] indexes;
            int index;
            int sleepers;
            long sequence;
            boolean single;
            boolean compacting;

            int tickerIndex() {
                return indexes == null ? index : indexes[index];
            }

            Head(List<TickingBlockEntity> list, boolean removalOnly) {
                this.list = list;
                this.removalOnly = removalOnly;
                indexed = list instanceof BlockEntityTickerList snapshot ? snapshot : null;
            }
        }
    }
}
