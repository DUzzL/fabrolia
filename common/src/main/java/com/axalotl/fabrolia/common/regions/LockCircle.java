package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import net.minecraft.server.MinecraftServer;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.HashMap;
import java.util.Map;

/**
 * Tells a long wait between Main and an island from one that can never end.
 *
 * <p>Main may hold a monitor or lock of vanilla or of another mod while it waits for a claim. A unit that
 * waits for that lock, directly or through other threads, never gives its claim back. Every other unit
 * ends, however long it takes, as a long tick of vanilla does. The same holds the other way round for a
 * coordinator that parks until Main ran a call for it ({@link Watch}).
 */
final class LockCircle {

    private LockCircle() {}

    /**
     * Names a Fabrolia thread that waits for a lock the calling thread owns, and that lock, or returns
     * null. One reading can meet a wait that is just ending: only the same answer twice, some time
     * apart, proves a circle.
     */
    static String throughCurrentThread() {
        return read(null).worker;
    }

    /** What waits for a lock of the calling thread: a Fabrolia thread, and Main. Null for nothing. */
    private record Reading(String worker, String main) {
        private static final Reading NOTHING = new Reading(null, null);
    }

    private static Reading read(Thread main) {
        Map<Long, ThreadInfo> threads = new HashMap<>();
        for (ThreadInfo info : ManagementFactory.getThreadMXBean().dumpAllThreads(false, false, 0)) {
            if (info != null) threads.put(info.getThreadId(), info);
        }
        String waitingWorker = null;
        for (ThreadInfo start : threads.values()) {
            if (waitingWorker != null) break;
            if (start.getThreadName().startsWith("Fabrolia-")) waitingWorker = waits(start, threads);
        }
        ThreadInfo server = main == null ? null : threads.get(main.threadId());
        return new Reading(waitingWorker, server == null ? null : waits(server, threads));
    }

    private static String waits(ThreadInfo start, Map<Long, ThreadInfo> threads) {
        long self = Thread.currentThread().threadId();
        if (start.getThreadId() == self) return null;
        ThreadInfo waiter = start;
        for (int hops = 0; waiter != null && hops < threads.size(); hops++) {
            long owner = waiter.getLockOwnerId();
            if (owner == self) {
                return start.getThreadName() + " waits for " + waiter.getLockName()
                        + (waiter == start ? "" : " through " + waiter.getThreadName())
                        + ", which " + Thread.currentThread().getName() + " holds";
            }
            waiter = owner < 0L ? null : threads.get(owner);
        }
        return null;
    }

    /**
     * One wait of a parked coordinator, which keeps the locks it holds. Tells it that Main, or a worker
     * whose unit Main needs, waits for one of them. A reading stops all threads for a moment, so the
     * watch takes the first after {@link #FIRST_NANOS} and then ever fewer.
     */
    static final class Watch {
        static final long FIRST_NANOS = 10_000_000L;
        private static final long LONGEST_NANOS = 500_000_000L;

        private long pause;
        private long due;
        private Reading last = Reading.NOTHING;
        private String circle;
        private boolean main;

        Watch() {
            this(FIRST_NANOS);
        }

        /** For a wait that is seldom part of a circle and often lasts longer than {@link #FIRST_NANOS}. */
        Watch(long firstNanos) {
            pause = firstNanos;
            due = System.nanoTime() + firstNanos;
        }

        /** Proven by two readings; stays true. */
        boolean closed() {
            if (System.nanoTime() - due >= 0L && !main) look();
            return circle != null;
        }

        /** The proven circle goes through Main itself. */
        boolean mainWaits() {
            return main;
        }

        /** Who waits for which lock, once {@link #closed}. */
        String circle() {
            return circle;
        }

        private void look() {
            MinecraftServer server = ParallelProcessor.getServer();
            Reading now = read(server == null ? null : server.getRunningThread());
            if (now.main != null && now.main.equals(last.main)) {
                main = true;
                circle = now.main;
            } else if (circle == null && now.worker != null && now.worker.equals(last.worker)) {
                circle = now.worker;
            }
            boolean suspicious = now.main != null || now.worker != null;
            pause = suspicious ? FIRST_NANOS : Math.min(2 * pause, LONGEST_NANOS);
            last = now;
            due = System.nanoTime() + pause;
        }
    }
}
