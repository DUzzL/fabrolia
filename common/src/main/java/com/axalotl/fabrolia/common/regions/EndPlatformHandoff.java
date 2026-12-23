package com.axalotl.fabrolia.common.regions;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Keeps loads of falling blocks that cross an End portal as far apart at the End platform as they left
 * their source. Pure logic, no Minecraft types, so the whole rule is unit-testable.
 *
 * <p>Every falling block that crosses regenerates the platform ({@code createEndPlatform}). That pops the
 * block an earlier load has placed there, which is the harvest of a sand duper, but it never touches a
 * block that is still in the air. In vanilla all levels share one clock: The End ticks an arrived load
 * exactly as often before the next one comes as their source ticks between the two. Islands have clocks
 * of their own. When The End is behind, loads that left their source ticks apart wait in one queue;
 * released together, the second would regenerate the platform before the first has landed on it, and then
 * collide with its blocks.
 *
 * <h2>The rule</h2>
 *
 * A <i>load</i> is a run of arrivals of one source tick with a platform regeneration and a falling block
 * in it. It waits until every block of the earlier loads of the same platform has landed or has ticked
 * at least as often as the source did between the two loads.
 * <ul>
 *   <li>The blocks themselves are the clock, so it does not matter which island, or Main, owns the
 *       platform, how fast that one runs, and when it changes.</li>
 *   <li>Source ticks of all islands count the same world time, so the loads of several machines
 *       interleave as in vanilla, and those of one tick arrive in one tick.</li>
 *   <li>A block has landed when its entity is gone: it removes itself in the tick in which it places its
 *       block, breaks or drops. A load whose predecessors have all landed never waits, so a queue also
 *       gets shorter again. For blocks that were airborne at a restart, only this counts.</li>
 * </ul>
 *
 * <p>Nothing else waits here. Arrivals without a regeneration (Nether portals, items, mobs, carts) pass,
 * and so does a regeneration without a falling block: a player or mob walking into The End needs its
 * platform now, also in vanilla while a load is in the air.
 */
public final class EndPlatformHandoff {

    private EndPlatformHandoff() {}

    /** The {@link Tracker} entry of a block whose source tick is not known. */
    private static final long UNKNOWN = -1L;

    /** Index-addressable view of the queued arrival prefix under decision. */
    public interface Ops {
        int size();
        /** Clock domain of the op's source epoch; 0 = wall. */
        long sourceDomain(int i);
        /** Source simulation epoch, or negative if unknown. */
        long sourceTick(int i);
        /** Destination chunk key of the op. */
        long chunkKey(int i);
        /** True for an End-platform regeneration op. */
        boolean isRegen(int i);
        /** Non-null iff this op inserts a falling-block entity whose landing
         *  the gate must observe; the handle is opaque to this class. */
        Object landingHandle(int i);
    }

    /** Save/rebind snapshot. Handles remain opaque to this MC-free rule. */
    public record Landing(long chunkKey, Object handle) {}

    /**
     * Per-destination-LEVEL airborne-member tracker. Lives on
     * {@link RegionizedServer} (not on an island) deliberately: island
     * merge/rebuild churn — which player movement causes — retires islands and
     * reroutes their queues, and a per-island tracker would forget the airborne
     * cohort at exactly the moment the player-at-source failure mode strikes.
     * Level identity is stable.
     *
     * <p>Thread-safety: all methods synchronized; the maps are tiny (one entry
     * per End platform with in-flight machine traffic — almost always 0 or 1).
     */
    public static final class Tracker {
        /** @param age the age of the block at its release */
        private record Entry(Object handle, long sourceTick, int age) {}

        private final Predicate<Object> settled;
        private final ToIntFunction<Object> age;
        private final HashMap<Long, ArrayList<Entry>> airborneByChunk = new HashMap<>(4);

