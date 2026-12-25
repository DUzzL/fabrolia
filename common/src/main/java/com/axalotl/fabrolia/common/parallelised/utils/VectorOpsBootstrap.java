package com.axalotl.fabrolia.common.parallelised.utils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One-shot probe for {@code jdk.incubator.vector}; guard all {@link VectorOps} references with {@link #AVAILABLE}. */
public final class VectorOpsBootstrap {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Vector");

    public static final boolean AVAILABLE = probe();

    private VectorOpsBootstrap() {}

    public static void logStatus() {
        if (AVAILABLE) {
            LOGGER.info("Vector API (jdk.incubator.vector) is resolved — SIMD fast-paths enabled.");
        } else {
            LOGGER.info("Vector API is not resolved — using the scalar fallback. " + "For extra throughput pass --add-modules=jdk.incubator.vector to the JVM.");
        }
    }

    private static boolean probe() {
        try {
            Class.forName("jdk.incubator.vector.DoubleVector", false, VectorOpsBootstrap.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError unavailable) {
            return false;
        }
    }
}
