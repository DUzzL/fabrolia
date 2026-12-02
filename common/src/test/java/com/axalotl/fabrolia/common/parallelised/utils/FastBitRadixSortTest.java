package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

class FastBitRadixSortTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static Entity entityAt(double x, double y, double z) throws Exception {
        Field unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
        Entity e = (Entity) unsafe.allocateInstance(ItemEntity.class);
        Field posField = Entity.class.getDeclaredField("position");
        posField.setAccessible(true);
        posField.set(e, new Vec3(x, y, z));
        return e;
    }

    @Test
    void negativeNaNSortsAfterFiniteAndInfinityPreservingStability() throws Exception {
        double negNaN = Double.longBitsToDouble(0xfff8_0000_0000_0000L);
        Entity eNegNaN = entityAt(negNaN, 0.0, 0.0);
        Entity ePosNaN = entityAt(Double.NaN, 0.0, 0.0);
        Entity eInf = entityAt(Double.POSITIVE_INFINITY, 0.0, 0.0);
        Entity eFar = entityAt(10.0, 0.0, 0.0);
        Entity eNear1 = entityAt(1.0, 0.0, 0.0);
        Entity eNear2 = entityAt(-1.0, 0.0, 0.0);
        Entity eZero = entityAt(0.0, 0.0, 0.0);
        Entity eMid = entityAt(3.0, 0.0, 0.0);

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
}
