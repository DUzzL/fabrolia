package com.axalotl.fabrolia.common.mixin.entity.sensor;

import com.axalotl.fabrolia.common.parallelised.utils.NearestLivingCandidates;
import com.axalotl.fabrolia.common.parallelised.utils.SensorCandidateScratch;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.NearestVisibleLivingEntities;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;

class NearestLivingEntitiesSensorTest {
    private static MethodHandle tick;
    private static sun.misc.Unsafe unsafe;
    private static Field position;

    @BeforeAll
    static void setup() throws ReflectiveOperationException {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        unsafe = (sun.misc.Unsafe) field.get(null);
        position = Entity.class.getDeclaredField("position");
        position.setAccessible(true);
        tick = MethodHandles.privateLookupIn(NearestLivingEntitiesSensorMixin.class, MethodHandles.lookup())
                .findVirtual(NearestLivingEntitiesSensorMixin.class, "doTick",
                        MethodType.methodType(void.class, ServerLevel.class, LivingEntity.class, Operation.class));
    }

    @Test
    void bothMemoriesKeepTheirStableOrderAfterTheQueryListAndScratchAreReused() throws ReflectiveOperationException {
        Fixture f = new Fixture();
        LivingEntity far = at(12), tieA = at(-3), tieB = at(3), replacement = at(1);
        f.level.candidates = new ArrayList<>(List.of(far, tieA, tieB));
        f.run();
        List<LivingEntity> retained = f.body.memory.nearest;
        NearestVisibleLivingEntities retainedVisible = f.body.memory.visible;
        assertOrder(retained, tieA, tieB, far);
        assertOrder(retainedVisible.nearbyEntities(), tieA, tieB, far);
        assertOrder(f.level.candidates, far, tieA, tieB);

        f.level.candidates.clear();
        f.level.candidates.add(replacement);
        f.run();
        assertOrder(f.body.memory.nearest, replacement);
        assertOrder(f.body.memory.visible.nearbyEntities(), replacement);

        f.level.candidates.clear();
        f.run();
        assertOrder(f.body.memory.nearest);
        assertOrder(f.body.memory.visible.nearbyEntities());
        assertOrder(retained, tieA, tieB, far);
        assertOrder(retainedVisible.nearbyEntities(), tieA, tieB, far);
    }

    @Test
    void outerGatherKeepsItsCandidatesWhenAHookTicksAnotherSensorDuringTheQuery()
            throws ReflectiveOperationException {
        Fixture outer = new Fixture(), inner = new Fixture();
        LivingEntity outerFar = at(12), outerNear = at(3), innerFar = at(14), innerNear = at(1);
        outer.level.candidates = new ArrayList<>(List.of(outerFar, outerNear));
        inner.level.candidates = new ArrayList<>(List.of(innerFar, innerNear));
        outer.level.afterFirst = inner::run;
        outer.run();
        assertOrder(outer.body.memory.nearest, outerNear, outerFar);
        assertOrder(inner.body.memory.nearest, innerNear, innerFar);
    }

    @Test
    void gatheredOrderIsVanillasStableDistanceSortForRandomCrowdsWithTies() throws ReflectiveOperationException {
        Random random = new Random(7);
        Fixture f = new Fixture();
        // Grows and shrinks the retained buffers and crosses the sorter's size thresholds.
        for (int size : new int[]{0, 1, 2, 16, 17, 300, 3000, 40, 5000, 65}) {
            for (boolean ties : new boolean[]{true, false}) {
                f.body.origin = new Vec3(random.nextInt(5), 0, random.nextInt(5));
                List<LivingEntity> crowd = new ArrayList<>(size);
                for (int i = 0; i < size; i++) {
                    crowd.add(ties
                            ? at(new Vec3(random.nextInt(9), random.nextInt(2), random.nextInt(9)))
                            : at(new Vec3(random.nextDouble() * 32, random.nextDouble(), random.nextDouble() * 32)));
                }
                f.level.candidates = crowd;
                f.run();
                List<LivingEntity> expected = new ArrayList<>(crowd);
                Vec3 origin = f.body.origin;
                expected.sort(Comparator.comparingDouble(entity -> origin.distanceToSqr(entity.position())));
                if (size == 0) {
                    assertOrder(f.body.memory.nearest);
                } else {
                    assertOrder(f.body.memory.nearest, expected.toArray(LivingEntity[]::new));
                }
            }
        }
    }

