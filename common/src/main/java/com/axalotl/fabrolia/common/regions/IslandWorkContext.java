package com.axalotl.fabrolia.common.regions;

/**
 * The state an island coordinator takes to another carrier. Ordinary entity RNGs are
 * untouched. Until suspension even the level's opt-in entropy uses the original
 * carrier stream. Transport operations already have their FIFO positions; their held
 * notifications stay open. Chunk caches, worker steps and world-access authority never move.
 *
 * <p>Access is exclusive under the island claim. A retained continuation publishes the
 * detached frame after physical step exit; only its resumer (or its quiescent failure
 * cleanup) may access the frame next. The claim outlives {@link #finish}.
 */
final class IslandWorkContext {
    private Object suspendedStripes;
    private ConnectionOutbox.WorkerScope outbox;
    private boolean active;
    private RegionWorkerThread carrier;
    // Unlike the entropy streams, physical outbox scopes never move between workers.
    private ConnectionOutbox.WorkerScope hostOutbox;

    void enter(RegionWorkerThread worker) {
        requireCarrier(worker);
        if (active) throw new IllegalStateException("island context already active");
        if (outbox == null) outbox = new ConnectionOutbox.WorkerScope();
        outbox.open();
        active = true;
        attach(worker);
    }

    void resume(RegionWorkerThread worker) {
        requireCarrier(worker);
        if (!active || carrier != null) throw new IllegalStateException("island context not suspended");
        worker.randomStripes = suspendedStripes;
        suspendedStripes = null;
        attach(worker);
        worker.unitResumes++;
    }

    private void attach(RegionWorkerThread worker) {
        hostOutbox = worker.outbound;
        worker.outbound = outbox;
        carrier = worker;
    }

    void detach(RegionWorkerThread worker) {
        requireCarrier(worker);
        if (carrier != worker) throw new IllegalStateException("island context not held by this carrier");
        suspendedStripes = worker.randomStripes;
        worker.randomStripes = null;
        releaseCarrier(worker);
    }

    private void releaseCarrier(RegionWorkerThread worker) {
        worker.outbound = hostOutbox;
        hostOutbox = null;
        carrier = null;
    }

    void finish(RegionWorkerThread worker) {
        requireCarrier(worker);
        if (carrier != worker) throw new IllegalStateException("no active island on finishing carrier");
        releaseCarrier(worker);
        active = false;
        outbox.close();
    }

    /** Detached abort is legal only after carrier exit, not merely after a failed dependency. */
    void finishAfter(RegionWorkerThread worker, Throwable failure) {
        if (!active) return; // finish may already have restored the carrier and failed posting a send
        if (worker != null) {
            requireCarrier(worker);
            if (carrier != worker) throw new IllegalStateException("no active island on failing carrier");
            releaseCarrier(worker);
        } else if (carrier != null) {
            throw new IllegalStateException("cannot abort an attached island context");
        }
        suspendedStripes = null;
        active = false;
        outbox.closeAfter(failure);
    }

    private static void requireCarrier(RegionWorkerThread worker) {
        if (Thread.currentThread() != worker) throw new IllegalStateException("not the island carrier");
    }
}
