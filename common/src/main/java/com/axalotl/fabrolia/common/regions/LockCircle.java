package com.axalotl.fabrolia.common.regions;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.HashMap;
import java.util.Map;

/**
 * Tells a long island unit from one that can never end, for a thread that waits for the unit's claim.
 *
 * <p>Main may hold a monitor or lock of vanilla or of another mod while it waits for a claim. A unit that
 * waits for that lock, directly or through other threads, never gives its claim back. Every other unit
 * ends, however long it takes, as a long tick of vanilla does.
 */
final class LockCircle {

    private LockCircle() {}

    /**
     * Names a Fabrolia thread that waits for a lock the calling thread owns, and that lock, or returns
     * null. One reading can meet a wait that is just ending: only the same answer twice, some time
     * apart, proves a circle.
     */
    static String throughCurrentThread() {
        Map<Long, ThreadInfo> threads = new HashMap<>();
        for (ThreadInfo info : ManagementFactory.getThreadMXBean().dumpAllThreads(false, false, 0)) {
            if (info != null) threads.put(info.getThreadId(), info);
        }
        long self = Thread.currentThread().threadId();
        for (ThreadInfo start : threads.values()) {
            if (start.getThreadId() == self || !start.getThreadName().startsWith("Fabrolia-")) continue;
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
        }
        return null;
    }
}