    @Test
    void customListUsesItsUntypedSnapshotWithoutFurtherObservations() throws ReflectiveOperationException {
        Fixture f = new Fixture();
        LivingEntity far = at(10), near = at(1);
        List<LivingEntity> provided = new ArrayList<>() {
            @Override public Object[] toArray() { f.trace.add("snapshot"); return new Object[]{far, near}; }
            @Override public <T> T[] toArray(T[] a) { throw new AssertionError("typed snapshot"); }
            @Override public int size() { throw new AssertionError("extra size read"); }
            @Override public LivingEntity get(int i) { throw new AssertionError("indexed observation"); }
        };
        SensorCandidateScratch.withSortedSnapshot(provided, false, f.level, f.body, (candidates, size, _, _) -> {
            assertEquals(2, size);
            assertSame(near, candidates[0]);
            assertSame(far, candidates[1]);
            return null;
        });
        assertEquals(List.of("snapshot", "position"), f.trace);
    }

    @Test
    void queryFailureLeavesNothingForTheNextGather() throws ReflectiveOperationException {
        Fixture f = new Fixture();
        LivingEntity stale = at(1), fresh = at(2);
        LinkageError failure = new LinkageError("query");
        f.level.candidates = new ArrayList<>(List.of(stale));
        f.level.afterFirst = () -> { throw failure; };
        assertSame(failure, assertThrows(LinkageError.class, f::run));
        assertNull(f.body.memory.nearest);
        f.level.afterFirst = null;
        f.level.candidates = new ArrayList<>(List.of(fresh));
        f.run();
        assertOrder(f.body.memory.nearest, fresh);
    }

    @Test
    void positionFailureDoesNotReplaceEitherMemory() throws ReflectiveOperationException {
        Fixture f = new Fixture();
        LivingEntity before = at(1), after = at(2);
        f.level.candidates = new ArrayList<>(List.of(before));
        f.run();
        List<LivingEntity> retained = f.body.memory.nearest;
        NearestVisibleLivingEntities retainedVisible = f.body.memory.visible;
        LinkageError failure = new LinkageError("position");
        f.level.candidates = new ArrayList<>(List.of(after));
        f.body.onPosition = () -> { throw failure; };
        assertSame(failure, assertThrows(LinkageError.class, f::run));
        assertSame(retained, f.body.memory.nearest);
        assertSame(retainedVisible, f.body.memory.visible);
        f.body.onPosition = null;
        f.run();
        assertOrder(f.body.memory.nearest, after);
        assertOrder(f.body.memory.visible.nearbyEntities(), after);
    }

    @Test
    void smallSnapshotStorageIsClearedAfterSuccessAndFailureWithoutKeepingAnOverflow()
            throws ReflectiveOperationException {
        Fixture f = new Fixture();
        LivingEntity far = at(12), near = at(3);
        List<LivingEntity> small = new ArrayList<>(List.of(far, near));
        // Deliberately observe idle slots through the scratch interface, without relying on GC timing.
        Object[] idle = snapshotStorage(f, small);
        assertCleared(idle);

        LinkageError failure = new LinkageError("consumer");
        assertSame(failure, assertThrows(LinkageError.class, () -> SensorCandidateScratch.withSortedSnapshot(
                small, true, f.level, f.body, (candidates, size, _, _) -> {
                    assertSame(idle, candidates);
                    assertEquals(2, size);
                    assertSame(near, candidates[0]);
                    assertSame(far, candidates[1]);
                    throw failure;
                })));
        assertCleared(idle);

        List<LivingEntity> overflow = new ArrayList<>(Collections.nCopies(1024, near));
        assertNotSame(idle, snapshotStorage(f, overflow));
        assertSame(idle, snapshotStorage(f, small));
        assertCleared(idle);
    }

    @Test
    void typedCandidatesKeepSensorOrderAndSurviveTheNextPublication() throws ReflectiveOperationException {
        Fixture f = new Fixture();
        LivingEntity villager = villagerAt(1), first = at(-3), tied = at(3);
        f.level.candidates = new ArrayList<>(List.of(first, tied, villager));
        f.run();
        NearestLivingCandidates retained = (NearestLivingCandidates) f.body.memory.visible.nearbyEntities();
        var before = retained.withoutVillagers();
        assertSame(first, before.next());
        assertSame(tied, before.next());
        assertFalse(before.hasNext());
        assertOrder(retained, villager, first, tied);

        f.level.candidates.clear();
        f.run();
        assertFalse(((NearestLivingCandidates) f.body.memory.visible.nearbyEntities()).withoutVillagers().hasNext());
        var after = retained.withoutVillagers();
        assertSame(first, after.next());
        assertSame(tied, after.next());
        assertFalse(after.hasNext());
    }

    @Test
    void typedScanSeesAnExcludedSlotReplacedWhileCheckingAnEarlierCandidate() throws ReflectiveOperationException {
        Fixture f = new Fixture();
        LivingEntity first = at(1), original = villagerAt(2), replacement = at(2);
        f.level.candidates = new ArrayList<>(List.of(original, first));
        f.run();
        NearestLivingCandidates snapshot = (NearestLivingCandidates) f.body.memory.visible.nearbyEntities();

        var candidates = snapshot.withoutVillagers();
        assertSame(first, candidates.next());
        f.body.memory.nearest.set(1, replacement);
        assertTrue(candidates.hasNext());
        assertSame(replacement, candidates.next());
        assertFalse(candidates.hasNext());
    }

