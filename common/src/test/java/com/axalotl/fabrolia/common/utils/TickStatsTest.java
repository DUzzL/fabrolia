package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.EntityTickLease;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.monster.zombie.Zombie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The clock of {@code /fabrolia stats entity <count> <ticks>}. */
@Isolated
class TickStatsTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void stopRecording() {
        TickStats.resetEntityTickStats();
    }

    /** It used to count one slot per level and batch, so "200 ticks" ended after about 67. */
    @Test
    void aRecordingCoversTheAskedServerTicksAndReportsOnce() {
        AtomicInteger reports = new AtomicInteger();
        assertTrue(TickStats.startRecording(3, _ -> reports.incrementAndGet()));
        TickStats.beginServerTick();
        TickStats.endServerTick();
        TickStats.beginServerTick();
        TickStats.endServerTick();
        assertEquals(0, reports.get());

        TickStats.beginServerTick();
        TickStats.endServerTick();
        assertEquals(1, reports.get());
        assertEquals(0, TickStats.ticksLeft());

        TickStats.endServerTick();
        assertEquals(1, reports.get());
    }

    @Test
    void aSecondRecordingIsRefusedAndTheFirstKeepsItsReport() {
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        assertTrue(TickStats.startRecording(2, _ -> first.incrementAndGet()));
        assertFalse(TickStats.startRecording(1, _ -> second.incrementAndGet()));
        TickStats.beginServerTick();
        TickStats.endServerTick();
        TickStats.beginServerTick();
        TickStats.endServerTick();
        assertEquals(1, first.get());
        assertEquals(0, second.get());

        assertTrue(TickStats.startRecording(1, _ -> second.incrementAndGet()), "free again after the report");
    }

    @Test
    void simultaneousRequestsCanOnlyAdmitOneReport() throws Exception {
        int rounds = 512;
        var before = new CyclicBarrier(3);
        var after = new CyclicBarrier(3);
        AtomicInteger admitted = new AtomicInteger();
        var callers = Executors.newFixedThreadPool(2);
        try {
            Callable<Void> request = () -> {
                for (int i = 0; i < rounds; i++) {
                    before.await(5, TimeUnit.SECONDS);
                    if (TickStats.startRecording(1, _ -> {})) admitted.incrementAndGet();
                    after.await(5, TimeUnit.SECONDS);
                }
                return null;
            };
            var first = callers.submit(request);
            var second = callers.submit(request);
            for (int i = 0; i < rounds; i++) {
                before.await(5, TimeUnit.SECONDS);
                after.await(5, TimeUnit.SECONDS);
                assertEquals(1, admitted.getAndSet(0), "accepted requests in round " + i);
                TickStats.resetEntityTickStats();
            }
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void aRecordingRequestedByALateTickableWaitsForTheNextWholeTick() throws Exception {
        TickLevel level = allocate(TickLevel.class);
        level.body = () -> {};
        List<Long> reports = new ArrayList<>();
        TickStats.beginServerTick();
        assertTrue(TickStats.startRecording(1, recording -> reports.add(recording.workerTicks())));
        TickStats.endServerTick();
        assertEquals(List.of(), reports, "the tick that requested the recording must not generate a report");

        TickStats.beginServerTick();
        level.tick();
        TickStats.endServerTick();
        assertEquals(List.of(1L), reports, "the report counts work from the next complete tick");
    }

    @Test
    void anEntityTickThatOutlivesItsWindowReachesNoLaterRecording() throws Exception {
        TickLevel level = allocate(TickLevel.class);
        List<Long> reports = new ArrayList<>();
        assertTrue(TickStats.startRecording(1, recording -> reports.add(recording.workerTicks())));
        TickStats.beginServerTick();
        level.body = () -> {
            TickStats.endServerTick();
            assertTrue(TickStats.startRecording(1, recording -> reports.add(recording.workerTicks())));
            TickStats.beginServerTick();
        };
        level.tick();
        TickStats.endServerTick();
        assertEquals(List.of(0L, 0L), reports, "a tick spanning two recordings cannot be counted in either one");
    }

    @Test
    void aResetDropsTheRunningRecording() {
        AtomicInteger reports = new AtomicInteger();
        TickStats.startRecording(1, _ -> reports.incrementAndGet());
        TickStats.resetEntityTickStats();
        TickStats.beginServerTick();
        TickStats.endServerTick();
        assertEquals(0, reports.get());
        assertTrue(TickStats.startRecording(1, _ -> reports.incrementAndGet()));
        TickStats.beginServerTick();
        TickStats.resetEntityTickStats();
        TickStats.endServerTick();
        assertEquals(0, reports.get());
    }

    private static final class TickLevel extends ServerLevel {
        Runnable body;

        private TickLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public void tickNonPassenger(Entity entity) { body.run(); }

        void tick() throws InstantiationException {
            Subject subject = allocate(Subject.class);
            subject.lease = new EntityTickLease();
            ParallelProcessor.tickEntityVanillaGuarded(this, subject, true);
        }
    }

    private static final class Subject extends Zombie implements ParallelProcessor.TickGuard {
        EntityTickLease lease;

        private Subject() { super(null); }
        @Override public EntityType<? extends Zombie> getType() { return EntityTypes.ZOMBIE; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }
}
