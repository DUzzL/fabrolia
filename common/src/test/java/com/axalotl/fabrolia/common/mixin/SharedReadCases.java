package com.axalotl.fabrolia.common.mixin;

import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.axalotl.fabrolia.common.utils.PoiStripes;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.EasingType;
import net.minecraft.util.Keyframe;
import net.minecraft.util.KeyframeTrack;
import net.minecraft.world.attribute.AttributeTypes;
import net.minecraft.world.attribute.EnvironmentAttribute;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.attribute.LerpFunction;
import net.minecraft.world.attribute.modifier.FloatModifier;
import net.minecraft.world.clock.ClockInstance;
import net.minecraft.world.clock.WorldClock;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.NearestVisibleLivingEntities;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.timeline.AttributeTrackSampler;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntToDoubleFunction;
import java.util.function.LongSupplier;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SharedReadCases {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    static void workerSensors() throws Exception {
        var shortSight = observer(1, 4, 0);
        var longSight = observer(2, 16, 0);
        var target = observer(3, 4, 8);
        var firstScan = new CountDownLatch(1);
        var otherScan = new CountDownLatch(1);
        var shortTask = new FutureTask<Void>(() -> {
            scan(shortSight, () -> {
                var deferred = new NearestVisibleLivingEntities(null, shortSight, List.of(target));
                firstScan.countDown();
                await(otherScan);
                assertFalse(Sensor.isEntityTargetable(null, shortSight, target));
                assertFalse(Sensor.isEntityAttackable(null, shortSight, target));
                assertFalse(Sensor.isEntityAttackableIgnoringLineOfSight(null, shortSight, target));
                assertFalse(deferred.contains(target));
            });
            return null;
        });
        var longTask = new FutureTask<Void>(() -> {
            await(firstScan);
            try {
                scan(longSight, () -> assertTrue(Sensor.isEntityTargetable(null, longSight, target)));
            } finally {
                otherScan.countDown();
            }
            return null;
        });
        var first = startWorker(shortTask, true);
        var second = startWorker(longTask, true);
        try {
            longTask.get(5, SECONDS);
            shortTask.get(5, SECONDS);
        } finally {
            first.interrupt();
            second.interrupt();
        }
    }

    static void serialSensors() throws Exception {
        var shortSight = observer(1, 4, 0);
        var longSight = observer(2, 16, 0);
        var target = observer(3, 4, 8);
        var serialTurn = new FutureTask<Void>(() -> {
            scan(shortSight, () -> assertFalse(Sensor.isEntityTargetable(null, shortSight, target)));
            var deferred = new NearestVisibleLivingEntities(null, shortSight, List.of(target));
            scan(longSight, () -> assertTrue(Sensor.isEntityTargetable(null, longSight, target)));
            // Vanilla's last scan, even by another observer, supplies the uncached deferred check.
            assertTrue(deferred.contains(target));
            return null;
        });
        var worker = startWorker(serialTurn, false);
        try {
            serialTurn.get(5, SECONDS);
        } finally {
            worker.interrupt();
        }
    }

    static void timeTrack() throws Exception {
        var clock = new AtomicLong();
        var blockNext = new AtomicBoolean();
        var sampling = new CountDownLatch(1);
        var finishSample = new CountDownLatch(1);
        var track = track(() -> {
            if (blockNext.getAndSet(false)) {
                sampling.countDown();
                await(finishSample);
            }
            return clock.get();
        });
        assertEquals(11f, track.applyTimeBased(10f, 0));
        clock.set(10);
        blockNext.set(true);
        var pending = new FutureTask<>(() -> track.applyTimeBased(10f, 1));
        var thread = Thread.ofVirtual().start(pending);
        try {
            await(sampling);
            assertEquals(15f, track.applyTimeBased(10f, 1));
        } finally {
            finishSample.countDown();
            thread.join(5000);
        }
        assertEquals(15f, pending.get(5, SECONDS));
    }

    static void environmentInvalidation() throws Exception {
        var computing = new CountDownLatch(1);
        var finishSample = new CountDownLatch(1);
        var attribute = attribute();
        var environment = environment(attribute, tick -> {
            if (tick == 0) {
                computing.countDown();
                await(finishSample);
            }
            return 10 + tick;
        });
        var pending = new FutureTask<>(() -> environment.getDimensionValue(attribute));
        var thread = Thread.ofVirtual().start(pending);
        try {
            await(computing);
            environment.invalidateTickCache();
        } finally {
            finishSample.countDown();
            thread.join(5000);
        }
        assertEquals(11f, pending.get(5, SECONDS));
        assertEquals(11f, environment.getDimensionValue(attribute));
    }

    static void serialSamplers() {
        var clock = new AtomicLong();
        var track = track(clock::get);
        assertEquals(11f, track.applyTimeBased(10f, 0));
        clock.set(10);
        assertEquals(13f, track.applyTimeBased(12f, 0));
        assertEquals(17f, track.applyTimeBased(12f, 1));

        var attribute = attribute();
        var environment = environment(attribute, tick -> clock.get() + tick);
        assertEquals(10f, environment.getDimensionValue(attribute));
        clock.set(20);
        assertEquals(10f, environment.getDimensionValue(attribute));
        environment.invalidateTickCache();
        assertEquals(21f, environment.getDimensionValue(attribute));
    }

    static void poiTickets() throws Exception {
        var dirtyEntered = new CountDownLatch(1);
        var finishDirty = new CountDownLatch(1);
        var record = new Ticket(() -> {
            dirtyEntered.countDown();
            await(finishDirty);
        });
        assertTrue(PoiManager.Occupancy.HAS_SPACE.getTest().test(record));
        var stripe = PoiStripes.stripe(0, 0);
        var take = new FutureTask<>(() -> {
            synchronized (stripe) {
                return record.acquire();
            }
        });
        var thread = Thread.ofVirtual().start(take);
        try {
            await(dirtyEntered);
            assertFalse(PoiManager.Occupancy.HAS_SPACE.getTest().test(record));
            assertTrue(PoiManager.Occupancy.IS_OCCUPIED.getTest().test(record));
            assertEquals(0, record.pack().freeTickets());
        } finally {
            finishDirty.countDown();
            thread.join(5000);
        }
        assertTrue(take.get(5, SECONDS));
        synchronized (stripe) {
            assertTrue(record.release());
        }
        assertTrue(PoiManager.Occupancy.HAS_SPACE.getTest().test(record));
        assertFalse(PoiManager.Occupancy.IS_OCCUPIED.getTest().test(record));
    }

    private static void scan(Observer observer, Runnable query) {
        new Sensor<Observer>(20) {
            @Override protected void doTick(ServerLevel level, Observer body) { query.run(); }
            @Override public Set<MemoryModuleType<?>> requires() { return Set.of(); }
        }.tick(null, observer);
    }

    private static Observer observer(int id, double range, double x) throws Exception {
        var observer = TestUnsafe.allocate(Observer.class);
        observer.setId(id);
        observer.range = range;
        observer.brain = Brain.<Observer>provider(List.of()).makeBrain(observer, Brain.Packed.EMPTY);
        TestUnsafe.set(Entity.class, observer, "position", new Vec3(x, 0, 0));
        return observer;
    }

    private static RegionWorkerThread startWorker(Runnable action, boolean inCrowd) throws Exception {
        var constructor = RegionWorkerThread.class.getDeclaredConstructor(Runnable.class, String.class);
        constructor.setAccessible(true);
        var worker = constructor.newInstance(action, "shared-read-test");
        if (inCrowd) worker.crowdBody = TestUnsafe.allocate(CrowdPhase.Body.class);
        worker.setDaemon(true);
        worker.start();
        return worker;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static EnvironmentAttribute<Float> attribute() {
        return EnvironmentAttribute.builder(AttributeTypes.FLOAT).defaultValue(0f).build();
    }

    private static EnvironmentAttributeSystem environment(EnvironmentAttribute<Float> attribute, IntToDoubleFunction sample) {
        return EnvironmentAttributeSystem.builder()
                .addTimeBasedLayer(attribute, (value, tick) -> (float) sample.applyAsDouble(tick)).build();
    }

    private static AttributeTrackSampler<Float, Float> track(LongSupplier ticks) {
        var clock = new ClockInstance() {
            @Override public long totalTicks() { return ticks.getAsLong(); }
            @Override public float partialTick() { return 0; }
            @Override public float rate() { return 1; }
            @Override public boolean isPaused() { return false; }
        };
        var keyframes = new KeyframeTrack<>(List.of(new Keyframe<>(0, 1f), new Keyframe<>(10, 5f)), EasingType.LINEAR);
        return new AttributeTrackSampler<>(Holder.direct(new WorldClock()), Optional.empty(), FloatModifier.ADD,
                keyframes, LerpFunction.ofFloat(), holder -> clock);
    }

    private static final class Observer extends ArmorStand {
        private double range;
        private Brain<Observer> brain;

        private Observer() { super(null, null); }
        @Override public double getAttributeValue(Holder<Attribute> attribute) { return range; }
        @Override public Brain<Observer> getBrain() { return brain; }
        @Override public boolean canBeSeenByAnyone() { return true; }
        @Override public boolean canAttack(LivingEntity target) { return true; }
        @Override protected boolean considersEntityAsAlly(Entity target) { return false; }
        @Override public double getVisibilityPercent(ServerLevel level, Entity observer) { return 1; }
    }

    private static final class Ticket extends PoiRecord {
        private Ticket(Runnable dirty) { super(BlockPos.ZERO, Holder.direct(new PoiType(Set.of(), 1, 1)), dirty); }
        private boolean acquire() { return acquireTicket(); }
        private boolean release() { return releaseTicket(); }
    }
}
