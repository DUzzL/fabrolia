package com.axalotl.fabrolia.common.compat;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Lets one thread at a time run code of another mod that keeps its working data once for the whole
 * server, such as the variables of a script. In vanilla only the server thread runs it.
 * {@link ModSharedState#turn} puts the calls around that code.
 *
 * <p>A monitor would not do, because such code can wait: an island for Main when it reaches beyond the
 * island, and Main for an island. A thread gives its turn away for as long as it waits ({@link #pause},
 * {@link #giveWay}), so the code of others can run in between, but never at the same time. Main keeps
 * loading chunks while it waits for its turn: the thread whose turn it is may need one.
 *
 * <p>A thread that does not get its turn within {@link #LONGEST_WAIT_NANOS} goes on without it, as it
 * would without this class. That ends any circle through a lock this class does not know.
 */
public final class SharedTurn {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia");
    static final long LONGEST_WAIT_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long SLICE_NANOS = 100_000L;

    /** One turn for all such code: with one lock two threads can never wait for each other's. */
    private static final SharedTurn SERVER = new SharedTurn(LONGEST_WAIT_NANOS);

    private final Turn turn = new Turn();
    private final long longestWaitNanos;
    private final AtomicBoolean reported = new AtomicBoolean();

    SharedTurn(long longestWaitNanos) {
        this.longestWaitNanos = longestWaitNanos;
    }

    /** Waits for this thread's turn. Every {@code begin} needs its {@link #end}; they may be nested. */
    public static void begin() {
        SERVER.take(1);
    }

    public static void end() {
        SERVER.leave();
    }

    /** Before this thread waits for Main: gives its turn away. The result is for {@link #resume}. */
    public static int pause() {
        return SERVER.leaveAll();
    }

    /** After the wait: takes the turn back in which {@link #pause} was called. */
    public static void resume(int depth) {
        SERVER.take(depth);
    }

    /** Main, each time round a wait for an island: lets those who wait for their turn go first. */
    public static void giveWay() {
        SERVER.letOthersGo();
    }

    void take(int depth) {
        if (depth == 0 || !await()) return;
        for (int held = 1; held < depth; held++) turn.lock();
    }

    void leave() {
        // Not held after a wait that took too long.
        if (turn.isHeldByCurrentThread()) turn.unlock();
    }

    int leaveAll() {
        int depth = turn.getHoldCount();
        for (int held = 0; held < depth; held++) turn.unlock();
        return depth;
    }

    void letOthersGo() {
        if (turn.hasQueuedThreads() && turn.isHeldByCurrentThread()) take(leaveAll());
    }

    boolean heldByCurrentThread() {
        return turn.isHeldByCurrentThread();
    }

    private boolean await() {
        try {
            // Unlike tryLock() without a time, this does not overtake a waiting thread.
            if (turn.tryLock(0L, TimeUnit.NANOSECONDS)) return true;
            boolean main = RegionalPlayerEntityTicksV2.isPhysicalServerThread(ParallelProcessor.getServer());
            long deadline = System.nanoTime() + longestWaitNanos;
            for (long left = longestWaitNanos; left > 0L; left = deadline - System.nanoTime()) {
                if (turn.tryLock(main ? Math.min(left, SLICE_NANOS) : left, TimeUnit.NANOSECONDS)) return true;
                if (main) IslandCommands.drainMainChunkServices();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (reported.compareAndSet(false, true)) {
            Thread owner = turn.owner();
            LOGGER.warn("[async-islands] Shared code of another mod on {} did not get its turn from {} in time"
                    + " and runs beside it (logged once)", Thread.currentThread().getName(),
                    owner == null ? "another thread" : owner.getName());
        }
        return false;
    }

    /** Fair: a thread that gives way takes its turn back after those who waited. */
    private static final class Turn extends ReentrantLock {
        Turn() {
            super(true);
        }

        Thread owner() {
            return getOwner();
        }
    }
}
