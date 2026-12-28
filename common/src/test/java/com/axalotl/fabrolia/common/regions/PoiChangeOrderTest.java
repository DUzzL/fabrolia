package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PoiChangeOrderTest {
    private static final long HERE = 7;
    private static final long THERE = 8;
    private final PoiChangeOrder order = new PoiChangeOrder();
    /** The server thread's queue; {@code execute} of an island ends up here, too. */
    private final ArrayDeque<Runnable> queue = new ArrayDeque<>();
    /** The POI list: position to type, changed as {@code PoiSection} does it. */
    private final Map<Long, String> list = new HashMap<>();
    private final List<String> mismatches = new ArrayList<>();
    private final Consumer<Runnable> onMain = Runnable::run;

    private Runnable add(long position, String type) {
        return () -> {
            String old = list.get(position);
            if (old == null) list.put(position, type);
            else if (!old.equals(type)) mismatches.add("already registered " + position);
        };
    }

    private Runnable remove(long position) {
        return () -> {
            if (list.remove(position) == null) mismatches.add("never registered " + position);
        };
    }

    private void drain() {
        while (!queue.isEmpty()) queue.remove().run();
    }

    @Test
    void aPortalSetAgainByACommandStaysInTheListAlthoughTheIslandsRemovalStillWaits() {
        list.put(HERE, "portal");
        order.publish(HERE, remove(HERE), false, queue::add, queue::add);
        order.publish(HERE, add(HERE, "portal"), false, onMain, queue::add);
        drain();
        assertEquals(Map.of(HERE, "portal"), list);
        assertEquals(List.of(), mismatches);
    }

    @Test
    void aPortalClearedByACommandLeavesNoRecordAlthoughTheIslandsAddStillWaits() {
        order.publish(HERE, add(HERE, "portal"), false, queue::add, queue::add);
        order.publish(HERE, remove(HERE), false, onMain, queue::add);
        drain();
        assertEquals(Map.of(), list);
        assertEquals(List.of(), mismatches);
    }

    @Test
    void anIslandsOwnChangeWaitsBehindOneThatIsQueued() {
        list.put(HERE, "portal");
        order.publish(HERE, remove(HERE), false, queue::add, queue::add);
        order.publish(HERE, add(HERE, "bed"), true, queue::add, queue::add);
        assertEquals(Map.of(HERE, "portal"), list);
        drain();
        assertEquals(Map.of(HERE, "bed"), list);
        assertEquals(List.of(), mismatches);
    }

    @Test
    void savingSeesThePreviousRemovalAndReplacementWithoutReplayingEitherLater() {
        list.put(HERE, "portal");
        order.publish(HERE, remove(HERE), false, queue::add, queue::add);
        order.publish(HERE, add(HERE, "bed"), true, queue::add, queue::add);
        order.drainForSave();
        assertEquals(Map.of(HERE, "bed"), list);
        assertEquals(List.of(), mismatches);

        order.publish(HERE, remove(HERE), true, onMain, queue::add);
        drain();
        assertEquals(Map.of(), list);
        assertEquals(List.of(), mismatches);
    }

    @Test
    void anIslandDoesNotRemoveABlockBeforeTheWorldGenerationHasAddedIt() {
        order.publish(HERE, add(HERE, "barrel"), false, queue::add, queue::add);
        order.publish(HERE, remove(HERE), true, queue::add, queue::add);
        drain();
        assertEquals(Map.of(), list);
        assertEquals(List.of(), mismatches);
    }

    @Test
    void theThirdChangeWaitsForTheSecond() {
        list.put(HERE, "portal");
        order.publish(HERE, remove(HERE), false, queue::add, queue::add);
        order.publish(HERE, add(HERE, "bed"), true, queue::add, queue::add);
        queue.remove().run();
        order.publish(HERE, remove(HERE), true, queue::add, queue::add);
        drain();
        assertEquals(Map.of(), list);
        assertEquals(List.of(), mismatches);
    }

    @Test
    void otherPositionsAndLaterChangesRunAtOnce() {
        order.publish(HERE, add(HERE, "portal"), false, queue::add, queue::add);
        order.publish(THERE, add(THERE, "bed"), true, queue::add, queue::add);
        assertEquals(Map.of(THERE, "bed"), list);
        drain();
        order.publish(HERE, remove(HERE), true, queue::add, queue::add);
        assertEquals(Map.of(THERE, "bed"), list);
        assertTrue(queue.isEmpty());
    }

    @Test
    void aFailedChangeHoldsNobodyUp() {
        order.publish(HERE, () -> { throw new IllegalStateException("broken"); }, false, queue::add, queue::add);
        assertThrows(IllegalStateException.class, () -> queue.remove().run());
        order.publish(HERE, add(HERE, "bed"), true, queue::add, queue::add);
        assertEquals(Map.of(HERE, "bed"), list);
    }
}
