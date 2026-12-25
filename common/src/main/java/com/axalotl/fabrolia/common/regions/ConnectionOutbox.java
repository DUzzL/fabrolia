package com.axalotl.fabrolia.common.regions;

import io.netty.channel.ChannelFutureListener;
import io.netty.util.concurrent.AbstractEventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import net.minecraft.network.protocol.Packet;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

/**
 * Per-connection ordered off-loop transport FIFO in front of its Netty event loop.
 *
 * <p>Every off-loop send, flush, and ordered task is appended to one FIFO and drained on the loop
 * thread in append order, avoiding per-packet eventfd wakeups. A region worker step may hold its
 * listener-free sends/flushes (still appended immediately to fix FIFO order) and schedule one drain
 * when the step ends; any non-holdable operation publishes them immediately. {@code state} coalesces
 * drain posts via a Dekker pair with {@link #drain()}.
 */
public final class ConnectionOutbox {

    /** Netty's own task logger so throwing operations behave like failed loop tasks. */
    private static final InternalLogger TASK_LOGGER =
            InternalLoggerFactory.getInstance(AbstractEventExecutor.class);

    private static final int IDLE = 0;
    /** Drain posted without a wakeup (only {@code flush=false} sends, like VMP's lazy execute). */
    private static final int LAZY = 1;
    /** Drain posted with a wakeup. */
    private static final int EAGER = 2;

    /** Segment size covering a busy step's packets to one player. */
    private static final int OPERATION_CHUNK = 256;
    /** Largest capacity Netty's MPSC queue accepts. */
    private static final int OPERATION_CAPACITY = 1 << 30;

    private static final VarHandle STATE;

