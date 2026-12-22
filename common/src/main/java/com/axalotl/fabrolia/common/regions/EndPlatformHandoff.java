package com.axalotl.fabrolia.common.regions;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Narrow End-portal falling-block handoff barrier (2026-07-27, phase-drift
 * task). Pure logic — no Minecraft types — so the whole rule is unit-testable.
 *
 * <h2>The phase relationship the machine depends on</h2>
 *
 * The End-portal sand duper's product cycle is, per pair of consecutive
 * activations (cohorts) A then B:
 * <ol>
 *   <li>A's falling blocks tick at the destination until one lands and PLACES
 *       a block (the FallingBlockEntity discards itself on the same tick it
 *       places — placement and removal are one atomic entity tick);</li>
 *   <li>B's teleport runs {@code createEndPlatform(dropResources=true)}, which
 *       REMOVES A's placed block — that popped item is the harvest;</li>
 *   <li>B's falling blocks then tick over a clean platform.</li>
 * </ol>
 *
 * {@code createEndPlatform} cannot remove an airborne falling block. A machine
 * whose activations span a full fall depends on the order above even when the
 * destination runs behind. But a faster machine can legitimately have several
 * batches airborne in vanilla. Serializing every batch through a complete fall
 * makes such a stream build up indefinitely even at identical island rates.
 *
 * <p>For comparable source ticks, wait for each predecessor to land or to
 * simulate the interval between the two sends. A stalled entity makes no
 * progress. For unrelated clocks or a recovered airborne UUID without a
 * baseline, only its actual removal opens the gate.
 *
 * <h2>What is deliberately NOT held</h2>
 * <ul>
 *   <li>Cohorts with no platform regen (nether-portal transfers, items, mobs,
 *       minecarts anywhere) — never touched.</li>
 *   <li>Regen-only cohorts with no falling-block member (a player or mob
 *       walking into the End). Vanilla allows a crossing to regen mid-fall of
 *       an unrelated machine cohort, and it is harmless: nothing is placed
 *       yet, so nothing is lost, and the machine's own next cohort is still
 *       gated on the previous one's landing. Holding a player's regen would be
 *       actively wrong — the player's arrival is not staged, so their platform
 *       must regenerate immediately.</li>
 * </ul>
 * A wall-clock timeout may never manufacture a landing or entity progress.
 */
public final class EndPlatformHandoff {

    private EndPlatformHandoff() {}

    /** Published at the end of an actual falling-block tick, not at commonTick entry. */
    public interface Flight {
        int fabrolia$completedFalls();
    }

    /** Index-addressable view of the queued arrival prefix under decision. */
    public interface Ops {
        int size();
        /** Clock domain of the op's source epoch; 0 = wall. */
        long sourceDomain(int i);
        /** Source simulation epoch, or negative if unknown. */
        long sourceTick(int i);
        /** The send was sealed on Main's published game tick of the same number. */
        boolean aligned(int i);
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
        private record Entry(Object handle, long domain, long tick, boolean aligned, int initialTicks) {}

        private final Predicate<Object> settled;
        private final ToIntFunction<Object> entityTicks;
        private final HashMap<Long, ArrayList<Entry>> airborneByChunk = new HashMap<>(4);

        public Tracker(Predicate<Object> settled, ToIntFunction<Object> entityTicks) {
            this.settled = settled;
            this.entityTicks = entityTicks;
        }

        /** Recovery has an identity, but not the original publication-time age. */
        public void track(long chunkKey, Object handle) {
            track(chunkKey, handle, 0, -1, false);
        }

        synchronized void track(long chunkKey, Object handle, long domain, long tick, boolean aligned) {
            int baseline = tick < 0 ? 0 : entityTicks.applyAsInt(handle);
            airborneByChunk.computeIfAbsent(chunkKey, k -> new ArrayList<>(12))
                    .add(new Entry(handle, domain, tick, aligned, baseline));
        }

