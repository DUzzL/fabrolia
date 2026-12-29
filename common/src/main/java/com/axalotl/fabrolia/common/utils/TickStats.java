package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import net.minecraft.world.entity.EntityType;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public final class TickStats {
    private TickStats() {}

    private static final AtomicReference<Recording> REQUEST = new AtomicReference<>();

    /** Arms a recording for the next complete server tick. */
    public static boolean startRecording(int ticks, Consumer<Recording> report) {
        if (REQUEST.get() != null) return false;
        return REQUEST.compareAndSet(null, new Recording(ticks, report));
    }

    /** Main, before any work in tickChildren. */
    public static void beginServerTick() {
        Recording recording = REQUEST.get();
        if (recording != null && recording.remaining < 0) recording.remaining = recording.ticks;
    }

    /** Main, after every successful tickChildren. A request made within it may still be armed. */
    public static void endServerTick() {
        Recording recording = currentRecording();
        if (recording == null || --recording.remaining > 0) return;
        RegionScheduler.commitSuccessIfHealthy(TickStats::resetEntityTickStats);
        recording.report.accept(recording);
    }

    public static Recording currentRecording() {
        Recording recording = REQUEST.get();
        return recording != null && recording.remaining > 0 ? recording : null;
    }

    /** Remaining ticks of an armed or running request. */
    public static int ticksLeft() {
        Recording recording = REQUEST.get();
        return recording == null ? 0 : Math.abs(recording.remaining);
    }

    /** Discards an armed or running request without sending its report. */
    public static void resetEntityTickStats() {
        REQUEST.set(null);
    }

    public static final class Recording {
        private final int ticks;
        private final Consumer<Recording> report;
        /** Negative until the window opens, positive while collecting, zero at completion. Main writes. */
        private volatile int remaining;
        private final Map<EntityType<?>, Time> byType = new ConcurrentHashMap<>();
        private final Time total = new Time();
        private final AtomicLong mainCount = new AtomicLong();
        private final AtomicLong workerCount = new AtomicLong();
        private final AtomicLong batchWallNanos = new AtomicLong();

        private Recording(int ticks, Consumer<Recording> report) {
            this.ticks = ticks;
            this.remaining = -ticks;
            this.report = report;
        }

        public void recordEntityTick(EntityType<?> type, boolean worker, long elapsedNanos) {
            // Resolve the metric outside the fail-stop gate.
            Time time = byType.computeIfAbsent(type, _ -> new Time());
            RegionScheduler.commitSuccessIfHealthy(() -> {
                if (currentRecording() != this) return;
                if (worker) {
                    time.workerNanos.addAndGet(elapsedNanos);
                    total.workerNanos.addAndGet(elapsedNanos);
                    workerCount.incrementAndGet();
                } else {
                    time.mainNanos.addAndGet(elapsedNanos);
                    total.mainNanos.addAndGet(elapsedNanos);
                    mainCount.incrementAndGet();
                }
            });
        }

        public void recordBatchWall(long elapsedNanos) {
            RegionScheduler.commitSuccessIfHealthy(() -> {
                if (currentRecording() == this) batchWallNanos.addAndGet(elapsedNanos);
            });
        }

        public int ticks() { return ticks; }
        public long mainTicks() { return mainCount.get(); }
        public long workerTicks() { return workerCount.get(); }
        public double totalMSPT() { return total.mspt(ticks); }
        public double batchWallMSPT() { return batchWallNanos.get() / 1_000_000.0 / ticks; }

        public double msptForType(EntityType<?> type) {
            Time time = byType.get(type);
            return time == null ? 0.0 : time.mspt(ticks);
        }

        public double speedup() {
            long wall = batchWallNanos.get();
            return wall == 0 ? 0.0 : (total.mainNanos.get() + total.workerNanos.get()) / (double) wall;
        }
    }

    private static final class Time {
        final AtomicLong mainNanos = new AtomicLong();
        final AtomicLong workerNanos = new AtomicLong();

        double mspt(int ticks) {
            return (mainNanos.get() + workerNanos.get() / (double) Math.max(1, ParallelProcessor.getPoolSize()))
                    / 1_000_000.0 / ticks;
        }
    }
}
