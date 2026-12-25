package com.axalotl.fabrolia.common.regions;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Striped reader-drain gate for tracker-topology transitions (avoids a shared reader RMW word).
 * Writers flip {@link #phase} from even (open) to odd (closed) and wait until all cache-line-spaced
 * reader stripes reach zero. Read admission is reentrant per thread.
 * Without reentrancy a nested routing call after writer intent would wait for a writer that waits for its reader.
 */
final class TrackingTopologyAdmissionGate {

    private static final int STRIPE_COUNT = 256;
    private static final int STRIPE_MASK = STRIPE_COUNT - 1;
    /** 16 ints = one 64-byte cache line. */
    private static final int STRIPE_STRIDE = 16;

    /** Even = open for readers; odd = writer intent/ownership. */
    private final AtomicLong phase = new AtomicLong();
    private final AtomicIntegerArray readers = new AtomicIntegerArray(STRIPE_COUNT * STRIPE_STRIDE);
    private final AtomicInteger nextStripe = new AtomicInteger();
    private final ThreadLocal<ReadHold> readHold = ThreadLocal.withInitial(
            () -> new ReadHold(nextStripe.getAndIncrement() & STRIPE_MASK));

    private final ReentrantLock writerSerial = new ReentrantLock(true);
    private final ConcurrentLinkedQueue<Thread> parkedReaders = new ConcurrentLinkedQueue<>();

    private volatile Thread drainingWriter;
    private volatile Thread writerOwner;
    private int writerDepth;

    void readLock() {
        ReadHold hold = readHold.get();
        if (hold.depth != 0) {
            if (hold.depth == Integer.MAX_VALUE) {
                throw new IllegalStateException("tracking-topology read hold count overflow");
            }
            hold.depth++;
            return;
        }
        if (writerOwner == Thread.currentThread()) {
            throw new IllegalStateException("tracking-topology writer attempted a nested read admission");
        }

        int stripeOffset = hold.stripe * STRIPE_STRIDE;
        for (;;) {
            long observedPhase = phase.get();
            if ((observedPhase & 1L) != 0L) {
                awaitReaderPhase();
                continue;
            }
            int active = readers.incrementAndGet(stripeOffset);
            if (active <= 0) {
                readers.decrementAndGet(stripeOffset);
                throw new IllegalStateException("tracking-topology reader stripe overflow");
            }
            // Linearization check: a full close/open cycle advances phase by 2.
            if (phase.get() == observedPhase) {
                hold.depth = 1;
                return;
            }
            releaseStripe(stripeOffset);
        }
    }

    void readUnlock() {
        ReadHold hold = readHold.get();
        if (hold.depth == 0) throw new IllegalStateException("tracking-topology read unlock without ownership");
        if (hold.depth > 1) {
            hold.depth--;
            return;
        }
        hold.depth = 0;
        releaseStripe(hold.stripe * STRIPE_STRIDE);
    }

    int getReadHoldCount() {
        return readHold.get().depth;
    }

    void writeLock() {
        Thread current = Thread.currentThread();
        if (writerOwner == current) {
            if (writerDepth == Integer.MAX_VALUE) {
                throw new IllegalStateException("tracking-topology write hold count overflow");
            }
            writerDepth++;
            return;
        }
        if (getReadHoldCount() != 0) {
            throw new IllegalStateException("tracking-topology read-to-write upgrade attempted");
        }

        writerSerial.lock();
        long openPhase = phase.get();
        if ((openPhase & 1L) != 0L || writerOwner != null) {
            writerSerial.unlock();
            throw new IllegalStateException("tracking-topology writer serialization lost its open phase");
        }
        // Close admission before scanning stripes so late readers back out.
        phase.set(openPhase + 1L);
        drainingWriter = current;
        boolean interrupted = false;
        while (!allReaderStripesEmpty()) {
            if (Thread.interrupted()) interrupted = true;
            LockSupport.park(this);
        }
        if (interrupted) current.interrupt();
        writerOwner = current;
        writerDepth = 1;
    }

    void writeUnlock() {
        Thread current = Thread.currentThread();
        if (writerOwner != current || writerDepth == 0) {
            throw new IllegalStateException("tracking-topology write unlock without ownership");
        }
        if (writerDepth > 1) {
            writerDepth--;
            return;
        }

        long closedPhase = phase.get();
        if ((closedPhase & 1L) == 0L) {
            throw new IllegalStateException("tracking-topology writer lost its closed phase");
        }
        writerDepth = 0;
        writerOwner = null;
        drainingWriter = null;
        phase.set(closedPhase + 1L);

        // Readers remove their own queue entries after observing an even phase.
        for (Thread reader : parkedReaders) LockSupport.unpark(reader);
        writerSerial.unlock();
    }

    boolean writerIntentPublished() {
        return (phase.get() & 1L) != 0L;
    }

    private void awaitReaderPhase() {
        Thread current = Thread.currentThread();
        parkedReaders.add(current);
        boolean interrupted = false;
        while ((phase.get() & 1L) != 0L) {
            if (Thread.interrupted()) interrupted = true;
            LockSupport.park(this);
        }
        parkedReaders.remove(current);
        if (interrupted) current.interrupt();
    }

    private void releaseStripe(int stripeOffset) {
        int remaining = readers.decrementAndGet(stripeOffset);
        if (remaining < 0) {
            readers.incrementAndGet(stripeOffset);
            throw new IllegalStateException("tracking-topology reader stripe underflow");
        }
        Thread writer = drainingWriter;
        if (writer != null) LockSupport.unpark(writer);
    }

    private boolean allReaderStripesEmpty() {
        for (int stripe = 0; stripe < STRIPE_COUNT; stripe++) {
            if (readers.get(stripe * STRIPE_STRIDE) != 0) return false;
        }
        return true;
    }

    private static final class ReadHold {
        private final int stripe;
        private int depth;

        private ReadHold(int stripe) {
            this.stripe = stripe;
        }
    }
}
