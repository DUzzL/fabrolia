package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** On Main's clock island units rank by game tick: one slot per tick, whatever the wall time (PR #10). */
class OrderGameTickSlotTest {
    private static final long GRID = OrderSlotClock.SLOT_NANOS;
    private static final long MS = 1_000_000L;

    /** Main's frame of tick 40 starts 100 slots behind its schedule, so every island deadline of 41 is stale. */
    private static OrderSlotClock.Frame laggingFrame() {
        var clock = new OrderSlotClock();
        clock.publish(0, false, 0);
        clock.publish(40 * GRID, false, 40, GRID, 140 * GRID);
        return clock.frame();
    }

    @Test
    void aLaggingMainSplitsOneTickOfTwoIslandsOnTheWallGridButNotOnGameTicks() {
        var frame = laggingFrame();
        long stale = 41 * GRID;
        long boundary = 141 * GRID;
        // Two islands start their unit of tick 41 one millisecond either side of a wall-slot boundary.
        long early = OrderIds.islandSlot(false, frame, -1, 41, stale, boundary - MS);
        long late = OrderIds.islandSlot(false, frame, -1, 41, stale, boundary + MS);
        assertEquals(early + 1, late, "the wall grid clamps each stale deadline to its own start");
        assertEquals(41, OrderIds.islandSlot(true, frame, -1, 41, stale, boundary - MS));
        assertEquals(41, OrderIds.islandSlot(true, frame, -1, 41, stale, boundary + MS));
        assertEquals(42, OrderIds.islandSlot(true, frame, 41, 42, stale + GRID, boundary + MS),
                "the island's next tick takes the next slot");
    }

    @Test
    void aGameTickSlotNeverPrecedesTheIslandsFloor() {
        // A lagging island's last unit took the oldest open slot; its next ticks stay in it until they catch up.
        assertEquals(50, OrderIds.islandSlot(true, null, 50, 47, 0, 0));
        assertEquals(51, OrderIds.islandSlot(true, null, 50, 51, 0, 0));
    }

    @Test
    void anIslandAheadOfMainSharesMainsTick() {
        assertEquals(41, OrderIds.gameTick(41, 45), "a punctual or lagging island keeps its own tick");
        assertEquals(45, OrderIds.gameTick(300, 45), "a local sprint ahead of Main ranks in Main's tick");
        assertEquals(41, OrderIds.gameTick(41, Long.MIN_VALUE), "before Main's first publish");
        // Its consecutive units then repeat Main's slot in rounds instead of holding future slots.
        assertEquals(45, OrderIds.islandSlot(true, null, 45, OrderIds.gameTick(301, 45), 0, 0));
    }

    @Test
    void mainClosesAgainstItsPublishedTickAndALaggingIslandTakesTheOldestOpenSlot() {
        var frame = laggingFrame();
        assertEquals(40, OrderIds.closingSlot(true, 40, frame, 140 * GRID));
        assertEquals(Long.MIN_VALUE, OrderIds.closingSlot(true, Long.MIN_VALUE, frame, 140 * GRID),
                "nothing closes before Main's first publish");
        assertEquals(140, OrderIds.closingSlot(false, 40, frame, 140 * GRID));
        var resolver = new OrderIdResolver(1);
        resolver.advance(40);
        assertEquals(38, resolver.admissibleSlot(38), "the two ticks behind Main's stay open");
        assertEquals(38, resolver.admissibleSlot(30));
    }

    @Test
    void gameTickEpochsTakeTheInputsOfTheirFirstTickAlsoForALaggingIsland() {
        var clock = new DetectorOrderClock();
        var samples = new DetectorOrderClock.Sample[100];
        for (int tick = 5; tick < 100; tick++) {
            samples[tick] = new DetectorOrderClock.Sample(tick, tick, 0);
            clock.publishGameTick(tick, samples[tick]);
        }
        assertEquals(1, clock.epochAt(39));
        assertEquals(2, clock.epochAt(40));
        assertSame(samples[40], clock.sample(clock.epochAt(45)));
        assertSame(samples[80], clock.sample(clock.epochAt(80)));
        assertSame(samples[20], clock.sample(clock.epochAt(21)), "an island at tick 21 while Main is at 99");
    }

    @Test
    void unitsAndDetectorsReadTheGameTickOnMainsClock() throws Exception {
        String ids = TestSources.commonSourceWithFallback("regions/OrderIds.java");
        String admit = ids.substring(ids.indexOf("private IslandUnit admitIsland("),
                ids.indexOf("static long islandSlot("));
        assertTrue(admit.contains("state.unitTick = gameTick(island.domain.unitGameTime, MainClock.tick());"));
        assertTrue(admit.contains("islandSlot(MainClock.ENABLED, clock.frame(), state.floor(), state.unitTick,"));
        String finish = ids.substring(ids.indexOf("public void finishWallTick("),
                ids.indexOf("static long closingSlot("));
        assertTrue(finish.contains("closingSlot(MainClock.ENABLED, MainClock.tick(),"));
        assertTrue(finish.contains("if (slot != Long.MIN_VALUE) resolver.advance(slot);"));
        String epoch = ids.substring(ids.indexOf("public static long detectorEpoch("),
                ids.indexOf("public static DetectorOrderClock.Sample detectorSample("));
        assertTrue(epoch.contains("epochAt(detectorSlot(island))"));
        assertTrue(epoch.contains("opensEpoch(detectorSlot(currentIsland(level)))"));
        assertTrue(epoch.contains("return MainClock.ENABLED ? state(island).unitTick : state(island).unit.slot;"));
        // A world opened after another in the same process does not inherit Main's published tick.
        String constructor = ids.substring(ids.indexOf("public OrderIds() {"), ids.indexOf("LandingGate.install(landing);"));
        assertTrue(constructor.contains("MainClock.reset();"));
    }
}
