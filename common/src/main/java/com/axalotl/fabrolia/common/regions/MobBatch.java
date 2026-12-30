package com.axalotl.fabrolia.common.regions;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * A drain owns one slice at a time. At a gate it hands the unused tail to a spare, never to the
 * region queue: every region worker may itself be stopped. Only the coordinator releases stacks.
 * The fixed wave bounds the number of suspended stacks, independently of carrier availability.
 */
final class MobBatch {
    static final int WAVE = 512;

    interface Turns {
        default MobContacts contacts() { return null; }
        void run(int index, Consumer<String> gate);
        /** False if later contacts have to wait until the effects of this turn are applied. */
        default boolean settled(int index) { return true; }
        void apply(int index, String reason);
    }

    private final Turns turns;
    private final MobContacts contacts;
    private final Executor spares;
    private final int size;
    private final Drain[] stopped;
    private final CompletableFuture<Void> quiet = new CompletableFuture<>();
    private int next;
    private int running;
    private boolean sealed;
    private volatile Throwable failure;

    MobBatch(Turns turns, Executor spares, int size) {
        this.turns = turns;
        this.contacts = turns.contacts();
        this.spares = spares;
        this.size = size;
        this.stopped = new Drain[size];
    }

    /** A late region signal is harmless: it cannot reopen a cut which the owner has joined. */
    void help() {
        Drain drain = new Drain(0, 0);
        synchronized (this) {
            if (sealed && running == 0 || next == size) return;
            running++;
        }
        drain.run();
    }

    /** The owner stays out of vanilla frames so even its first gate can wait for an earlier stack. */
    void finish(Throwable dispatchFailure) {
        if (dispatchFailure != null) fail(dispatchFailure);
        synchronized (this) {
            if (failure == null && next < size) {
                running++;
                try {
                    spares.execute(new Drain(0, 0));
                } catch (Throwable thrown) {
                    running--;
                    fail(thrown);
                }
            }
            sealed = true;
            if (running == 0) quiet.complete(null);
        }
        quiet.join();
        // Groups can run out of rank order, but effects and stopped stacks must not.
        for (int i = 0; i < size; i++) {
            Drain drain = stopped[i];
            if (failure == null) {
                try {
                    turns.apply(i, drain == null ? null : drain.reason);
                } catch (Throwable thrown) {
                    fail(thrown);
                }
            }
            if (drain != null) {
                // On failure unwind every entered frame and its leases, without entering any more game code.
                drain.resume.complete(null);
                drain.exited.join();
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    private synchronized void fail(Throwable thrown) {
        failure = FailStops.mergeFailureCapped(failure, thrown);
    }

    private final class Drain implements Runnable, Consumer<String> {
        private int index, end, rank;
        private String reason;
        private CompletableFuture<Void> resume, exited;

        Drain(int index, int end) {
            this.index = index;
            this.end = end;
        }

        @Override public void run() {
            try {
                while (failure == null) {
                    if (index == end) {
                        synchronized (MobBatch.this) {
                            if (next == size) return;
                            if (contacts == null) {
                                index = next;
                                end = next = Math.min(size, next + 8);
                            } else {
                                index = contacts.claim(next, size);
                                if (index < 0) return;
                                end = contacts.sliceEnd(index);
                                if (index == next) next = contacts.unclaimed(end, size);
                            }
                        }
                    }
                    rank = contacts == null ? index : contacts.rank(index);
                    if (contacts != null && contacts.blocked(index)) {
                        contacts.holdFollowers(index);
                    } else {
                        turns.run(rank, this);
                        if (resume != null) return;
                        if (contacts != null && !turns.settled(rank)) {
                            contacts.holdFollowers(index);
                        } else if (contacts != null && contacts.split(index)) {
                            synchronized (MobBatch.this) {
                                contacts.completed(rank);
                            }
                        }
                    }
                    index++;
                }
            } catch (Throwable thrown) {
                fail(thrown);
            } finally {
                if (resume != null) {
                    exited.complete(null);
                } else {
                    synchronized (MobBatch.this) {
                        if (--running == 0 && sealed) quiet.complete(null);
                    }
                }
            }
        }

        @Override public void accept(String reason) {
            // A finally block during failure unwind cannot open a second handoff on this stack.
            if (resume != null) {
                if (failure != null) FailStops.<RuntimeException>rethrow(failure);
                return;
            }
            this.reason = reason;
            exited = new CompletableFuture<>();
            resume = new CompletableFuture<>();
            synchronized (MobBatch.this) {
                stopped[rank] = this;
                boolean replaced = false;
                try {
                    if (contacts != null) contacts.holdFollowers(index);
                    if (failure == null && (index + 1 < end || next < size)) {
                        spares.execute(new Drain(index + 1, end));
                        replaced = true;
                    }
                } catch (Throwable thrown) {
                    fail(thrown);
                } finally {
                    if (!replaced && --running == 0 && sealed) quiet.complete(null);
                }
            }
            resume.join();
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }
    }
}
