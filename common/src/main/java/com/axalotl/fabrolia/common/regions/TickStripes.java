package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.ints.IntArrays;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongUnaryOperator;

/**
 * Region-cell-striped structural lock for one scheduled-tick lane ({@code LevelTicks}),
 * folded to 32x32 stripes.
 *
 * <p>Global lock order: visibility lock -> lane stripes in creation order (block before fluid),
 * ascending stripe index -> slice state -> container monitors. Out-of-order non-reentrant
 * acquisitions throw.
 */
public final class TickStripes {
    public static final int SIZE = 1024;

    private static final AtomicLong ORDER = new AtomicLong();
    private static final ThreadLocal<Holds> HOLDS = ThreadLocal.withInitial(Holds::new);

    private final long order = ORDER.incrementAndGet();
    private final ReentrantLock[] locks = new ReentrantLock[SIZE];

    public TickStripes() {
        for (int i = 0; i < SIZE; i++) locks[i] = new ReentrantLock();
    }

    public static int index(long chunkPos) {
        long cell = IslandScheduledTicks.scheduledTickCell(chunkPos);
        return ((int) cell & 31) | (((int) (cell >> 32) & 31) << 5);
    }

    public void lock(long chunkPos) {
        acquire(index(chunkPos));
    }

    public void unlock(long chunkPos) {
        release(index(chunkPos));
    }

    public boolean isHeldByCurrentThread(long chunkPos) {
        return locks[index(chunkPos)].isHeldByCurrentThread();
    }

    public void requireHeld(long chunkPos) {
        if (!isHeldByCurrentThread(chunkPos)) {
            throw new IllegalStateException("scheduled-tick stripe " + index(chunkPos)
                    + " of chunk " + (int) chunkPos + "," + (int) (chunkPos >> 32)
                    + " is not held by " + Thread.currentThread().getName());
        }
    }

    /**
     * Locks distinct stripes of {@code count} chunk positions in ascending order; release with {@link #unlock(int[])}.
     */
    public int[] lockSorted(int count, LongUnaryOperator chunkPosAt) {
        int[] stripes = new int[count];
        for (int i = 0; i < count; i++) stripes[i] = index(chunkPosAt.applyAsLong(i));
        IntArrays.quickSort(stripes);
        int distinct = 0;
        for (int i = 0; i < count; i++) {
            if (distinct == 0 || stripes[distinct - 1] != stripes[i]) stripes[distinct++] = stripes[i];
        }
        if (distinct != count) stripes = Arrays.copyOf(stripes, distinct);
        int locked = 0;
        try {
            for (; locked < stripes.length; locked++) acquire(stripes[locked]);
        } catch (Throwable thrown) {
            for (int i = locked - 1; i >= 0; i--) release(stripes[i]);
            throw thrown;
        }
        return stripes;
    }

    public void unlock(int[] stripes) {
        for (int i = stripes.length - 1; i >= 0; i--) release(stripes[i]);
    }

    /** Locks every stripe for whole-lane operations (clear, copy, failure restore). */
    public int[] lockAll() {
        int[] stripes = new int[SIZE];
        for (int i = 0; i < SIZE; i++) stripes[i] = i;
        int locked = 0;
        try {
            for (; locked < SIZE; locked++) acquire(locked);
        } catch (Throwable thrown) {
            for (int i = locked - 1; i >= 0; i--) release(i);
            throw thrown;
        }
        return stripes;
    }

    public boolean anyHeldByCurrentThread() {
        for (ReentrantLock lock : locks) {
            if (lock.isHeldByCurrentThread()) return true;
        }
        return false;
    }

    public boolean allHeldByCurrentThread() {
        for (ReentrantLock lock : locks) {
            if (!lock.isHeldByCurrentThread()) return false;
        }
        return true;
    }

    private void acquire(int stripe) {
        ReentrantLock lock = locks[stripe];
        if (lock.isHeldByCurrentThread()) {
            lock.lock();
            return;
        }
        Holds holds = HOLDS.get();
        holds.checkAfterTop(this, stripe);
        lock.lock();
        holds.push(this, stripe);
    }

    private void release(int stripe) {
        ReentrantLock lock = locks[stripe];
        boolean last = lock.getHoldCount() == 1;
        lock.unlock();
        if (last) HOLDS.get().remove(this, stripe);
    }

    /** Per-thread held stripes in ascending acquisition order. */
    private static final class Holds {
        private TickStripes[] owners = new TickStripes[8];
        private int[] stripes = new int[8];
        private int size;

        void checkAfterTop(TickStripes owner, int stripe) {
            if (size == 0) return;
            TickStripes topOwner = owners[size - 1];
            int top = stripes[size - 1];
            if (topOwner.order < owner.order || (topOwner == owner && top < stripe)) return;
            throw new IllegalStateException("scheduled-tick stripe order violated on "
                    + Thread.currentThread().getName() + ": lane " + owner.order + " stripe " + stripe
                    + " requested while holding lane " + topOwner.order + " stripe " + top);
        }

        void push(TickStripes owner, int stripe) {
            if (size == owners.length) {
                owners = Arrays.copyOf(owners, size * 2);
                stripes = Arrays.copyOf(stripes, size * 2);
            }
            owners[size] = owner;
            stripes[size] = stripe;
            size++;
        }

        void remove(TickStripes owner, int stripe) {
            for (int i = size - 1; i >= 0; i--) {
                if (owners[i] == owner && stripes[i] == stripe) {
                    System.arraycopy(owners, i + 1, owners, i, size - 1 - i);
                    System.arraycopy(this.stripes, i + 1, this.stripes, i, size - 1 - i);
                    owners[--size] = null;
                    return;
                }
            }
            throw new IllegalStateException("scheduled-tick stripe " + stripe
                    + " released but not recorded as held");
        }
    }
}
