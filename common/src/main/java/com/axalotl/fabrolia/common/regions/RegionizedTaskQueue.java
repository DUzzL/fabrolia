package com.axalotl.fabrolia.common.regions;

import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-{@link Region} MPSC task FIFO (any thread submits; only the claim holder drains).
 * Uses a lock-free deque with an atomic size counter so dispatchers can skip empty regions cheaply.
 */
public final class RegionizedTaskQueue {
    private final ConcurrentLinkedDeque<Runnable> tasks = new ConcurrentLinkedDeque<>();
    private final AtomicInteger size = new AtomicInteger();

    public void submit(Runnable r) {
        tasks.add(r);
        size.incrementAndGet();
    }

    public Runnable poll() {
        Runnable r = tasks.poll();
        if (r != null) size.decrementAndGet();
        return r;
    }

    /**
     * Drain up to {@code maxTasks} tasks on the caller thread. The first failure propagates
     * unchanged and leaves remaining tasks queued rather than continuing against partial state.
     */
    public int drain(int maxTasks) {
        int n = 0;
        for (; n < maxTasks; n++) {
            Runnable r = poll();
            if (r == null) return n;
            r.run();
        }
        return n;
    }

    public boolean isEmpty() { return size.get() <= 0; }
    public int size() { return Math.max(0, size.get()); }
}
