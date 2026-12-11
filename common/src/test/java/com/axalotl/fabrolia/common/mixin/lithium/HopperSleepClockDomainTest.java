package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.common.regions.BlockEntitySleepDomains;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Never-waking-hopper fix (2026-08-04) — Lithium's hopper failed-search
 * stamps must survive a clock-domain change.
 *
 * <p>Lithium's mixins do not apply on the test classpath, so its contract is
 * emulated with mirrors — the house pattern ({@code TickRemoveIfImplAgnosticTest},
 * {@code VibrationClockDomainTest}). The deadline-invoker mirror and its four
 * tests were removed in the 26.4 port: Lithium 0.27 has no
 * {@code SleepUntilTimeBlockEntityTickInvoker}. {@link MirrorCollect} mirrors the
 * {@code lithiumGetInputItemEntities} tracker shortcut with
 * {@code FabroliaLithiumHopperSleepMixin}'s pushItemsTick-head heal. The
 * clock-domain decisions under test come from {@link BlockEntitySleepDomains}
 * — the same production functions the mixins call.
 */
class HopperSleepClockDomainTest {

    // ---------------------------------------------------------------- mirrors

    /** Max-merge movement tracker: lithium's post-Fabrolia
     *  {@code isUnchangedSince} semantics ({@code lastChecked <= max} = changed). */
    private static final class MirrorTracker {
        long maxChangeTime = Long.MIN_VALUE;

        void emitMovement(long atTime) {
            maxChangeTime = Math.max(maxChangeTime, atTime);
        }

        boolean isUnchangedSince(long lastCheckedTime) {
            return lastCheckedTime > maxChangeTime;
        }
    }

    /** Mirror of lithium's collect shortcut in
     *  {@code lithiumGetInputItemEntities} — wasEmpty gate, unchanged-since
     *  shortcut, stamp refresh in BOTH branches — with the
     *  {@code FabroliaLithiumHopperSleepMixin} heal at the tick head. */
    private static final class MirrorCollect {
        final boolean fixed;
        long collectItemEntityAttemptTime = Long.MIN_VALUE;
        boolean wasEmpty = true;
        int realSearches;

        MirrorCollect(boolean fixed) {
            this.fixed = fixed;
        }

        /** @return items collected this tick */
        boolean tick(long tickedGameTime, MirrorTracker tracker, boolean itemsPresent) {
            if (fixed) { // fabrolia$onPushItemsTick, before any shortcut
                collectItemEntityAttemptTime = BlockEntitySleepDomains
                        .healSearchStamp(collectItemEntityAttemptTime, tickedGameTime);
            }
            if (wasEmpty && tracker.isUnchangedSince(collectItemEntityAttemptTime)) {
                collectItemEntityAttemptTime = tickedGameTime;
                return false; // Collections.emptyList()
            }
            realSearches++;
            collectItemEntityAttemptTime = tickedGameTime;
            wasEmpty = !itemsPresent;
            return itemsPresent;
        }
    }

    // ------------------------------------------- collect path: residue stamp

    /** The second forever-hole: an attempt stamp left in the hopper's future
     *  by a clock drop swallows the ONE movement event a landing item emits
     *  (verdict "unchanged since 100000" over a change at 2000); the next
     *  tick's refreshed stamp is already past the event and the resting pile
     *  is invisible forever. The heal clamps the future stamp at the tick
     *  head, forcing one real search that finds the pile. */
    @Test
    void futureAttemptStampMissesRestingItemsForever() {
        long residueStamp = 100_000;   // stamped as tickedGameTime pre-merge
        long islandL = 2_000;

        // raw shape
        MirrorCollect raw = new MirrorCollect(false);
        raw.collectItemEntityAttemptTime = residueStamp;
        MirrorTracker rawTracker = new MirrorTracker();
        rawTracker.emitMovement(islandL); // the item lands, then rests: one event
        boolean rawGot = false;
        for (long now = islandL + 1; now <= islandL + 100; now++) {
            rawGot |= raw.tick(now, rawTracker, true);
        }
        assertFalse(rawGot, "pre-fix shape: the resting pile is never searched for");
        assertEquals(0, raw.realSearches);

        // fixed shape
        MirrorCollect fixed = new MirrorCollect(true);
        fixed.collectItemEntityAttemptTime = residueStamp;
        MirrorTracker fixedTracker = new MirrorTracker();
        fixedTracker.emitMovement(islandL);
        assertTrue(fixed.tick(islandL + 1, fixedTracker, true),
                "healed stamp forces one real search that finds the pile");
        assertEquals(1, fixed.realSearches);
    }

    /** Healthy single-timeline collect behaviour is untouched by the heal:
     *  identical search counts with and without the fix — including the
     *  shortcut actually SKIPPING when nothing moved (the optimisation must
     *  survive). */
    @Test
    void sameTimelineCollectShortcutSurvivesTheHeal() {
        for (boolean fixedFlag : new boolean[]{false, true}) {
            MirrorCollect h = new MirrorCollect(fixedFlag);
            MirrorTracker t = new MirrorTracker();
            long now = 3_000;
            assertFalse(h.tick(now, t, false), "empty world: first tick searches, finds nothing");
            assertEquals(1, h.realSearches, "cold stamp (MIN) always searches once");
            int after = h.realSearches;
            assertFalse(h.tick(now + 1, t, false), "no movement: shortcut skips");
            assertEquals(after, h.realSearches, "no movement must not add a search (fixed=" + fixedFlag + ")");
            t.emitMovement(now + 2); // an item arrives
            assertTrue(h.tick(now + 2, t, true), "movement defeats the shortcut and finds the item");
        }
    }
}