    @Test
    void typedScanSeesAnExcludedSlotReplacedThroughAnExistingListView() throws ReflectiveOperationException {
        Fixture f = new Fixture();
        LivingEntity original = villagerAt(1), replacement = at(1);
        f.level.candidates = new ArrayList<>(List.of(original));
        f.run();
        NearestLivingCandidates snapshot = (NearestLivingCandidates) f.body.memory.visible.nearbyEntities();

        var view = f.body.memory.nearest.subList(0, 1);
        var filter = new NearestLivingCandidates.WithoutVillagers(candidate -> true);
        assertFalse(filter.test(snapshot.withoutVillagers().next()));
        view.set(0, replacement);
        var candidates = snapshot.withoutVillagers();
        LivingEntity selected = candidates.next();
        assertTrue(filter.test(selected));
        assertSame(replacement, selected);
        assertFalse(candidates.hasNext());
    }

    private static Object[] snapshotStorage(Fixture f, List<LivingEntity> list) {
        return SensorCandidateScratch.withSortedSnapshot(list, true, f.level, f.body, (candidates, _, _, _) -> candidates);
    }

    private static void assertCleared(Object[] storage) {
        for (Object candidate : storage) assertNull(candidate);
    }

    private static void assertOrder(List<LivingEntity> actual, LivingEntity... expected) {
        assertEquals(expected.length, actual.size());
        // Constructor-free fixtures share an entity ID, so equals would miss a permutation.
        for (int i = 0; i < expected.length; i++) assertSame(expected[i], actual.get(i), "index " + i);
    }

    private static LivingEntity at(double x) throws ReflectiveOperationException {
        return at(new Vec3(x, 0, 0));
    }

    private static LivingEntity at(Vec3 where) throws ReflectiveOperationException {
        Piglin entity = allocate(Piglin.class);
        position.set(entity, where);
        return entity;
    }

    private static LivingEntity villagerAt(double x) throws ReflectiveOperationException {
        Villager entity = allocate(Villager.class);
        position.set(entity, new Vec3(x, 0, 0));
        return entity;
    }

    private static final class Fixture {
        final List<String> trace = new ArrayList<>();
        final Level level = allocate(Level.class);
        final Body body = allocate(Body.class);

        Fixture() throws ReflectiveOperationException {
            level.trace = trace;
            body.trace = trace;
            body.memory = new Memory(trace);
            body.setBoundingBox(new AABB(0, 0, 0, 1, 1, 1));
        }

        void run() {
            try {
                tick.invokeExact(new NearestLivingEntitiesSensorMixin<Piglin>(), (ServerLevel) level,
                        (LivingEntity) body, (Operation<Void>) null);
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Throwable unexpected) {
                throw new AssertionError(unexpected);
            }
        }
    }

    private static final class Level extends ServerLevel {
        private Level() { super(null, null, null, null, null, null, null, false); }
        List<String> trace;
        List<LivingEntity> candidates;
        Runnable afterFirst;

        /** Appends as vanilla does, one candidate at a time; the alive filter needs a real world. */
        @Override @SuppressWarnings("unchecked")
        public <T extends Entity> void getEntities(EntityTypeTest<Entity, T> type, AABB box,
                Predicate<? super T> filter, List<? super T> output) {
            trace.add("query");
            boolean first = true;
            for (LivingEntity candidate : candidates) {
                output.add((T) candidate);
                if (first && afterFirst != null) afterFirst.run();
                first = false;
            }
        }
    }

    private static final class Body extends Piglin {
        private Body() { super(null, null); }
        List<String> trace;
        Memory memory;
        Runnable onPosition;
        Vec3 origin;

        @Override public double getAttributeValue(Holder<Attribute> attribute) { trace.add("range"); return 16; }
        @Override public Brain<Piglin> getBrain() { trace.add("brain"); return memory; }
        @Override public Vec3 position() {
            trace.add("position");
            if (onPosition != null) onPosition.run();
            return origin == null ? Vec3.ZERO : origin;
        }
    }

    private static final class Memory extends Brain<Piglin> {
        final List<String> trace;
        List<LivingEntity> nearest;
        NearestVisibleLivingEntities visible;

        Memory(List<String> trace) { this.trace = trace; }

        @Override @SuppressWarnings("unchecked")
        public <U> void setMemory(MemoryModuleType<U> type, U value) {
            if (type.equals(MemoryModuleType.NEAREST_LIVING_ENTITIES)) {
                trace.add("nearest");
                nearest = (List<LivingEntity>) value;
            } else {
                assertSame(MemoryModuleType.NEAREST_VISIBLE_LIVING_ENTITIES, type);
                trace.add("visible");
                visible = (NearestVisibleLivingEntities) value;
            }
        }
    }
}
