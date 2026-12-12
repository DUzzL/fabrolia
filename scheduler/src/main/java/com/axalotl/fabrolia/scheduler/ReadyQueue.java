package com.axalotl.fabrolia.scheduler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Placement for already-published work signals. This queue owns neither the work
 * nor its admission, completion, cancellation or execution context.
 *
 * <p>External work is FIFO. A worker can prefer its own bounded FIFO for four
 * selections, then alternates giving the shared head and a rotating victim the
 * first opportunity. Every local element is stealable immediately, including
 * while its owner is blocked. No element moves or sits in a consumer-side buffer.
 * Fairness is in opportunities to select work, not time spent running a body.
 */
public final class ReadyQueue<E> {
    private static final int MAX_LOCAL_BURST = 4;
    private static final int LOCAL_CAPACITY = 8;

    private final ConcurrentLinkedQueue<E> external = new ConcurrentLinkedQueue<>();
    private final List<Local<E>> locals;

    public ReadyQueue(int workers) {
        var built = new ArrayList<Local<E>>(workers);
        for (int i = 0; i < workers; i++) built.add(new Local<>(next(i, workers)));
        locals = List.copyOf(built);
    }

    /** Negative producer index selects shared FIFO; a full local FIFO spills here too. */
    public void offer(E entry, int producer) {
        Objects.requireNonNull(entry);
        if (producer < 0 || !locals.get(producer).offer(entry)) external.add(entry);
    }

    /**
     * Only the identified worker calls with its own nonnegative index; its select
     * cursor is thread-confined. Management and foreign helpers use a negative index.
     * One successful poll transfers the original signal, including any receipt, to its caller.
     */
    public E poll(int worker) {
        if (worker < 0) {
            E entry = external.poll();
            if (entry != null) return entry;
            for (int i = 0; i < locals.size(); i++) {
                entry = locals.get(i).poll();
                if (entry != null) return entry;
            }
            return null;
        }
        Local<E> own = locals.get(worker);
        if (own.localBurst < MAX_LOCAL_BURST) {
            E entry = own.poll();
            if (entry != null) {
                own.localBurst++;
                return entry;
            }
        }
        own.localBurst = 0;
        boolean preferVictim = own.preferVictim;
        own.preferVictim = !preferVictim;
        E entry = preferVictim ? steal(worker, own) : external.poll();
        if (entry == null) entry = preferVictim ? external.poll() : steal(worker, own);
        if (entry != null) return entry;
        entry = own.poll();
        if (entry != null) own.localBurst = 1;
        return entry;
    }

    private E steal(int worker, Local<E> own) {
        int count = locals.size();
        int victim = own.nextVictim;
        for (int checked = 0; checked < count; checked++) {
            int candidate = victim;
            victim = next(victim, count);
            if (candidate == worker) continue;
            E entry = locals.get(candidate).poll();
            if (entry != null) {
                own.nextVictim = victim;
                own.stolen++;
                return entry;
            }
        }
        return null;
    }

    private static int next(int worker, int count) {
        return worker + 1 == count ? 0 : worker + 1;
    }

    /** No estimated count: checks the shared lane and every bounded lane. */
    public boolean isEmpty() {
        if (!external.isEmpty()) return false;
        for (int i = 0; i < locals.size(); i++) {
            if (!locals.get(i).isEmpty()) return false;
        }
        return true;
    }

    /** Cheap park scout; exact/quiescence callers use {@link #isEmpty()}. */
    public boolean mayHaveWork() {
        if (external.peek() != null) return true;
        for (int i = 0; i < locals.size(); i++) {
            if (locals.get(i).nonempty) return true;
        }
        return false;
    }

    /** Diagnostic only; not a quiescence predicate. */
    public int size() {
        int size = external.size();
        for (int i = 0; i < locals.size(); i++) size += locals.get(i).size();
        return size;
    }

    /** Approximate number of cross-worker local signals detached; not claims or completed work. */
    public long steals() {
        long count = 0;
        for (int i = 0; i < locals.size(); i++) count += locals.get(i).stolen;
        return count;
    }

    private static final class Local<E> {
        private final ArrayDeque<E> entries = new ArrayDeque<>(LOCAL_CAPACITY);
        // A cheap polling prefilter; the physical queue remains authoritative for lifecycle checks.
        private volatile boolean nonempty;
        private volatile long stolen;
        // Plain fields: only the corresponding worker's poll accesses these.
        private int localBurst;
        private int nextVictim;
        private boolean preferVictim;

        Local(int nextVictim) {
            this.nextVictim = nextVictim;
        }

        synchronized boolean offer(E entry) {
            if (entries.size() == LOCAL_CAPACITY) return false;
            entries.addLast(entry);
            if (!nonempty) nonempty = true;
            return true;
        }

        E poll() {
            if (!nonempty) return null;
            synchronized (this) {
                E entry = entries.pollFirst();
                if (entry != null && entries.isEmpty()) nonempty = false;
                return entry;
            }
        }
        synchronized boolean isEmpty() { return entries.isEmpty(); }
        synchronized int size() { return entries.size(); }
    }
}
