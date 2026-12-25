package com.axalotl.fabrolia.common.parallelised.utils;

import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/** SIMD batch kernels; gate every reference through {@link VectorOpsBootstrap#AVAILABLE}. */
public final class VectorOps {

    private static final VectorSpecies<Double> SP  = DoubleVector.SPECIES_PREFERRED;
    private static final int                   LEN = SP.length();

    private VectorOps() {}

    /**
     * Canonical IEEE-754 bits of squared distances to (tx, ty, tz), matching scalar {@code Double.doubleToLongBits}.
     */
    public static void batchDistanceSquaredBits(
            double[] ex, double[] ey, double[] ez,
            double tx, double ty, double tz,
            long[] outBits, int n) {

        DoubleVector vtx = DoubleVector.broadcast(SP, tx);
        DoubleVector vty = DoubleVector.broadcast(SP, ty);
        DoubleVector vtz = DoubleVector.broadcast(SP, tz);
        DoubleVector nanCanonical = DoubleVector.broadcast(SP, Double.NaN);

        int upper = SP.loopBound(n);
        int i = 0;
        for (; i < upper; i += LEN) {
            DoubleVector dx = DoubleVector.fromArray(SP, ex, i).sub(vtx);
            DoubleVector dy = DoubleVector.fromArray(SP, ey, i).sub(vty);
            DoubleVector dz = DoubleVector.fromArray(SP, ez, i).sub(vtz);
            DoubleVector distSq = dx.mul(dx).add(dy.mul(dy)).add(dz.mul(dz));
            distSq.blend(nanCanonical, distSq.test(VectorOperators.IS_NAN))
                    .reinterpretAsLongs().intoArray(outBits, i);
        }
        for (; i < n; i++) {
            double dx = ex[i] - tx;
            double dy = ey[i] - ty;
            double dz = ez[i] - tz;
            outBits[i] = Double.doubleToLongBits(dx * dx + dy * dy + dz * dz);
        }
    }
}
