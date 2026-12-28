package com.axalotl.fabrolia.common.regions;

import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentHashMap;

/** Per-ticket FIFO queue of chunk-ticket updates handed from islands to Main, settled before Main modifies a ticket. */
public final class TicketsOnTheWay {

    private final ConcurrentHashMap<Object, ArrayDeque<Runnable>> waiting = new ConcurrentHashMap<>();
    /** Main-confined: ticket currently being settled, or null. */
    private Object running;

    /** Queues {@code change} for {@code ticket} and returns a Main task that runs the oldest pending change for it. */
    public Runnable handOver(Object ticket, Runnable change) {
        waiting.compute(ticket, (key, changes) -> {
            if (changes == null) changes = new ArrayDeque<>(2);
            changes.add(change);
            return changes;
        });
        return new Signal(ticket);
    }

    /** Only these Main-lane signals can be serviced during a claim wait. */
    final class Signal implements Runnable {
        private final Object ticket;

        private Signal(Object ticket) {
            this.ticket = ticket;
        }

        @Override
        public void run() {
            makeNext(ticket);
        }
    }

    /** Physical Main: drains all handed-over changes for {@code ticket} before Main modifies it. */
    public void settle(Object ticket) {
        if (ticket.equals(running)) return;
        while (waiting.containsKey(ticket)) makeNext(ticket);
    }

    private void makeNext(Object ticket) {
        Runnable[] next = new Runnable[1];
        waiting.computeIfPresent(ticket, (key, changes) -> {
            next[0] = changes.poll();
            return changes.isEmpty() ? null : changes;
        });
        if (next[0] == null) return;
        Object outer = running;
        running = ticket;
        try {
            next[0].run();
        } finally {
            running = outer;
        }
    }

    /** What a removal has to match. */
    public record Key(Object type, long chunk, int level) {}
}
