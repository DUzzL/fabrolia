package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.LocalMobCapCalculator;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Static state for {@code LocalMobCapCalculatorMixin}, kept outside the mixin
 * so adding initialized static fields cannot interfere with target instance initializers.
 */
public final class LocalCapSeedBridge {

    private LocalCapSeedBridge() {}

    /** Set while replaying census seed into the Java maps so native routing stands aside. */
    public static final ThreadLocal<Boolean> SEED_BYPASS = new ThreadLocal<>();

    public static final MobCategory[] CATS = MobCategory.values();

    private static final ThreadLocal<ArrayList<LocalMobCapCalculator.MobCounts>> SEED_RECORDING =
            new ThreadLocal<>();
    private static final ThreadLocal<ArrayList<LocalMobCapCalculator.MobCounts>> SEED_RECORDER_BUFFER =
            ThreadLocal.withInitial(ArrayList::new);

    /** Record {@code MobCounts.add} targets during one seed step and bypass native routing. */
    public static ArrayList<LocalMobCapCalculator.MobCounts> beginSeedRecording() {
        if (SEED_RECORDING.get() != null) {
            throw new IllegalStateException("nested local-cap seed recording");
        }
        ArrayList<LocalMobCapCalculator.MobCounts> touched = SEED_RECORDER_BUFFER.get();
        touched.clear();
        SEED_RECORDING.set(touched);
        SEED_BYPASS.set(Boolean.TRUE);
        return touched;
    }

    // set(null) rather than remove() to avoid re-creating the ThreadLocalMap entry per seed step.
    public static void endSeedRecording() {
        SEED_RECORDING.set(null);
        SEED_BYPASS.set(null);
    }

    public static void recordSeedIncrement(LocalMobCapCalculator.MobCounts counts) {
        ArrayList<LocalMobCapCalculator.MobCounts> touched = SEED_RECORDING.get();
        if (touched != null) {
            touched.add(counts);
        }
    }

    private static final ThreadLocal<AtomicIntegerArray[]> RESERVE_SCRATCH =
            ThreadLocal.withInitial(() -> new AtomicIntegerArray[8]);

    public static AtomicIntegerArray[] reserveScratch(int min) {
        AtomicIntegerArray[] a = RESERVE_SCRATCH.get();
        if (a.length < min) {
            a = new AtomicIntegerArray[Math.max(min, a.length * 2)];
            RESERVE_SCRATCH.set(a);
        }
        return a;
    }
}
