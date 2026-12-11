package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Third-review fixes that need API added by the fix (these do not compile against the reviewed source). */
class OrderIdFix3ApiTest {
    private static final class RetiringUnit extends OrderIdResolver.Unit {
        volatile boolean retired;

        RetiringUnit(long slot, long island, OrderIdResolver.LevelToken level) {
            super(slot, 0, island, 0, level);
        }

        @Override
        boolean abandoned() {
            return retired;
        }
    }

    // D1: an island retired or merged away while its unit is open releases the slot at once.
    @Test
    void retiredIslandsOpenUnitFailsAndReleasesItsSlot() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        var held = new RetiringUnit(10, 3, resolver.levelToken());
        resolver.admit(lane, held);
        var peer = new OrderIdResolver.Unit(10, 0, 1, 0, resolver.levelToken());
        resolver.admit(lane, peer);
        var item = new ItemOrderPhase(peer);
        lane.append(new OrderIdResolver.Record(peer, item, 40, new OrderIdResolver.Key(1, 0, true, 0), null));
        resolver.seal(peer);
        resolver.advance(10 + OrderIdResolver.ADMISSION_DELAY);
        assertEquals(ItemOrderPhase.PENDING, item.read(40, 2) & ItemOrderPhase.PENDING);
        held.retired = true; // HOLD, then IslandRegistry.applyRebuild retires the island.
        resolver.advance(11 + OrderIdResolver.ADMISSION_DELAY);
        assertEquals(OrderIdResolver.State.RANKED, peer.state());
        assertEquals(40, item.read(40, 3));
        assertEquals(OrderIdResolver.State.FAILED, held.state());
        assertEquals(0, resolver.stats().forcedCloses());
        assertEquals(1, resolver.stats().abandonedUnits());
    }

    // D3: a HOLD retry keeps only a unit that can still rank.
    @Test
    void holdRetryKeepsOnlyAPendingUnit() {
        var resolver = new OrderIdResolver(1);
        var lane = resolver.register(Thread.currentThread());
        var unit = new OrderIdResolver.Unit(4, 0, 1, 0, resolver.levelToken());
        resolver.admit(lane, unit);
        assertFalse(OrderIds.retainedOnRetry(null));
        assertTrue(OrderIds.retainedOnRetry(unit));
        unit.fail(); // Forced close at MAX_AGE during the HOLD, or a full ring.
        assertFalse(OrderIds.retainedOnRetry(unit));
        var rejected = new OrderIdResolver.Unit(4, 0, 2, 0, resolver.levelToken());
        resolver.admit(null, rejected);
        assertFalse(OrderIds.retainedOnRetry(rejected));
    }

    // D5: one slot per tick at the running rate, continuous across a rate change.
    @Test
    void slotsFollowTheTickRateAndStayContinuousAcrossARateChange() {
        long twenty = 50_000_000L;
        long ten = 100_000_000L;
        var clock = new OrderSlotClock();
        clock.publish(0, false, 0, twenty);
        clock.publish(twenty, false, 1, twenty);
        assertEquals(1, clock.frame().slot());
        long deadline = twenty + twenty; // The first frame at the new rate starts one old period later.
        clock.publish(deadline, false, 2, ten);
        assertEquals(2, clock.frame().slot());
        for (int tick = 3; tick < 30; tick++) {
            deadline += ten;
            clock.publish(deadline, false, tick, ten);
            assertEquals(tick, clock.frame().slot());
            // An island deadline on the same grid maps to the same slot.
            assertEquals(tick, clock.frame().islandSlot(tick - 1, deadline, deadline));
        }
        deadline += ten;
        clock.publish(deadline, false, 30, twenty);
        assertEquals(30, clock.frame().slot());
        deadline += twenty;
        clock.publish(deadline, false, 31, twenty);
        assertEquals(31, clock.frame().slot());
    }

    // D6: a second unit of the same G keeps its phase in scheduled-tick tags and stays after the first.
}
