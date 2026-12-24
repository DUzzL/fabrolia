package com.axalotl.fabrolia.common.regions;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueOutput;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Absolute entity and block-entity timers follow their clock (timer clock fix). */
final class TimerClocksTest {

    /** A store with one timer, as an entity or a trial spawner holds it. */
    private static class OneTimer implements TimerClocks.Stamped {
        IslandRegistry.PIsland basis;
        long stamp;
        final long floor;
        int shifts;

        OneTimer(IslandRegistry.PIsland basis, long stamp, long floor) {
            this.basis = basis;
            this.stamp = stamp;
            this.floor = floor;
        }

        @Override public IslandRegistry.PIsland fabrolia$timerBasis() { return basis; }
        @Override public void fabrolia$setTimerBasis(IslandRegistry.PIsland b) { basis = b; }
        @Override public void fabrolia$shiftTimers(long delta, boolean clamp) {
            shifts++;
            stamp = TimerClocks.shift(stamp, delta, floor, clamp);
        }
    }

    private static IslandRegistry.PIsland island(long id, long logicalTick) {
        IslandRegistry.PIsland p = new IslandRegistry.PIsland(id, 0L);
        p.logicalTick = logicalTick;
        return p;
    }

    @Test
    void aHitFromMainKeepsTheArmorStandsDoubleHitWindow() {
        // Raid farm A/B (2026-11-18): the island was 21 ticks behind W, the
        // player hit the stand once per second, and one hit ran on Main.
        // ArmorStand.hurtServer breaks the stand when now - lastHit <= 5.
        long wall = 8834162L;
        IslandRegistry.PIsland island = island(1, wall - 21L);
        OneTimer lastHit = new OneTimer(island, island.logicalTick - 20L, 0L);

        // Unconverted, the Main hit would store W and the next island hit read -1.
        assertEquals(-1L, (island.logicalTick + 20L) - wall);

        TimerClocks.moveTo(lastHit, null, wall);          // the hit handler on Main
        assertEquals(20L, wall - lastHit.stamp);
        lastHit.stamp = wall;                             // vanilla stores "now"

        island.logicalTick += 1L;                         // the stand's next island tick
        TimerClocks.moveTo(lastHit, island, wall + 1L);
        island.logicalTick += 19L;                        // the next hit, on the island again
        assertEquals(20L, island.logicalTick - lastHit.stamp);
    }

    @Test
    void mergeIntoALaggedIslandKeepsTheRemainingTime() {
        // Run B of the review: a 60 s cooldown on a fresh island (L=2000), merged
        // into the player's island 1300 ticks behind. Before the fix it ended
        // 1300 ticks late; now 1200 ticks remain on the survivor's clock.
        IslandRegistry.PIsland fresh = island(1, 2000L);
        IslandRegistry.PIsland lagged = island(2, 700L);
        OneTimer cooldown = new OneTimer(fresh, 3200L, 0L);
        TimerClocks.moveTo(cooldown, lagged, 2010L);
        assertSame(lagged, cooldown.basis);
        assertEquals(1200L, cooldown.stamp - lagged.logicalTick);
    }

    @Test
    void reloadIntoANewIslandKeepsTheRemainingTime() {
        // Run R: stamped on an island 1300 ticks behind W, saved (written in W),
        // loaded into a new island born at W.
        IslandRegistry.PIsland lagged = island(1, 700L);
        OneTimer cooldown = new OneTimer(lagged, 1900L, 0L);
        long wall = 2000L;
        long written = save(cooldown, wall);
        assertEquals(3200L, written, "saved in W");
        cooldown = new OneTimer(null, written, 0L); // load
        IslandRegistry.PIsland reborn = island(3, 2030L);
        TimerClocks.moveTo(cooldown, reborn, 2030L);
        assertEquals(1170L, cooldown.stamp - reborn.logicalTick, "30 ticks passed while unloaded, as in vanilla");
    }

    private static long save(OneTimer t, long wall) {
        TagValueOutput output = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        TimerClocks.saveInWallTime(t, TimerClocks.toWallForSave(t.basis, wall), output, args -> {
            ((ValueOutput) args[0]).putLong("stamp", t.stamp);
            return null;
        });
        return output.buildResult().getLong("stamp").orElseThrow();
    }

