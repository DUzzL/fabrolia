package com.axalotl.fabrolia.common.regions;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Landings of one player's ender pearls that islands left to Main. In vanilla the owner moves inside the pearl's
 * tick, so whoever leaves after that is saved at the new place. Here a logout could come between the hit and the
 * landing: the pearl was used up and its owner stayed. The logout runs what is open first, and so do a client's
 * return to the configuration phase and every other removal of the player.
 */
public final class PearlLandings {
    private final Queue<Landing> open = new ConcurrentLinkedQueue<>();

    /** The island worker of the pearl. The returned task goes to Main's queue; it does nothing after a logout ran it. */
    public Runnable handOver(Runnable body) {
        Landing landing = new Landing(body);
        open.add(landing);
        return landing;
    }

    /** Physical Main, before the owner leaves. Where every island waits, nobody adds a landing meanwhile. */
    public void settle() {
        for (Landing landing; (landing = open.peek()) != null; ) landing.run();
    }

    private final class Landing implements Runnable {
        private final Runnable body;
        private final AtomicBoolean ran = new AtomicBoolean();

        private Landing(Runnable body) {
            this.body = body;
        }

        @Override
        public void run() {
            if (!ran.compareAndSet(false, true)) return;
            open.remove(this);
            body.run();
        }
    }
}
