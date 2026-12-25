package com.axalotl.fabrolia.common.regions;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * Shares a unit coordinator's serial per-item pass with idle region workers.
 *
 * <p>The items are cut into contiguous ranges. The coordinator takes every range no
 * helper has started, and waits only for the started ones. A helper acts for the
 * coordinator for the length of its range, with the context a crowd carrier gets
 * ({@link RegionWorkerThread#principal}); it holds no claim of its own.
 */
final class IslandRanges {
    /** Below this a pass stays on its coordinator: the hand-off costs more than it saves. */
    static final int MIN_ITEMS = 512;
    static final int GRAIN = 128;

    private IslandRanges() {}

    /** Runs {@code task} over {@code [0, count)}, every index exactly once. */
    static void run(RegionWorkerThread owner, int count, int grain,
                    RegionScheduler.IntRangeTask task) {
        if (owner != null && count >= MIN_ITEMS && owner.allowsParallelCalculations()) {
            RegionWorkerPool pool = RegionWorkerPool.currentThreadCausalOwnerOrNull();
            if (pool != null) {
                RegionizedServer runtime = owner.unitRuntime;
                EpochDomain domain = owner.currentDomain;
                Region region = owner.currentRegion;
                IslandEntityPhaseScope scope = owner.exclusiveEntityPhase;
                if (pool.tryRunEntityCalculation(count, grain, (from, to) -> {
                    // The pool clears region, domain and scope on every carrier, the owner included.
                    RegionWorkerThread carrier = (RegionWorkerThread) Thread.currentThread();
                    RegionWorkerThread actingFor = carrier.actingFor;
                    RegionizedServer previousRuntime = carrier.unitRuntime;
                    if (carrier != owner) carrier.actingFor = owner;
                    carrier.unitRuntime = runtime;
                    carrier.currentDomain = domain;
                    carrier.currentRegion = region;
                    carrier.exclusiveEntityPhase = scope;
                    try {
                        task.run(from, to);
                    } finally {
                        carrier.exclusiveEntityPhase = null;
                        carrier.currentRegion = null;
                        carrier.currentDomain = null;
                        carrier.unitRuntime = previousRuntime;
                        carrier.actingFor = actingFor;
                    }
                })) return;
            }
        }
        task.run(0, count);
    }

    /**
     * A pass whose output order is visible: each item's output is captured on any
     * participant and published by the coordinator strictly in index order, between
     * the items which may only run on the coordinator. Reusable by one coordinator.
     */
    static final class Ordered {
        private static final int NOT_REACHED = 0;
        private static final int SERIAL = -1;

        /** {@link #NOT_REACHED}, {@link #SERIAL}, or the journal size behind the item, plus one. */
        private int[] ends = new int[0];
        /** The journal of the range which starts at this index. */
        private Range[] ranges = new Range[0];

        interface Items<S> {
            /** State confined to one range. */
            S newRange();

            /** Any participant. False leaves the item, untouched, to {@link #serial}. */
            boolean capture(int index, S range, ArrayList<Object> journal);

            /** Coordinator. {@code complete} is false for an item whose capture threw. */
            void publish(int index, ArrayList<Object> journal, int from, int to, boolean complete);

            /** Coordinator. */
            void serial(int index);
        }

        private static final class Range {
            final ArrayList<Object> journal;
            int failedAt = -1;
            Throwable failure;

            Range(int capacity) {
                journal = new ArrayList<>(capacity);
            }
        }

        /**
         * A failed capture stops the publication behind its own captured output, as a
         * serial pass would: every earlier item is published, no later one is.
         */
        <S> void run(RegionWorkerThread owner, int count, int grain, Items<S> items) {
            if (ends.length < count) {
                ends = new int[count];
                ranges = new Range[count];
            }
            Throwable joined = null;
            Throwable failure = null;
            try {
                try {
                    IslandRanges.run(owner, count, grain, (from, to) -> capture(items, from, to));
                } catch (Throwable thrown) {
                    joined = thrown;
                }
                publish(items, count);
            } catch (Throwable thrown) {
                failure = thrown;
            } finally {
                Arrays.fill(ends, 0, count, NOT_REACHED);
                Arrays.fill(ranges, 0, count, null);
            }
            if (failure == null) failure = joined;
            else if (joined != null) failure = FailStops.mergeFailure(failure, joined);
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }

        private <S> void capture(Items<S> items, int from, int to) {
            Range range = new Range(2 * (to - from));
            ranges[from] = range;
            int i = from;
            try {
                S state = items.newRange();
                for (; i < to; i++) {
                    ends[i] = items.capture(i, state, range.journal) ? range.journal.size() + 1 : SERIAL;
                }
            } catch (Throwable thrown) {
                range.failure = thrown;
                range.failedAt = i;
                ends[i] = range.journal.size() + 1;
            }
        }

        private <S> void publish(Items<S> items, int count) {
            Range range = null;
            int at = 0;
            for (int i = 0; i < count; i++) {
                if (ranges[i] != null) {
                    range = ranges[i];
                    at = 0;
                }
                int end = ends[i];
                // A range cancelled by a failed join: nothing behind it may be published.
                if (end == NOT_REACHED) return;
                if (end == SERIAL) {
                    items.serial(i);
                    continue;
                }
                boolean complete = range.failedAt != i;
                items.publish(i, range.journal, at, end - 1, complete);
                at = end - 1;
                if (!complete) FailStops.<RuntimeException>rethrow(range.failure);
            }
        }
    }
}
