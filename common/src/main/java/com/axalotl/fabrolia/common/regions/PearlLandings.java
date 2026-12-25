package com.axalotl.fabrolia.common.regions;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/** Pending ender-pearl landings deferred to Main so logout/removal settles them before saving. */
public final class PearlLandings {
    private final Queue<Landing> open = new ConcurrentLinkedQueue<>();

    public Runnable handOver(Runnable body) {
        Landing landing = new Landing(body);
        open.add(landing);
        return landing;
    }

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
