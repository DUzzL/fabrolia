package com.axalotl.fabrolia.common.regions;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Pure MC-free rule spacing falling-block loads crossing an End portal so each load waits until
 * earlier loads for the same platform have landed (entity removed) or ticked at least as many times
 * as the source ticks separating them. Arrivals without both a platform regeneration and a falling
 * block pass immediately.
 */
public final class EndPlatformHandoff {
    private EndPlatformHandoff() {}

    /** Source tick sentinel for blocks already airborne before a restart (only landing counts). */
    private static final long UNKNOWN = -1L;

    /** Index-addressable view of the queued arrival prefix under decision. */
    public interface Ops {
        int size();
        long sourceDomain(int i);
        long sourceTick(int i);
        long chunkKey(int i);
        boolean isRegen(int i);
        /** Non-null iff this op inserts a falling-block entity whose landing the gate tracks. */
        Object landingHandle(int i);
    }

    /** Save/rebind snapshot with opaque entity handles. */
    public record Landing(long chunkKey, Object handle) {}

    /**
     * Per-destination-level airborne-member tracker. Lives on {@link RegionizedServer} (not on an
     * island) so island merge/rebuild churn cannot drop the airborne cohort. All methods synchronized.
     */
    public static final class Tracker {
        private record Entry(Object handle, long sourceTick, int age) {}

        private final Predicate<Object> settled;
        private final ToIntFunction<Object> age;
        private final HashMap<Long, ArrayList<Entry>> airborneByChunk = new HashMap<>(4);

        public Tracker(Predicate<Object> settled, ToIntFunction<Object> age) {
            this.settled = settled;
            this.age = age;
        }

        /** Register a block that was airborne at {@code chunkKey} before a restart. */
        public void track(long chunkKey, Object handle) {
            track(chunkKey, handle, UNKNOWN);
        }

        synchronized void track(long chunkKey, Object handle, long sourceTick) {
            airborneByChunk.computeIfAbsent(chunkKey, k -> new ArrayList<>(12))
                    .add(new Entry(handle, sourceTick, sourceTick == UNKNOWN ? 0 : age.applyAsInt(handle)));
        }

        /** True when a load from {@code sourceTick} may regenerate {@code chunkKey}; purges landed blocks. */
        synchronized boolean mayFollow(long chunkKey, long sourceTick) {
            ArrayList<Entry> earlier = airborneByChunk.get(chunkKey);
            if (earlier == null) return true;
            purge(earlier);
            if (earlier.isEmpty()) {
                airborneByChunk.remove(chunkKey);
                return true;
            }
            for (Entry block : earlier) {
                if (block.sourceTick == UNKNOWN
                        || age.applyAsInt(block.handle) - block.age < sourceTick - block.sourceTick) {
                    return false;
                }
            }
            return true;
        }

        /** Drop settled entries everywhere so stopped machines do not retain their last cohort. */
        public synchronized void sweep() {
            Iterator<ArrayList<Entry>> it = airborneByChunk.values().iterator();
            while (it.hasNext()) {
                ArrayList<Entry> list = it.next();
                purge(list);
                if (list.isEmpty()) it.remove();
            }
        }

        public synchronized int trackedCount() {
            int n = 0;
            for (ArrayList<Entry> l : airborneByChunk.values()) n += l.size();
            return n;
        }

        public synchronized List<Landing> snapshot() {
            sweep();
            ArrayList<Landing> result = new ArrayList<>();
            airborneByChunk.forEach((chunk, entries) -> {
                for (Entry entry : entries) result.add(new Landing(chunk, entry.handle()));
            });
            return result;
        }

        private void purge(ArrayList<Entry> list) {
            list.removeIf(e -> settled.test(e.handle()));
        }
    }

    /**
     * Returns a release mask for the prefix: true = publish now, false = hold (order preserved).
     * A held load holds later loads from the same or later source tick; a released load's blocks
     * are tracked immediately before later loads in the same head are evaluated.
     */
    public static boolean[] selectReleasable(Ops ops, Tracker tracker) {
        int n = ops.size();
        boolean[] release = new boolean[n];
        Arrays.fill(release, true);
        if (n == 0 || tracker == null) return release;
        HashMap<Long, Long> heldTicks = null; // by chunk, first held source tick
        int i = 0;
        while (i < n) {
            int j = i;
            long tick = ops.sourceTick(i);
            long dom = ops.sourceDomain(i);
            if (tick >= 0) {
                while (j + 1 < n && ops.sourceTick(j + 1) == tick && ops.sourceDomain(j + 1) == dom) {
                    j++;
                }
            }
            boolean hasRegen = false;
            boolean hasHandle = false;
            for (int k = i; k <= j; k++) {
                hasRegen |= ops.isRegen(k);
                hasHandle |= ops.landingHandle(k) != null;
            }
            if (hasRegen && hasHandle) {
                boolean hold = false;
                for (int k = i; k <= j && !hold; k++) {
                    long c = ops.chunkKey(k);
                    Long held = heldTicks == null ? null : heldTicks.get(c);
                    hold = held != null && tick >= held || ops.isRegen(k) && !tracker.mayFollow(c, tick);
                }
                if (hold) {
                    if (heldTicks == null) heldTicks = new HashMap<>(4);
                    for (int k = i; k <= j; k++) {
                        release[k] = false;
                        heldTicks.merge(ops.chunkKey(k), tick, Math::min);
                    }
                } else {
                    // Track before any later load at this head is evaluated.
                    for (int k = i; k <= j; k++) {
                        Object h = ops.landingHandle(k);
                        if (h != null) tracker.track(ops.chunkKey(k), h, tick);
                    }
                }
            }
            i = j + 1;
        }
        return release;
    }
}
