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

import static org.junit.jupiter.api.Assertions.assertSame;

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
