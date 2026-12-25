package com.axalotl.fabrolia.common.save;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Durability scope for {@link AsyncSaveWriter} submits.
 * Default awaits immediately; {@link #runDeferred} returns after snapshotting (flushed by
 * {@link AsyncSaveWriter#awaitAll}); {@link Batch} defers the await until the owner claim drops.
 */
public final class SaveDurability {

    private static final ThreadLocal<int[]> DEFERRED = ThreadLocal.withInitial(() -> new int[1]);
    private static final ThreadLocal<Batch> BATCH = new ThreadLocal<>();

    private SaveDurability() {}

    public static void runDeferred(Runnable body) {
        int[] depth = DEFERRED.get();
        depth[0]++;
        try {
            body.run();
        } finally {
            depth[0]--;
        }
    }

    public static boolean callDeferred(BooleanSupplier body) {
        int[] depth = DEFERRED.get();
        depth[0]++;
        try {
            return body.getAsBoolean();
        } finally {
            depth[0]--;
        }
    }

    public static boolean deferred() {
        return DEFERRED.get()[0] > 0;
    }

    public static void afterSubmit(AsyncSaveWriter writer, AsyncSaveWriter.Ticket ticket) {
        Batch batch = BATCH.get();
        if (batch != null) {
            batch.add(writer, ticket);
        } else if (!deferred()) {
            writer.await(ticket);
        }
    }

    /**
     * Opens a batch for one {@code PlayerList.save}. Leaving players stay durable even inside
     * a deferred saveAll because {@code PlayerList.remove} discards vehicle and pearls right after.
     */
    public static Batch openBatch(boolean leaving) {
        Batch batch = new Batch(BATCH.get(), deferred() && !leaving);
        BATCH.set(batch);
        return batch;
    }

    public static final class Batch implements AutoCloseable {
        private final Batch previous;
        private final boolean deferred;
        private final List<AsyncSaveWriter> writers = new ArrayList<>(3);
        private final List<AsyncSaveWriter.Ticket> tickets = new ArrayList<>(3);
        private boolean closed;

        private Batch(Batch previous, boolean deferred) {
            this.previous = previous;
            this.deferred = deferred;
        }

        private void add(AsyncSaveWriter writer, AsyncSaveWriter.Ticket ticket) {
            writers.add(writer);
            tickets.add(ticket);
        }

        /** Detaches the batch from the thread; does not wait. */
        @Override
        public void close() {
            if (closed) return;
            closed = true;
            if (BATCH.get() == this) {
                if (previous == null) BATCH.remove();
                else BATCH.set(previous);
            }
        }

        /** Vanilla durability for a save outside a deferred scope. */
        public void awaitDurable() {
            if (deferred) return;
            RuntimeException first = null;
            for (int i = 0; i < tickets.size(); i++) {
                try {
                    writers.get(i).await(tickets.get(i));
                } catch (RuntimeException failure) {
                    if (first == null) first = failure;
                    else if (failure != first) first.addSuppressed(failure);
                }
            }
            if (first != null) throw first;
        }
    }
}
