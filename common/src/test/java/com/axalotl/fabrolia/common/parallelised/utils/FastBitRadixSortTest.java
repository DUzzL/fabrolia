package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Comparator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FastBitRadixSortTest {
    private static sun.misc.Unsafe unsafe;
    private static Field position;

    @BeforeAll
    static void setup() throws ReflectiveOperationException {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field access = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        access.setAccessible(true);
        unsafe = (sun.misc.Unsafe) access.get(null);
        position = Entity.class.getDeclaredField("position");
        position.setAccessible(true);
    }

    @Test
    void negativeNaNSortsAfterFiniteAndInfinityPreservingStability() throws ReflectiveOperationException {
        double negNaN = Double.longBitsToDouble(0xfff8_0000_0000_0000L);
        Entity eNegNaN = at(negNaN, 0.0, 0.0);
        Entity ePosNaN = at(Double.NaN, 0.0, 0.0);
        Entity eInf = at(Double.POSITIVE_INFINITY, 0.0, 0.0);
        Entity eFar = at(10.0, 0.0, 0.0);
        Entity eNear1 = at(1.0, 0.0, 0.0);
        Entity eNear2 = at(-1.0, 0.0, 0.0);
        Entity eZero = at(0.0, 0.0, 0.0);
        Entity eMid = at(3.0, 0.0, 0.0);

        Object[] entities = new Object[] {
                eNegNaN, eFar, eNear1, eInf, eNear2, ePosNaN, eMid, eZero
        };
        new FastBitRadixSort().sort(entities, entities.length, Vec3.ZERO);

        assertSame(eZero, entities[0]);
        assertSame(eNear1, entities[1], "equal distances must preserve encounter order");
        assertSame(eNear2, entities[2], "equal distances must preserve encounter order");
        assertSame(eMid, entities[3]);
        assertSame(eFar, entities[4]);
        assertSame(eInf, entities[5]);
        assertSame(eNegNaN, entities[6], "negative NaN must canonicalize after +Infinity");
        assertSame(ePosNaN, entities[7], "NaN ties must preserve encounter order");
    }

    @Test
    void vectorOpsCanonicalizesNegativeNaN() {
        if (!VectorOpsBootstrap.AVAILABLE) return;
        double negNaN = Double.longBitsToDouble(0xfff8_0000_0000_0000L);
        int n = 11;
        double[] ex = new double[n];
        double[] ey = new double[n];
        double[] ez = new double[n];
        long[] bits = new long[n];
        for (int i = 0; i < n; i++) {
            ex[i] = (i % 3 == 0) ? negNaN : i;
        }
        VectorOps.batchDistanceSquaredBits(ex, ey, ez, 0.0, 0.0, 0.0, bits, n);
        long canonicalNaN = Double.doubleToLongBits(Double.NaN);
        for (int i = 0; i < n; i++) {
            if (i % 3 == 0) {
                assertEquals(canonicalNaN, bits[i], "lane " + i + " must canonicalize -NaN");
            } else {
                assertEquals(Double.doubleToLongBits((double) i * i), bits[i]);
            }
        }
    }

    @Test
    void matchesStableSquaredDistanceOrderWithoutTouchingTheSuffix() throws ReflectiveOperationException {
        Vec3 target = new Vec3(2, -1, 3);
        Object[] candidates = {
                at(4, -1, 3), at(Double.NaN), at(2, 1, 3), at(5), at(2, -1, 5), at(-0.0),
                at(Double.NEGATIVE_INFINITY), at(2), at(+0.0), at(Double.POSITIVE_INFINITY),
                at(1), at(Double.MAX_VALUE), at(Double.MIN_VALUE), at(-1),
                at(Double.NaN), at(-5), new Object()
        };
        int size = candidates.length - 1;
        Object[] expected = candidates.clone();
        Arrays.sort(expected, 0, size, Comparator.comparingDouble(candidate -> {
            Entity entity = (Entity) candidate;
            return target.distanceToSqr(entity.getX(), entity.getY(), entity.getZ());
        }));
        new FastBitRadixSort().sort(candidates, size, target);
        assertOrder(expected, candidates);
    }

    @Test
    void allEqualDistanceKeysPreserveEncounterOrderAboveTheInsertionCutoff() throws ReflectiveOperationException {
        Object[] candidates = new Object[128];
        for (int i = 0; i < candidates.length; i++) candidates[i] = at((i & 1) == 0 ? 7 : -7);
        Object[] encounter = candidates.clone();
        new FastBitRadixSort().sort(candidates, candidates.length, Vec3.ZERO);
        assertOrder(encounter, candidates);
    }

    @Test
    void largeMixedTieGroupsAndSmallerReusedPrefixMatchVanillaWhenSortingLocally() throws ReflectiveOperationException {
        var sort = new FastBitRadixSort();
        Object[] candidates = new Object[2052];
        for (int size : new int[]{2051, 127}) {
            for (int i = 0; i < size; i++) {
                candidates[i] = at(switch (i % 5) {
                    case 0 -> 9;
                    case 1 -> Math.nextUp(1.0);
                    case 2 -> -1;
                    case 3 -> 3;
                    default -> 1;
                });
            }
            candidates[size] = new Object();
            Object[] expected = candidates.clone();
            Arrays.sort(expected, 0, size, Comparator.comparingDouble(
                    candidate -> ((Entity) candidate).distanceToSqr(Vec3.ZERO)));

            sort.sort(candidates, size, Vec3.ZERO);

            assertOrder(expected, candidates);
        }
    }

    @Test
    void failureWhileReadingCandidateCoordinatesLeavesEncounterOrderAndAllowsAnotherSort()
            throws ReflectiveOperationException {
        var sort = new FastBitRadixSort();
        Entity far = at(7), middle = at(3), close = at(1);
        // The constructor-free candidate has no position until the test supplies it.
        Entity broken = (ItemEntity) unsafe.allocateInstance(ItemEntity.class);
        Object tail = new Object();
        Object[] candidates = {far, middle, broken, close, tail};
        Object[] encounter = candidates.clone();

        assertThrows(NullPointerException.class, () -> sort.sort(candidates, 4, Vec3.ZERO));
        assertOrder(encounter, candidates);

        position.set(broken, new Vec3(-1, 0, 0));
        sort.sort(candidates, 4, Vec3.ZERO);
        assertOrder(new Object[]{broken, close, middle, far, tail}, candidates);
    }

    private static void assertOrder(Object[] expected, Object[] actual) {
        // The constructor-free fixtures share an entity ID; Entity.equals cannot detect permutations.
        for (int i = 0; i < expected.length; i++) assertSame(expected[i], actual[i], "index " + i);
    }

    private static Entity at(double x) throws ReflectiveOperationException {
        return at(x, 0, 0);
    }

    private static Entity at(double x, double y, double z) throws ReflectiveOperationException {
        ItemEntity entity = (ItemEntity) unsafe.allocateInstance(ItemEntity.class);
        position.set(entity, new Vec3(x, y, z));
        return entity;
    }
}
