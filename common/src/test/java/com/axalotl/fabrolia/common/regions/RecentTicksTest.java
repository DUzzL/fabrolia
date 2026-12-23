package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

final class RecentTicksTest {
    @Test
    void itAnswersAsASetThatForgetsWhatIsOlderThan64Ticks() {
        Random random = new Random(7);
        for (int round = 0; round < 200; round++) {
            RecentTicks ticks = new RecentTicks();
            TreeSet<Long> expected = new TreeSet<>();
            long now = random.nextInt(1000);
            long latest = Long.MIN_VALUE;
            for (int step = 0; step < 200; step++) {
                now += random.nextInt(10) == 0 ? random.nextInt(100) : random.nextInt(3);
                long tick = now - random.nextInt(80);
                if (random.nextInt(3) == 0) {
                    assertEquals(expected.remove(tick), ticks.remove(tick));
                } else {
                    ticks.add(tick);
                    if (latest == Long.MIN_VALUE || tick > latest) latest = tick;
                    expected.add(tick);
                    expected.headSet(latest - 63L).clear();
                }
                for (long t = now - 90; t <= now + 5; t++) assertEquals(expected.contains(t), ticks.contains(t));
            }
        }
    }

    @Test
    void theUnsetClockIsNoTick() {
        RecentTicks ticks = new RecentTicks();
        assertFalse(ticks.contains(Long.MIN_VALUE));
        ticks.add(Long.MIN_VALUE);
        assertFalse(ticks.contains(Long.MIN_VALUE));
        ticks.add(5L);
        assertFalse(ticks.contains(Long.MIN_VALUE));
        assertFalse(ticks.remove(Long.MIN_VALUE));
        assertTrue(ticks.contains(5L));
        ticks.clear();
        assertFalse(ticks.contains(5L));
        assertFalse(ticks.remove(5L));
    }
}
