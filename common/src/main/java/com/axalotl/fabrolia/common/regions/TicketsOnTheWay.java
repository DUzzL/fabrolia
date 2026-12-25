package com.axalotl.fabrolia.common.regions;

import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Changes of one level's chunk tickets that islands left to Main. The changes of one ticket keep their order: the
 * ticket that a chunk loader had just renewed on its island came after the removal when a player broke the block, and
 * then nobody removed it. Before Main changes a ticket itself, it makes the changes that still wait for that ticket.
 */
public final class TicketsOnTheWay {

    private final ConcurrentHashMap<Object, ArrayDeque<Runnable>> waiting = new ConcurrentHashMap<>();
    /** Main-confined: the ticket whose handed-over change Main makes now, or null. */
    private Object running;

    /**
     * An island leaves a change to Main.
     *
     * @return the task for Main's queue. It makes the oldest change that still waits for this ticket, if any: a
     * command block's drain takes tasks from the middle of the queue.
     */
    public Runnable handOver(Object ticket, Runnable change) {
        waiting.compute(ticket, (key, changes) -> {
            if (changes == null) changes = new ArrayDeque<>(2);
            changes.add(change);
            return changes;
        });
        return () -> makeNext(ticket);
    }

    /** Physical Main, before it changes {@code ticket}. A change from an island is itself the oldest one. */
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