    @Test
    void failingSaveSeesWallTimeAndLeavesTheLiveClockIntact() {
        var ahead = island(1, 10_400L);
        var output = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        var failure = new IllegalStateException("write");
        for (long delta : new long[] {-400L, 0L}) {
            OneTimer t = new OneTimer(ahead, 12_000L, 0L);
            List<Long> observed = new ArrayList<>();
            assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> TimerClocks.saveInWallTime(t, delta, output, args -> {
                        assertEquals(1, args.length);
                        assertSame(output, args[0]);
                        assertSame(ahead, t.basis);
                        observed.add(t.stamp);
                        throw failure;
                    })));
            assertEquals(List.of(12_000L + delta), observed);
            assertEquals(12_000L, t.stamp);
            assertSame(ahead, t.basis);
            assertEquals(delta == 0L ? 0 : 2, t.shifts);
        }
    }

    @Test
    void aFailedForwardShiftDoesNotStartTheSaveAndARestoreFailureWins() {
        var shiftFailure = new IllegalStateException("shift");
        for (boolean failForward : new boolean[] {true, false}) {
            List<String> calls = new ArrayList<>();
            OneTimer t = new OneTimer(null, 500L, 0L) {
                @Override public void fabrolia$shiftTimers(long delta, boolean clamp) {
                    calls.add(delta + ":" + clamp);
                    if (clamp == failForward) throw shiftFailure;
                }
            };
            assertSame(shiftFailure, assertThrows(IllegalStateException.class,
                    () -> TimerClocks.saveInWallTime(t, -20L, null, args -> {
                        calls.add("write");
                        throw new IllegalStateException("write");
                    })));
            assertEquals(failForward ? List.of("-20:true") : List.of("-20:true", "write", "20:false"), calls);
        }
    }

    @Test
    void anAheadIslandSavesInWallTimeAndReloadsExactly() {
        // K1 (night campaign B2): W stopped (empty-server pause, Main stall) while
        // the forceloaded island kept ticking, so L = W + 400. A 1600-tick anger
        // stamped on the island was written in L (save shift clamped to >= 0),
        // loaded as W and moved +400 again: it ended 400 ticks late.
        IslandRegistry.PIsland ahead = island(1, 10_400L);
        long wall = 10_000L;
        assertEquals(-400L, TimerClocks.toWallForSave(ahead, wall));
        OneTimer anger = new OneTimer(ahead, 10_400L + 1600L, 0L);
        long written = save(anger, wall);
        assertEquals(wall + 1600L, written, "written in W: remaining 1600 as in vanilla");
        assertEquals(12_000L, anger.stamp, "the live entity keeps its island-clock stamp");
        // Unload and load again 30 ticks later into the same island.
        OneTimer loaded = new OneTimer(null, written, 0L);
        ahead.logicalTick = 10_430L;
        TimerClocks.moveTo(loaded, ahead, wall + 30L);
        assertEquals(1570L, loaded.stamp - ahead.logicalTick);
        // Or into a new island born at W.
        OneTimer reborn = new OneTimer(null, written, 0L);
        IslandRegistry.PIsland fresh = island(2, wall + 30L);
        TimerClocks.moveTo(reborn, fresh, wall + 30L);
        assertEquals(1570L, reborn.stamp - fresh.logicalTick);
    }

    @Test
    void repeatedDataMergesOnAnAheadIslandDoNotAccumulate() {
        // K1: every /data merge (read = save, write = load, then the next island
        // tick moves the timers back to L) added the gap again (trial spawner
        // cooldown 2790-2801 instead of 1600 after three merges).
        IslandRegistry.PIsland ahead = island(1, 50_400L);
        long wall = 50_000L;
        OneTimer cooldown = new OneTimer(ahead, 50_400L + 1600L, 0L);
        for (int merge = 0; merge < 3; merge++) {
            long written = save(cooldown, wall);
            cooldown.stamp = written;      // load (TAIL): values are W
            cooldown.basis = null;
            TimerClocks.moveTo(cooldown, ahead, wall); // next island tick
            assertEquals(1600L, cooldown.stamp - ahead.logicalTick, "merge " + merge);
        }
    }

    @Test
    void aDataMergeEveryTickDoesNotHoldTheTimer() {
        // /data merge reads (save) and writes (load) under the command's claim,
        // at one reading of both clocks. Converting back at the next island tick
        // used a later W reading: when the island ticked before Main (W not yet
        // advanced) every merge added one tick (cooldown 1606 instead of ~1602
        // after three merges); a datapack merging every tick froze the timer.
        IslandRegistry.PIsland ahead = island(1, 50_400L);
        long wall = 50_000L;
        OneTimer reloaded = new OneTimer(ahead, 50_400L + 1600L, 0L);
        OneTimer deferred = new OneTimer(ahead, 50_400L + 1600L, 0L);
        for (int tick = 1; tick <= 20; tick++) {
            // merge: read, write back, convert at the same readings (reloadedInPlace)
            reloaded.stamp = save(reloaded, wall);
            IslandRegistry.PIsland previous = reloaded.basis;
            reloaded.basis = null;
            TimerClocks.moveTo(reloaded, previous, wall);
            deferred.stamp = save(deferred, wall);
            deferred.basis = null;
            // the island ticks before Main: L + 1, W unchanged
            ahead.logicalTick++;
            TimerClocks.moveTo(reloaded, ahead, wall); // ensureCurrent: same basis, no move
            TimerClocks.moveTo(deferred, ahead, wall);
        }
        assertEquals(1600L - 20L, reloaded.stamp - ahead.logicalTick, "counts down as in vanilla");
        assertEquals(1600L, deferred.stamp - ahead.logicalTick, "the old deferred conversion held it");
    }

    /** A mob: anger is saved, the throttle of its path is not. */
    private static final class Mob extends OneTimer {
        long pathRecompute;

        Mob(IslandRegistry.PIsland basis, long anger, long pathRecompute) {
            super(basis, anger, 0L);
            this.pathRecompute = pathRecompute;
        }

        @Override public void fabrolia$shiftTimers(long delta, boolean clamp) {
            super.fabrolia$shiftTimers(delta, clamp);
            pathRecompute = TimerClocks.shift(pathRecompute, delta, TimerClocks.NO_SENTINEL, clamp);
        }
    }

    /** Item fuzz, seed 4: a chunk with a mob that a function edits. The gap was taken off its path throttle, and off
     *  the end of a running behaviour, with every edit. */
    @Test
    void aDataWriteLeavesTheTimersAloneThatAreNotSaved() {
        for (long gap : new long[] {60L, 1L, -400L}) {
            long wall = 50_000L;
            IslandRegistry.PIsland island = island(1, wall - gap);
            Mob mob = new Mob(island, island.logicalTick + 600L, island.logicalTick - 7L);
            for (int write = 0; write < 20; write++) {
                long read = save(mob, wall);
                TimerClocks.load(mob, mob.basis, wall, null, args -> {
                    assertEquals(1, args.length);
                    assertNull(mob.basis, "what the load leaves alone is in W as well");
                    mob.stamp = read;
                    return null;
                });
            }
            assertSame(island, mob.basis);
            assertEquals(island.logicalTick + 600L, mob.stamp, "gap " + gap);
            assertEquals(island.logicalTick - 7L, mob.pathRecompute, "gap " + gap);
        }
        // A chunk load, or an entity that is not in the level yet: the values stay in W.
        Mob loaded = new Mob(island(1, 100L), 700L, 100L);
        TimerClocks.load(loaded, null, 0L, null, args -> null);
        assertNull(loaded.basis);
        assertEquals(700L, loaded.stamp);
    }

    /** Which of the two threads has begun the tick already must not decide over a timer. */
    @Test
    void anIslandThatIsOnlyLateStampsTheTickOfTheWorld() {
        long wall = 10_000L;
        for (int behind = 0; behind < MainClock.OVERLOAD_LAG; behind++) {
            IslandRegistry.PIsland late = island(1, wall - behind);
            assertEquals(0L, TimerClocks.toWallForSave(late, wall), "behind " + behind);
            assertEquals(0L, TimerClocks.delta(null, late, wall), "behind " + behind);
            assertEquals(0L, TimerClocks.delta(late, island(2, wall - 1L), wall), "behind " + behind);
        }
        IslandRegistry.PIsland inItsUnit = island(1, wall - 1L);
        inItsUnit.domain.unitGameTime = wall;
        assertEquals(0L, TimerClocks.delta(null, inItsUnit, wall));
        assertEquals(0L, TimerClocks.delta(null, inItsUnit, wall + 1L), "Main has gone on to the next tick");
        IslandRegistry.PIsland gone = island(3, wall - 1L);
        gone.retiredWallTime = wall;
        gone.retired = true;
        assertEquals(0L, TimerClocks.delta(gone, null, wall + 300L));

        IslandRegistry.PIsland overloaded = island(4, wall - MainClock.OVERLOAD_LAG);
        assertEquals(MainClock.OVERLOAD_LAG, TimerClocks.toWallForSave(overloaded, wall));
        assertEquals(-MainClock.OVERLOAD_LAG, TimerClocks.delta(null, overloaded, wall));
        assertEquals(1L, TimerClocks.delta(null, island(5, wall + 1L), wall), "ahead: a clock of its own");
    }

    /** The scheduled ticks of the region move by the difference of the counters, and its timers with them. */
    @Test
    void aMergeMovesTimersAsItMovesScheduledTicks() {
        long wall = 10_000L;
        IslandRegistry.PIsland source = island(1, wall);
        IslandRegistry.PIsland survivor = island(2, wall - 2L);
        OneTimer timer = new OneTimer(source, wall + 40L, 0L);
        TimerClocks.moveTo(timer, survivor, wall, true);
        assertSame(survivor, timer.basis);
        assertEquals(40L, timer.stamp - survivor.logicalTick);
        // What Main made or loaded is in W: the island is only late.
        OneTimer loaded = new OneTimer(null, wall + 40L, 0L);
        TimerClocks.moveTo(loaded, survivor, wall, true);
        assertEquals(wall + 40L, loaded.stamp);
    }

    @Test
    void aBehindIslandStillSavesInWallTime() {
        IslandRegistry.PIsland behind = island(1, 9_790L);
        long wall = 10_000L;
        assertEquals(210L, TimerClocks.toWallForSave(behind, wall));
        OneTimer restock = new OneTimer(behind, 9_700L, 0L);
        assertEquals(9_910L, save(restock, wall), "90 ticks ago in W");
        assertEquals(9_700L, restock.stamp);
        assertEquals(0L, TimerClocks.toWallForSave(null, wall), "a W basis needs no shift");
    }

    @Test
    void anAheadSaveNeverWritesASentinel() {
        // A timer whose W equivalent is at or below its sentinel (stamped on an
        // island more than its own value ahead of W) is written just above the
        // sentinel: still due, never "unset" (0), "no anger" (-1) or a copper
        // golem's -1 (unset) / -2 (waxed). Named deviation: the live value comes
        // back as floor + 1 - d, still in the past.
        IslandRegistry.PIsland ahead = island(1, 6_000L);
        long wall = 1_000L;
        for (long v : new long[] {4_999L, 4_998L, 4_000L, 300L}) {
            OneTimer weathering = new OneTimer(ahead, v, 0L);
            assertEquals(1L, save(weathering, wall));
            assertEquals(5_001L, weathering.stamp);
            assertTrue(weathering.stamp <= ahead.logicalTick, "stays due");
            assertEquals(1L, TimerClocks.shift(v, -5_000L, 0L, true));
        }
        // Sentinels themselves never move.
        for (long sentinel : new long[] {0L, -1L, -2L}) {
            OneTimer unset = new OneTimer(ahead, sentinel, 0L);
            assertEquals(sentinel, save(unset, wall));
            assertEquals(sentinel, unset.stamp);
        }
        // Timers whose W value is above the sentinel round-trip exactly.
        OneTimer live = new OneTimer(ahead, 5_001L, 0L);
        assertEquals(1L, save(live, wall));
        assertEquals(5_001L, live.stamp);
    }

    /** MeleeAttackGoal.canUse: false while {@code now - lastCanUseCheck < 20}. */
    private static long ticksUntilMeleeCanUse(long lastCanUseCheck, long now) {
        long k = 0;
        while ((now + k) - lastCanUseCheck < 20L) k++;
        return k;
    }

    @Test
    void aMeleeThrottleMovedIntoAnIslandBehindKeepsTheVanillaCadence() {
        // K2 (night campaign B2): a husk checked canUse on a fresh island
        // (L=2000), then was teleported into an island 470 ticks behind. Its
        // lastCanUseCheck stayed in the old clock: 490 ticks without a melee
        // attempt (measured 477-480 island ticks to the first hit, vanilla 28).
        IslandRegistry.PIsland fresh = island(1, 2000L);
        IslandRegistry.PIsland behind = island(2, 1530L);
        long wall = 2010L;
        long stamp = 2000L;
        assertEquals(490L, ticksUntilMeleeCanUse(stamp, behind.logicalTick), "before the fix");
        long d = TimerClocks.delta(fresh, behind, wall);
        long moved = TimerClocks.shift(stamp, d, TimerClocks.NO_SENTINEL, true);
        assertEquals(20L, ticksUntilMeleeCanUse(moved, behind.logicalTick), "as in vanilla");
    }

    @Test
    void goalAndBehaviourStampsKeepNowMinusStampAcrossAnyClockChange() {
        // Goal, navigation and behaviour throttles (path recompute, patrol
        // cooldown, bee validation, farmer/sleep/breeding behaviours, idle end)
        // are plain "compare with now" stamps, including their defaults (0, -1,
        // Integer.MIN_VALUE): moved without a sentinel, now - stamp is unchanged
        // in both directions, so every comparison reads as in vanilla.
        long source = 90_000L;
        for (long target : new long[] {89_530L, 90_470L, 1_000L, 500_000L}) {
            long d = target - source;
            for (long stamp : new long[] {0L, -1L, -2_147_483_648L, 89_990L, 90_000L, 90_600L}) {
                long moved = TimerClocks.shift(stamp, d, TimerClocks.NO_SENTINEL, true);
                assertEquals(source - stamp, target - moved, "stamp " + stamp + " -> clock " + target);
            }
        }
        // The kinetic hit feedback throttle keeps "never" (negative) as is.
        assertEquals(-2_147_483_648L, TimerClocks.shift(-2_147_483_648L, 470L,
                TimerClocks.KINETIC_FEEDBACK_UNSET, true));
        assertEquals(0L, TimerClocks.shift(300L, -5_000L, TimerClocks.KINETIC_FEEDBACK_UNSET, true),
                "a hit long ago stays a hit (0), not never");
    }

    @Test
    void sameClockIsANoOp() {
        IslandRegistry.PIsland p = island(1, 500L);
        OneTimer t = new OneTimer(p, 900L, 0L);
        TimerClocks.moveTo(t, p, 10_000L);
        assertEquals(900L, t.stamp);
        assertEquals(0L, TimerClocks.delta(null, null, 10_000L));
    }

    @Test
    void wallAndLiveAndRetiredClocks() {
        assertEquals(4000L, TimerClocks.now(null, 4000L));
        IslandRegistry.PIsland p = island(1, 1000L);
        assertEquals(1000L, TimerClocks.now(p, 4000L));
        p.domain.unitGameTime = 1001L; // unit running
        assertEquals(1001L, TimerClocks.now(p, 4000L));
        p.retiredWallTime = 3000L;
        p.retired = true;
        assertEquals(1000L + 1000L, TimerClocks.now(p, 4000L), "final L plus wall time since it retired");
    }

    @Test
    void mainThreadReadsTheWallClock() {
        assertNull(TimerClocks.currentBasis());
    }

    @Test
    void savingAndRestoringIsExact() {
        for (long floor : new long[] {0L, -1L, TimerClocks.NO_SENTINEL}) {
            for (long v : new long[] {1L, 2L, 77L, 1_000_000L}) {
                long saved = TimerClocks.shift(v, 1300L, floor, false);
                assertEquals(v + 1300L, saved);
                assertEquals(v, TimerClocks.shift(saved, -1300L, floor, false));
            }
        }
    }

    @Test
    void unsetTimersNeverMove() {
        // Trial spawner cooldown/next spawn, villager restock/gossip, WorkAtPoi,
        // bed sensor, bell: 0 = unset.
        assertEquals(0L, TimerClocks.shift(0L, 500L, 0L, true));
        assertEquals(0L, TimerClocks.shift(0L, -500L, 0L, true));
        // Neutral-mob anger: -1 = none.
        assertEquals(-1L, TimerClocks.shift(-1L, 500L, 0L, true));
        // Brain schedule check: -9999 = never ran.
        assertEquals(-9999L, TimerClocks.shift(-9999L, 500L, TimerClocks.BRAIN_SCHEDULE_UNSET, true));
        assertEquals(-9998L, TimerClocks.shift(300L, -50_000L, TimerClocks.BRAIN_SCHEDULE_UNSET, true));
        // Copper golem: -1 unset, -2 waxed, 0 fully oxidized.
        for (long sentinel : new long[] {-1L, -2L, 0L}) {
            assertEquals(sentinel, TimerClocks.shift(sentinel, 500L, 0L, true));
            assertEquals(sentinel, TimerClocks.shift(sentinel, -500L, 0L, true));
        }
    }

    @Test
    void timersMovedIntoThePastStayExpired() {
        // Anger that ended long ago on a clock far ahead: it must not become the
        // "no anger" sentinel or 0 (unset), and it stays in the past.
        assertEquals(1L, TimerClocks.shift(300L, -5000L, 0L, true));
        // Memories have no sentinel: they move freely.
        assertEquals(-4700L, TimerClocks.shift(300L, -5000L, TimerClocks.NO_SENTINEL, true));
    }

    @Test
    void camelPoseKeepsItsSittingSign() {
        assertEquals(0L, TimerClocks.shiftSigned(0L, 900L, true));
        assertEquals(1900L, TimerClocks.shiftSigned(1000L, 900L, true));
        assertEquals(-1900L, TimerClocks.shiftSigned(-1000L, 900L, true), "sitting stays sitting");
        assertEquals(-1L, TimerClocks.shiftSigned(-1000L, -5000L, true));
        assertEquals(1L, TimerClocks.shiftSigned(1000L, -5000L, true));
    }

    @Test
    void acquirePoiResidueIsAnyStampBeyondTheLegalLead() {
        long now = 10_000L;
        // Legal: now + nextInt(20), timestamp + 20 + nextInt(20).
        assertFalse(TimerClocks.isFutureResidue(now + 39L, now, TimerClocks.ACQUIRE_POI_MAX_LEAD));
        assertFalse(TimerClocks.isFutureResidue(now + 40L, now, TimerClocks.ACQUIRE_POI_MAX_LEAD));
        assertTrue(TimerClocks.isFutureResidue(now + 41L, now, TimerClocks.ACQUIRE_POI_MAX_LEAD));
        assertTrue(TimerClocks.isFutureResidue(now + 1300L, now, TimerClocks.ACQUIRE_POI_MAX_LEAD));
        // Retry: currentDelay <= 400.
        assertFalse(TimerClocks.isFutureResidue(now + 400L, now, TimerClocks.ACQUIRE_POI_RETRY_MAX_LEAD));
        assertTrue(TimerClocks.isFutureResidue(now + 401L, now, TimerClocks.ACQUIRE_POI_RETRY_MAX_LEAD));
    }

    @Test
    void homeSearchAndBannerResidueUseTheirLegalLeads() {
        long now = 10_000L;
        // Home search: throttle now + nextInt(20), cache entries throttle + 40.
        assertFalse(TimerClocks.isFutureResidue(now + 19L, now, TimerClocks.HOME_SEARCH_MAX_LEAD));
        assertTrue(TimerClocks.isFutureResidue(now + 21L, now, TimerClocks.HOME_SEARCH_MAX_LEAD));
        assertFalse(TimerClocks.isFutureResidue(now + 59L, now, TimerClocks.HOME_SEARCH_CACHE_MAX_LEAD));
        assertTrue(TimerClocks.isFutureResidue(now + 61L, now, TimerClocks.HOME_SEARCH_CACHE_MAX_LEAD));
        // A healed throttle reads as due: now - (now - 20) is not < 20.
        assertFalse(now - (now - TimerClocks.HOME_SEARCH_MAX_LEAD) < 20L);
        // Raider banner: unreachable until now + 600.
        assertFalse(TimerClocks.isFutureResidue(now + 600L, now, TimerClocks.BANNER_RETRY_MAX_LEAD));
        assertTrue(TimerClocks.isFutureResidue(now + 601L, now, TimerClocks.BANNER_RETRY_MAX_LEAD));
    }
}