        /**
         * @param settled whether a block has landed
         * @param age     how often a block has ticked
         */
        public Tracker(Predicate<Object> settled, ToIntFunction<Object> age) {
            this.settled = settled;
            this.age = age;
        }

        /** Register a block that was airborne at {@code chunkKey} before a restart: only its landing counts. */
        public void track(long chunkKey, Object handle) {
            track(chunkKey, handle, UNKNOWN);
        }

        /** Register a block of a load that left its source at {@code sourceTick} and is released now. */
        synchronized void track(long chunkKey, Object handle, long sourceTick) {
            airborneByChunk.computeIfAbsent(chunkKey, k -> new ArrayList<>(12))
                    .add(new Entry(handle, sourceTick, sourceTick == UNKNOWN ? 0 : age.applyAsInt(handle)));
        }

        /**
         * True when a load that left its source at {@code sourceTick} may regenerate the platform at
         * {@code chunkKey} now. Purges the blocks that have landed.
         */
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

        /** Drop settled entries everywhere (main-tick housekeeping so a
         *  machine that stops forever doesn't strongly retain its last cohort). */
        public synchronized void sweep() {
            Iterator<ArrayList<Entry>> it = airborneByChunk.values().iterator();
            while (it.hasNext()) {
                ArrayList<Entry> list = it.next();
                purge(list);
                if (list.isEmpty()) {
                    it.remove();
                }
            }
        }

        /** Diagnostics/tests: total tracked (possibly settled-but-unpurged) members. */
        public synchronized int trackedCount() {
            int n = 0;
            for (ArrayList<Entry> l : airborneByChunk.values()) {
                n += l.size();
            }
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
     * Decide, op by op, which of the causally-releasable prefix actually
     * publishes at this head. Returns a mask: {@code mask[i]} true = release op
     * {@code i} now; false = leave it queued (order preserved) for a later head.
     *
     * <p>A load that is held also holds the loads behind it that left their source at the same time or
     * later. The blocks of a released load count as airborne IMMEDIATELY, so a second load at the same
     * head has to come from the same source tick.
     */
    public static boolean[] selectReleasable(Ops ops, Tracker tracker) {
        int n = ops.size();
        boolean[] release = new boolean[n];
        java.util.Arrays.fill(release, true);
        if (n == 0 || tracker == null) {
            return release;
        }
        HashMap<Long, Long> heldTicks = null; // by chunk, the first held source tick; the rare path
        int i = 0;
        while (i < n) {
            int j = i;
            long tick = ops.sourceTick(i);
            long dom = ops.sourceDomain(i);
            if (tick >= 0) {
                while (j + 1 < n && ops.sourceTick(j + 1) == tick
                        && ops.sourceDomain(j + 1) == dom) {
                    j++;
                }
            }
            boolean hasRegen = false;
            boolean hasHandle = false;
            for (int k = i; k <= j; k++) {
                hasRegen |= ops.isRegen(k);
                hasHandle |= ops.landingHandle(k) != null;
            }
            if (hasRegen && hasHandle) { // a load of falling blocks, so its tick is known
                boolean hold = false;
                for (int k = i; k <= j && !hold; k++) {
                    long c = ops.chunkKey(k);
                    Long held = heldTicks == null ? null : heldTicks.get(c);
                    hold = held != null && tick >= held
                            || ops.isRegen(k) && !tracker.mayFollow(c, tick);
                }
                if (hold) {
                    if (heldTicks == null) {
                        heldTicks = new HashMap<>(4);
                    }
                    for (int k = i; k <= j; k++) {
                        release[k] = false;
                        heldTicks.merge(ops.chunkKey(k), tick, Math::min);
                    }
                } else {
                    // Registered before any later load at this same head is evaluated.
                    for (int k = i; k <= j; k++) {
                        Object h = ops.landingHandle(k);
                        if (h != null) {
                            tracker.track(ops.chunkKey(k), h, tick);
                        }
                    }
                }
            }
            i = j + 1;
        }
        return release;
    }
}
