package com.axalotl.fabrolia.common.utils;

import net.minecraft.world.entity.EntityType;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Consumer;

/**
 * The entity tick recording of {@code /fabrolia stats entity <count> <ticks>}: at most one at a time.
 *
 * <p>A recording waits for the next Main tick to start, then covers whole server ticks, each with
 * the gap to its successor (islands keep ticking there). It closes when the tick after its last
 * one starts. Every recording owns its counters, so work that outlives its window cannot reach a
 * later one.
 */
public final class TickStats {

    private static final AtomicReference<Recording> ACTIVE = new AtomicReference<>();

    private TickStats() {}

    /**
     * @param onComplete receives the closed recording once, on Main; dropped by {@link #discardRecording}
     * @return false, with nothing changed, while another recording waits or runs
     */
    public static boolean startRecording(int ticks, Consumer<Recording> onComplete) {
        return ACTIVE.compareAndSet(null, new Recording(ticks, onComplete));
    }

    public static boolean hasRecording() {
        return ACTIVE.get() != null;
    }

    /** The recording whose window is open now, else null. Any thread. */
    public static Recording runningOrNull() {
        Recording recording = ACTIVE.get();
        return recording != null && recording.running ? recording : null;
    }

    /**
     * Main, before a {@code tickServer} call.
     *
     * @param tickCount the server's tick count; a paused server does not advance it
     * @return the recording this boundary closed, else null
     */
    public static Recording onTickStart(int tickCount) {
        Recording recording = ACTIVE.get();
        if (recording == null) return null;
        if (!recording.running) {
            recording.firstTick = tickCount;
            recording.running = true;
            return null;
        }
        int elapsed = tickCount - recording.firstTick;
        if (elapsed < recording.requestedTicks) return null;
        recording.ticks = elapsed;
        recording.closeWindow();
        return ACTIVE.compareAndSet(recording, null) ? recording : null;
    }

    /** Server stop: the recording ends without a result. */
    public static void discardRecording() {
        Recording recording = ACTIVE.getAndSet(null);
        if (recording != null) recording.closeWindow();
    }

    public static final class Recording {
        private final int requestedTicks;
        private final Consumer<Recording> onComplete;
        private final Map<EntityType<?>, Work> workByType = new ConcurrentHashMap<>();
        private volatile boolean running;
        private final StampedLock window = new StampedLock();
        private volatile Thread orderedMain;
        // Main only.
        private int firstTick;
        private int ticks;
        private long entityPhaseNanos;

        private Recording(int requestedTicks, Consumer<Recording> onComplete) {
            this.requestedTicks = requestedTicks;
            this.onComplete = onComplete;
        }

        public boolean isRunning() {
            return running;
        }

        /** Creates the type's counters if needed; do this outside the success cut, which only adds. */
        public Work workOf(EntityType<?> type) {
            return workByType.computeIfAbsent(type, _ -> new Work());
        }

        /** Only the two counter writes participate; the report never waits for entity bodies. */
        public void commit(Work work, boolean worker, long nanos) {
            long stamp = window.readLock();
            try {
                if (running) work.add(worker, nanos);
            } finally {
                window.unlockRead(stamp);
            }
        }

        private void closeWindow() {
            long stamp = window.writeLock();
            try {
                running = false;
            } finally {
                window.unlockWrite(stamp);
            }
        }

        /** A Main-side command can pump another entity tick from inside the ordered pass. */
        public boolean inOrderedMainTick() {
            return orderedMain == Thread.currentThread();
        }

        public long measureOrderedMain(Runnable body) {
            if (inOrderedMainTick()) {
                body.run();
                return 0;
            }
            orderedMain = Thread.currentThread();
            try {
                long start = System.nanoTime();
                body.run();
                return System.nanoTime() - start;
            } finally {
                orderedMain = null;
            }
        }

        /** Main: one level's entity phase, wall time. */
        public void addEntityPhase(long nanos) {
            entityPhaseNanos += nanos;
        }

        public void complete() {
            onComplete.accept(this);
        }

        // ---- result of a closed recording ----

        /** Server ticks covered. */
        public int ticks() {
            return ticks;
        }

        /** Main's wall time in the entity phases of all levels. */
        public long entityPhaseNanos() {
            return entityPhaseNanos;
        }

        /** Nanoseconds spent in this type's ticks, summed over all threads. */
        public long nanosOf(EntityType<?> type) {
            Work work = workByType.get(type);
            return work == null ? 0L : work.workerNanos() + work.mainNanos();
        }

        /** The sum of every type's counters. */
        public Work total() {
            Work total = new Work();
            for (Work work : workByType.values()) {
                total.workerNanos.addAndGet(work.workerNanos());
                total.workerTicks.addAndGet(work.workerTicks());
                total.mainNanos.addAndGet(work.mainNanos());
                total.mainTicks.addAndGet(work.mainTicks());
            }
            return total;
        }

        public double millisPerTick(long nanos) {
            return nanos / 1_000_000.0 / ticks;
        }
    }

    /** Entity ticks and the time inside them, split by the thread that ran them. */
    public static final class Work {
        private final AtomicLong workerNanos = new AtomicLong();
        private final AtomicLong workerTicks = new AtomicLong();
        private final AtomicLong mainNanos = new AtomicLong();
        private final AtomicLong mainTicks = new AtomicLong();

        private void add(boolean worker, long nanos) {
            (worker ? workerNanos : mainNanos).addAndGet(nanos);
            (worker ? workerTicks : mainTicks).incrementAndGet();
        }

        public long workerNanos() { return workerNanos.get(); }
        public long workerTicks() { return workerTicks.get(); }
        public long mainNanos() { return mainNanos.get(); }
        public long mainTicks() { return mainTicks.get(); }
    }
}