        /** Called under destination ownership, before inserting the next cohort. */
        synchronized boolean blocks(long chunkKey, long domain, long tick, boolean aligned) {
            if (!airborne(chunkKey)) return false;
            for (Entry e : airborneByChunk.get(chunkKey)) {
                // Separate clocks are comparable only for sends known to be on
                // Main's grid. A restart, missing stamp or clock rollback isn't progress.
                if (e.tick < 0 || tick < e.tick || (e.domain != domain && !(aligned && e.aligned))) return true;
                long age = (long) entityTicks.applyAsInt(e.handle) - e.initialTicks;
                if (age < tick - e.tick) return true;
            }
            return false;
        }

        /** True iff any tracked member at {@code chunkKey} has not yet settled.
         *  Purges settled entries as a side effect. */
        public synchronized boolean airborne(long chunkKey) {
            ArrayList<Entry> list = airborneByChunk.get(chunkKey);
            if (list == null) {
                return false;
            }
            purge(list);
            if (list.isEmpty()) {
                airborneByChunk.remove(chunkKey);
                return false;
            }
            return true;
        }

        /** Drop settled entries everywhere (main-tick housekeeping so a
         *  machine that stops forever doesn't strongly retain its last cohort). */
        public synchronized void sweep() {
            Iterator<java.util.Map.Entry<Long, ArrayList<Entry>>> it =
                    airborneByChunk.entrySet().iterator();
            while (it.hasNext()) {
                ArrayList<Entry> list = it.next().getValue();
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

        public synchronized java.util.List<Landing> snapshot() {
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
     * <p>Cohort = maximal run of consecutive ops sharing (sourceDomain,
     * sourceTick); unknown epochs (negative) are singleton cohorts. A cohort is
     * GATE-ELIGIBLE iff it contains a regen op AND at least one landing handle —
     * i.e. it is a machine falling-block cohort. Only gate-eligible cohorts can
     * ever be held:
     * <ul>
     *   <li>held if any predecessor still owes simulation steps to this regen, or</li>
     *   <li>held if an earlier gate-eligible cohort touching one of its chunks
     *       was held at this head (per-chunk FIFO between machine cohorts —
     *       cohort C must never overtake held cohort B for the same platform).</li>
     * </ul>
     * A cohort released with regen + members registers its members as airborne
     * IMMEDIATELY, so a second machine cohort at the same head is held rather
     * than double-published into one destination epoch.
     */
    public static boolean[] selectReleasable(Ops ops, Tracker tracker) {
        return selectReleasable(ops, tracker, null);
    }

    static boolean[] selectReleasable(Ops ops, Tracker tracker, Long heldPrefixChunk) {
        int n = ops.size();
        boolean[] release = new boolean[n];
        java.util.Arrays.fill(release, true);
        if (n == 0 || tracker == null) {
            return release;
        }
        HashSet<Long> heldChunks = null;
        if (heldPrefixChunk != null) {
            heldChunks = new HashSet<>(4);
            heldChunks.add(heldPrefixChunk);
        }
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
            if (hasRegen && hasHandle) { // machine falling-block cohort
                boolean hold = false;
                for (int k = i; k <= j && !hold; k++) {
                    long c = ops.chunkKey(k);
                    if (heldChunks != null && heldChunks.contains(c)) {
                        hold = true; // FIFO behind an earlier held machine cohort
                    } else if (ops.isRegen(k) && tracker.blocks(c, dom, tick, ops.aligned(i))) {
                        hold = true;
                    }
                }
                if (hold) {
                    if (heldChunks == null) {
                        heldChunks = new HashSet<>(4);
                    }
                    for (int k = i; k <= j; k++) {
                        release[k] = false;
                        heldChunks.add(ops.chunkKey(k));
                    }
                } else {
                    // Releasing now: its members become the airborne cohort a
                    // later machine cohort must wait out — registered before
                    // any later cohort at this same head is evaluated.
                    for (int k = i; k <= j; k++) {
                        Object h = ops.landingHandle(k);
                        if (h != null) {
                            tracker.track(ops.chunkKey(k), h, dom, tick, ops.aligned(i));
                        }
                    }
                }
            }
            i = j + 1;
        }
        return release;
    }
}