    static {
        try {
            STATE = MethodHandles.lookup().findVarHandle(ConnectionOutbox.class, "state", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Netty MPSC queue: entries are Runnables or bare listener-free flushing packets. */
    private final Queue<Object> operations =
            PlatformDependent.newMpscQueue(OPERATION_CHUNK, OPERATION_CAPACITY);
    private final Runnable drain = this::drain;
    private final PacketSender packetSender;
    private volatile int state;
    /** Step token of the last worker step that registered this outbox; see {@link WorkerScope}. */
    private Object heldBy;

    @FunctionalInterface
    public interface PacketSender {
        void send(Packet<?> packet, ChannelFutureListener listener, boolean flush);
    }

    public ConnectionOutbox() {
        this(null);
    }

    /** Binds a connection's loop-thread send method once instead of capturing per packet. */
    public ConnectionOutbox(PacketSender packetSender) {
        this.packetSender = packetSender;
    }

    public void offerSend(Executor loop, Packet<?> packet, ChannelFutureListener listener, boolean flush) {
        // Store bare sends directly; keep Runnable packets distinct and null-packet failures on the loop.
        if (listener == null && flush && packet != null && !(packet instanceof Runnable)) {
            offerOperation(loop, packet, true, true);
        } else {
            offer(loop, () -> packetSender.send(packet, listener, flush), flush, listener == null);
        }
    }

    /**
     * Appends an off-loop transport operation. {@code wake=false} uses lazy execution; {@code holdable}
     * defers drain scheduling to the end of a worker step. A rejected post propagates with the
     * operation left appended.
     */
    public void offer(Executor loop, Runnable operation, boolean wake, boolean holdable) {
        offerOperation(loop, operation, wake, holdable);
    }

    private void offerOperation(Executor loop, Object operation, boolean wake, boolean holdable) {
        append(operation);
        WorkerScope scope = holdable ? WorkerScope.current() : null;
        if (scope != null) {
            scope.hold(this, loop, wake);
        } else {
            schedule(loop, wake);
        }
    }

    /**
     * Posts a confirmed wakeup directly instead of coalescing on {@code state}, so an accepted
     * external task holding a scheduler permit never relies on another thread's unconfirmed post.
     */
    public void execute(Executor loop, Runnable task) {
        append(task);
        loop.execute(drain);
    }

    private void append(Object operation) {
        if (!operations.offer(operation)) {
            throw new RejectedExecutionException(
                    "connection outbox is full (" + OPERATION_CAPACITY + " operations)");
        }
    }

    /**
     * Queues a lazy drain directly (bypassing {@code state}) right before an out-of-band Channel
     * operation (close, tick flush) so all prior FIFO operations run first; the direct operation
     * wakes the loop (or skips wakeup if a mod redirects the flush away). Protocol switches must
     * use {@link #offerChannelOperation} instead because later packets cannot safely overtake them.
     */
    public void publishBeforeDirect(Executor loop) {
        if (operations.isEmpty()) return;
        if (loop instanceof AbstractEventExecutor lazyLoop) {
            lazyLoop.lazyExecute(drain);
        } else {
            loop.execute(drain);
        }
    }

    /**
     * Appends an off-loop Channel operation (e.g. protocol switch) in strict FIFO position among
     * packets, published immediately with a wakeup, completing {@code promise} from its future.
     */
    public void offerChannelOperation(Executor loop,
                                      Supplier<? extends Future<Void>> operation,
                                      Promise<Void> promise) {
        offer(loop, () -> {
            Future<Void> done;
            try {
                done = operation.get();
            } catch (Throwable failure) {
                promise.tryFailure(failure);
                FailStops.<RuntimeException>rethrow(failure);
                return;
            }
            done.addListener((Future<Void> f) -> {
                if (f.isSuccess()) {
                    promise.trySuccess(null);
                } else if (f.isCancelled()) {
                    promise.cancel(false);
                } else {
                    promise.tryFailure(f.cause());
                }
            });
        }, true, false);
    }

    private void schedule(Executor loop, boolean wake) {
        while (true) {
            int observed = state;
            if (observed == EAGER || (observed == LAZY && !wake)) return;
            int next = wake ? EAGER : LAZY;
            if (!STATE.compareAndSet(this, observed, next)) continue;
            boolean posted = false;
            try {
                // LAZY -> EAGER posts a second, waking drain: the lazy one may not be
                // queued yet (its scheduler can still be between CAS and post).
                if (wake || !(loop instanceof AbstractEventExecutor lazyLoop)) {
                    loop.execute(drain);
                } else {
                    lazyLoop.lazyExecute(drain);
                }
                posted = true;
            } finally {
                // A refused post must not leave appenders waiting on a drain that never
                // comes (IDLE only costs a redundant post); the refusal itself propagates.
                if (!posted) state = IDLE;
            }
            return;
        }
    }

    private void drain() {
        boolean retired = false;
        try {
            while (true) {
                Object operation;
                while ((operation = operations.poll()) != null) {
                    try {
                        if (operation instanceof Runnable task) {
                            task.run();
                        } else {
                            packetSender.send((Packet<?>) operation, null, true);
                        }
                    } catch (Throwable failure) {
                        // Like Netty's safeExecute: a failed operation does not stop the drain.
                        // Do not call a packet's toString() where we used to log its send task.
                        Object task = operation instanceof Runnable ? operation : operation.getClass().getName();
                        TASK_LOGGER.warn("A task raised an exception. Task: {}", task, failure);
                    }
                }
                // Dekker pair with offer(): append, then read state / write IDLE, then
                // re-read the FIFO. Both sides must stay sequentially consistent
                // (volatile), never release/opaque.
                state = IDLE;
                retired = true;
                // An operation appended after the last poll whose appender still saw this
                // drain outstanding: keep draining unless a new drain was already posted.
                if (operations.isEmpty() || !STATE.compareAndSet(this, IDLE, EAGER)) return;
                retired = false;
            }
        } finally {
            // Abnormal exit (the failure log itself threw): the next appender posts again.
            if (!retired) state = IDLE;
        }
    }

    /**
     * A holding window has one writer at a time. An ordinary step owns its carrier's
     * window; a suspended island transfers its window to the next carrier.
     */
    public static final class WorkerScope {
        private final ArrayList<ConnectionOutbox> held = new ArrayList<>();
        private final ArrayList<Executor> loops = new ArrayList<>();
        /** Unique per step that held something; written into each outbox it registered. */
        private Object token = new Object();
        private boolean wake;
        private boolean open;

        static WorkerScope current() {
            return Thread.currentThread() instanceof RegionWorkerThread worker
                    && worker.outbound.open ? worker.outbound : null;
        }

        void open() {
            open = true;
        }

        /** Publishes everything this step held; a failure is rethrown after all were tried. */
        void close() {
            open = false;
            Throwable failure = publishHeld();
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }

        /** Step failed: still publish what it held (already-sent packets), after {@code primary}. */
        void closeAfter(Throwable primary) {
            open = false;
            FailStops.mergeFailureCapped(primary, publishHeld());
        }

        private void hold(ConnectionOutbox outbox, Executor loop, boolean wake) {
            this.wake |= wake;
            // Racy plain field: another worker's token only causes a duplicate entry.
            // This step's token is in the field only if this step added the outbox.
            if (outbox.heldBy == token) return;
            outbox.heldBy = token;
            held.add(outbox);
            loops.add(loop);
        }

        private Throwable publishHeld() {
            int size = held.size();
            if (size == 0) return null;
            Throwable failure = null;
            for (int i = 0; i < size; i++) {
                ConnectionOutbox outbox = held.get(i);
                // Empty: another thread's operation already carried them out.
                if (outbox.operations.isEmpty()) continue;
                try {
                    outbox.schedule(loops.get(i), wake);
                } catch (Throwable thrown) {
                    failure = FailStops.mergeFailureCapped(failure, thrown);
                }
            }
            held.clear();
            loops.clear();
            wake = false;
            token = new Object();
            return failure;
        }
    }
}
