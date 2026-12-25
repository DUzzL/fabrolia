package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import net.minecraft.server.MinecraftServer;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.HashMap;
import java.util.Map;

/**
 * Distinguishes a slow wait between Main and an island from a lock cycle (deadlock) where one side
 * holds a monitor/lock that the other side waits for while holding or awaiting an island claim.
 */
final class LockCircle {

    private LockCircle() {}

    /**
     * Names a Fabrolia thread waiting on a lock held by the caller, or null (requires two spaced readings to prove).
     */
    static String throughCurrentThread() {
        return read(null).worker;
    }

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

    /** Backoff watch for a parked coordinator; dumps threads starting after {@link #FIRST_NANOS} to detect cycles. */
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

        Watch(long firstNanos) {
            pause = firstNanos;
            due = System.nanoTime() + firstNanos;
        }

        /** Proven by two consecutive readings; stays true. */
        boolean closed() {
            if (System.nanoTime() - due >= 0L && !main) look();
            return circle != null;
        }

        boolean mainWaits() {
            return main;
        }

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
