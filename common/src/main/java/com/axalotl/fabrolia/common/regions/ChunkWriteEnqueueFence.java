package com.axalotl.fabrolia.common.regions;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Per-{@code LevelChunk} publication fence between chunk writes and full-chunk packet enqueues.
 *
 * <p>Prevents a writer from mutating a chunk after Main's generation check and sending a newer block
 * correction ahead of Main's stale full-chunk packet. Writers briefly lock the fair gate, bump
 * {@link #generation}, and unlock before running any world body (never holding two chunk fences or
 * calling back into world code). Main never blocks: it uses timed-zero {@code tryLock} (which
 * respects queued writers, unlike untimed {@code tryLock()}), verifies the generation, and releases
 * right after its non-blocking event-loop offer.
 */
public final class ChunkWriteEnqueueFence {

    private final ReentrantLock gate = new ReentrantLock(true);
    private volatile long generation;

    /** Generation of the newest sealed packet; owner-only. */
    private long sealedGeneration = -1L;

    /** Gate-owned invariant; only Main holds the lock across reserve/release. */
    private boolean enqueueReservation;

    public long generation() {
        return generation;
    }

    /**
     * Linearizes the start of one write before the caller mutates the chunk. A throwing mutation
     * deliberately leaves the bumped generation invalidated.
     */
    public void markWriteStart() {
        gate.lock();
        try {
            if (enqueueReservation) {
                throw new IllegalStateException(
                        "chunk write re-entered a full-chunk enqueue reservation");
            }
            if (generation == Long.MAX_VALUE) {
                throw new IllegalStateException("chunk write generation exhausted");
            }
            generation++;
        } finally {
            gate.unlock();
        }
    }

    /** One generation bump for callers that do not wrap a larger mutation. */
    public void bump() {
        markWriteStart();
    }

    /** Generation to stamp on the packet the owner builds next. */
    public long sealGeneration() {
        long sealed = generation;
        sealedGeneration = sealed;
        return sealed;
    }

    /**
     * Marks the sealed packet out of date when an owner announces a viewer change without marking
     * the chunk unsaved (e.g. a spawner changing mob). Enters the gate at most once per seal.
     */
    public void announceChange() {
        if (generation == sealedGeneration) {
            markWriteStart();
        }
    }

    /** Non-blocking Main reservation; timed-zero lock preserves fair FIFO for queued writers. */
    public boolean tryReserveEnqueue(long expectedGeneration) {
        if (generation != expectedGeneration) {
            return false;
        }
        final boolean acquired;
        try {
            acquired = gate.tryLock(0L, TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (!acquired) {
            return false;
        }
        if (enqueueReservation || generation != expectedGeneration) {
            gate.unlock();
            return false;
        }
        enqueueReservation = true;
        return true;
    }

    /** Releases the exact successful enqueue reservation. */
    public void releaseEnqueue(long expectedGeneration) {
        if (!gate.isHeldByCurrentThread() || !enqueueReservation
                || generation != expectedGeneration) {
            throw new IllegalStateException(
                    "full-chunk enqueue fence released without exact generation ownership");
        }
        enqueueReservation = false;
        gate.unlock();
    }
}
