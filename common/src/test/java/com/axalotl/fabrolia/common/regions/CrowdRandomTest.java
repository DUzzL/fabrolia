package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.junit.jupiter.api.Test;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class CrowdRandomTest {
    private record Sample(long first, double gaussian, long sound) {}

    @Test
    void rankNotCarrierOrPreviousGaussianDeterminesVisitDraws() throws Exception {
        var phase = new CrowdRandom.Phase(new LegacyRandomSource(5), new LegacyRandomSource(6), 7, 8);
        var first = sample(phase, 0, 17);
        var second = sample(phase, 17, 0);
        assertEquals(first[0], second[1]);
        assertEquals(first[1], second[0]);
        assertNotEquals(first[0], first[1]);
        assertEquals(new LegacyRandomSource(5).nextLong(), phase.level().nextLong());
        assertEquals(new LegacyRandomSource(6).nextLong(), phase.sounds().nextLong());
    }

    @Test
    void onlyActualRankedDrawsMoveTheFollowingDropperAndSoundChoices() throws Exception {
        var phase = new CrowdRandom.Phase(new LegacyRandomSource(4), new LegacyRandomSource(7), 8, 9);
        var nextWorld = new LegacyRandomSource(4);
        var nextSound = new LegacyRandomSource(7);
        var task = new FutureTask<>(() -> {
            var worker = (RegionWorkerThread) Thread.currentThread();
            phase.advance(worker.enterVisit(phase, 0).leave());
            assertEquals(nextWorld.nextInt(9), phase.level().nextInt(9));
            assertEquals(nextSound.nextLong(), phase.sounds().nextLong());
            var visit = worker.enterVisit(phase, 1);
            CrowdRandom.world(phase.level()).nextDouble();
            CrowdRandom.sounds(phase.sounds()).nextLong();
            phase.advance(visit.leave());
            nextWorld.nextDouble();
            nextSound.nextLong();
            assertEquals(nextWorld.nextInt(9), phase.level().nextInt(9));
            assertEquals(nextSound.nextLong(), phase.sounds().nextLong());
            return null;
        });
        new RegionWorkerThread(task, "ranked-draw-replay").start();
        task.get(10, TimeUnit.SECONDS);
    }

    @Test
    void adjacentTicksAndRanksDoNotReuseTheSameFirstDraws() throws Exception {
        var seen = new java.util.HashSet<Long>();
        for (int tick = 3; tick < 11; tick++) {
            long key = CrowdRandom.seed(25, 46, tick, 1);
            var phase = new CrowdRandom.Phase(new LegacyRandomSource(9), new LegacyRandomSource(1), key, ~key);
            for (var value : sample(phase, 0, 1, 2, 3, 4, 5, 6, 7)) {
                assertTrue(seen.add(value.first));
                assertTrue(seen.add(value.sound));
            }
        }
    }

    private static Sample[] sample(CrowdRandom.Phase phase, int... ranks) throws Exception {
        var task = new FutureTask<>(() -> {
            var samples = new Sample[ranks.length];
            var unrelated = new LegacyRandomSource(5);
            for (int i = 0; i < ranks.length; i++) {
                var visit = ((RegionWorkerThread) Thread.currentThread()).enterVisit(phase, ranks[i]);
                try {
                    assertNull(CrowdRandom.world(unrelated));
                    assertSame(unrelated, CrowdRandom.sounds(unrelated));
                    var random = CrowdRandom.world(phase.level());
                    samples[i] = new Sample(random.nextLong(), random.nextGaussian(),
                            CrowdRandom.sounds(phase.sounds()).nextLong());
                } finally {
                    visit.leave();
                }
                assertNull(CrowdRandom.world(phase.level()));
                assertSame(phase.sounds(), CrowdRandom.sounds(phase.sounds()));
            }
            return samples;
        });
        var worker = new RegionWorkerThread(task, "ranked-random-test");
        worker.start();
        return task.get(10, TimeUnit.SECONDS);
    }
}
