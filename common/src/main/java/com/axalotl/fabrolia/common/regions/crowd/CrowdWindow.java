package com.axalotl.fabrolia.common.regions.crowd;

import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/**
 * Reusable execution state for one sealed plan at a time. The opening thread is the coordinator;
 * it opens, drains and closes in order. Helpers may arrive at any time with the captured opening
 * generation. Callbacks must enter safepoints above locks that another body can need.
 * Waiting is uninterruptible and preserves interrupt status.
 *
 * <p>The same gate guards predecessor completion, successor admission and the safepoint. A
 * predecessor's body happens-before its completion unlock, which happens-before the successor's
 * admission lock (or the two bodies are ordered on the same thread). Before an exclusive runs,
 * every admitted body has finished or published its suspension through the gate. The exclusive
 * publishes its effects through the gate before another exclusive, a resumption or a new node
 * can proceed. Parking and unparking are scheduling hints, not publication edges.
 *
 * <p>Invalidation closes parallel admission before publishing the escaping effect. After that
 * safepoint, entered stacks finish one at a time on their original carriers. The coordinator
 * services their synchronous effects and starts every unentered node in ascending index order.
 */
public final class CrowdWindow implements AutoCloseable {
    private static final int IDLE_SPINS = 24;
    private static final long MAX_PARK_NANOS = 100_000L;
    private static final long BLOCKED_PROBE_NANOS = 100_000L;
    private static final Request FAILED_STOP = new Request();
    private static final int[] NO_NODES = new int[0];
    private static final int MAX_READY_BUCKETS = Long.SIZE * Long.SIZE;
    private static final int LOCAL_LOOKAHEAD = 8;
    private static final int LOCAL_CELL_RADIUS = 4;
    private static final int MAX_LOCAL_BYPASSES = 3;

    private final Object gate = new Object();
    private final int gateIdentity = System.identityHashCode(gate);
    private final Participant owner = new Participant();
    private final Request coordinatorHop = new Request();
    // The linked list and parked flags are also read outside the gate to broadcast cold transitions.
    private volatile Participant participants;
    private volatile long generation;
    private volatile long progress;
    private volatile boolean contactPlanInvalidated;

    private ContactPlan plan;
    private IntConsumer body;
    private boolean closing;
    private Throwable failure;
    private int[] ready = NO_NODES;
    // Number of outstanding predecessors, or -1 once the node enters.
    private int[] pending = NO_NODES;
    private ReadyBuckets readyBuckets;
    private int priorityShift;
    private boolean preferLocal;
    private int helperLimit;
    // Each node enters the ready queue once, so its insertion and removal counts never wrap.
    private int head;
    private int tail;
    private int remaining;
    private int active;
    private int helpers;
    private int parkedCount;
    private Participant idle;
    private int waking;
    private Participant firstWaiter;
    private Participant selected;
    private Participant serialRunner;
    private int serialCursor;
    private Thread exclusiveThread;
    private boolean stopped;
    private boolean sharedStop;
    private long stoppedAt;
    private long nanosStopped;
    private int exclusiveStops;
    private int helperBodies;

    /** Opens on the caller. Capture the returned generation in every deferred helper task. */
    public long open(ContactPlan plan, IntConsumer body) {
        plan.requireSealed();
        Objects.requireNonNull(body);
        int size = plan.size();
        int capacity = size == 0 ? 0 : Math.max(size, Integer.highestOneBit(size - 1) * 2);
        int[] nextReady = ready.length < size ? new int[capacity] : ready;
        int[] nextPending = pending.length < size ? new int[capacity] : pending;
        int depth = plan.criticalPathLength();
        // Keep FIFO within coalesced buckets: they do not represent a single exact depth.
        boolean preferLocal = size >= ContactPlan.PRIORITY_MIN_NODES && depth < size
                && depth <= MAX_READY_BUCKETS && plan.hasPositions();
        int shift = -1;
        ReadyBuckets buckets = readyBuckets;
        if (size >= ContactPlan.PRIORITY_MIN_NODES && depth < size && (depth > 1 || preferLocal)) {
            shift = 0;
            // At exceptional depths, group adjacent priorities instead of adding another bitmap level.
            while (((depth - 1) >>> shift) >= MAX_READY_BUCKETS) shift++;
            int count = ((depth - 1) >>> shift) + 1;
            if (buckets == null || buckets.head.length < count) {
                buckets = new ReadyBuckets(Math.max(count, Integer.highestOneBit(count - 1) * 2));
            }
        }
        synchronized (gate) {
            if (this.plan != null) throw new IllegalStateException("Crowd window is already open");
            this.plan = plan;
            this.body = body;
            ready = nextReady;
            pending = nextPending;
            readyBuckets = buckets;
            priorityShift = shift;
            this.preferLocal = preferLocal;
            if (shift >= 0) buckets.clear(preferLocal);
            owner.thread = Thread.currentThread();
            participants = owner;
            closing = false;
            contactPlanInvalidated = false;
            serialRunner = null;
            serialCursor = 0;
            failure = null;
            remaining = size;
            head = 0;
            tail = 0;
            nanosStopped = 0;
            exclusiveStops = 0;
            helperBodies = 0;
            for (int node = 0; node < size; node++) {
                if ((pending[node] = plan.pending(node)) == 0) addReady(node);
            }
            // N / critical path estimates the parallel work per step. Allow headroom
            // for uneven bodies and broad starts, but don't park an entire pool on a chain.
            int width = depth == 0 ? 0 : Math.ceilDiv(size, depth);
            helperLimit = width <= 1 ? 0 : Math.min(width * 2, Math.max(width, tail)) - 1;
            return ++generation;
        }
    }

    /** Read by the coordinator after open and before submitting any helpers. */
    public int helperLimit() {
        return helperLimit;
    }

    /** Runs on the opening thread until every body has completed, or until the first failure. */
    public void drainAsCoordinator() {
        synchronized (gate) {
            requireIdleCoordinator();
        }
        runNodes(owner, null);
    }

    /** Attempts immediate entry to the current opening. Do not defer this overload in a pool. */
    public void helpUntilClosed() {
        helpUntilClosed(generation);
    }

    /** Helps only the captured opening; stale tasks and arrivals during a stop return without entering. */
    public void helpUntilClosed(long expectedGeneration) {
        helpUntilClosed(expectedGeneration, null);
    }

    /** As above, but allows a fast, nonblocking predicate to relinquish the helper between bodies. */
    public void helpUntilClosed(long expectedGeneration, BooleanSupplier yieldForOtherWork) {
        if (generation != expectedGeneration) return;
        Participant helper = new Participant();
        synchronized (gate) {
            if (generation != expectedGeneration || plan == null || closing || failure != null || remaining == 0
                    || firstWaiter != null || selected != null || contactPlanInvalidated) return;
            helper.thread = Thread.currentThread();
            if (helper.thread == owner.thread) throw new IllegalStateException("Coordinator cannot enter as a helper");
            helper.next = participants;
            participants = helper;
            helpers++;
        }
        try {
            runNodes(helper, yieldForOtherWork);
        } finally {
            Thread wake = null;
            synchronized (gate) {
                if (participants == helper) {
                    participants = helper.next;
                } else {
                    Participant previous = participants;
                    while (previous.next != helper) previous = previous.next;
                    previous.next = helper.next;
                }
                if (--helpers == 0 && closing) {
                    progress++;
                    if (owner.parked) wake = owner.thread;
                }
            }
            unpark(wake);
        }
    }

    /** Runs a safepoint callback on the calling body thread; may be nested. */
    public void exclusive(int node, Runnable body) {
        requestExclusive(node, body, false, false);
    }

    /** Runs a safepoint callback on the physical coordinator; passes its original exception to the caller. */
    public void runOnCoordinator(int node, Runnable body) {
        requestExclusive(node, body, true, false);
    }

    /** Permanently stops parallel admission before running an escaping effect on the coordinator. */
    public void invalidateOnCoordinator(int node, Runnable body) {
        requestExclusive(node, body, true, true);
    }

    /** True from the invalidation request until the next opening. */
    public boolean contactPlanInvalidated() {
        return contactPlanInvalidated;
    }

    /** Fails the current opening. No further nodes are admitted; already admitted bodies must unwind. */
    public void fail(Throwable cause) {
        Objects.requireNonNull(cause);
        boolean wake;
        synchronized (gate) {
            if (plan == null) return;
            wake = recordFailure(cause);
        }
        if (wake) wakeParked();
    }

    /** Stops admission, joins every entered helper, then rethrows the first failure unchanged. */
    @Override
    public void close() {
        boolean wake;
        synchronized (gate) {
            if (plan == null) return;
            requireIdleCoordinator();
            closing = true;
            wake = signal();
        }
        if (wake) wakeParked();
        Throwable cause;
        for (;;) {
            Request request;
            long observed;
            synchronized (gate) {
                disarm(owner);
                if (helpers == 0) {
                    cause = failure;
                    failure = null;
                    plan = null;
                    body = null;
                    participants = null;
                    owner.thread = null;
                    break;
                }
                request = claimExclusive(owner);
                observed = progress;
            }
            if (request != null) runExclusive(request);
            else pause(owner, observed, false);
        }
        if (cause != null) rethrow(cause);
    }

    public int helperBodies() {
        synchronized (gate) {
            return helperBodies;
        }
    }

    public int exclusiveStops() {
        synchronized (gate) {
            return exclusiveStops;
        }
    }

    public long nanosStopped() {
        synchronized (gate) {
            return nanosStopped;
        }
    }

    /** Whether the caller is executing this logical node's exclusive callback with all peers quiesced. */
    public boolean inExclusive(int node) {
        synchronized (gate) {
            return exclusiveThread == Thread.currentThread() && selected.node == node && active == 0;
        }
    }

    private void runNodes(Participant self, BooleanSupplier yieldForOtherWork) {
        boolean coordinator = self == owner;
        IntConsumer run = body;
        int completed = -1;
        for (;;) {
            boolean yield = false;
            if (yieldForOtherWork != null && !contactPlanInvalidated) {
                try {
                    yield = yieldForOtherWork.getAsBoolean();
                } catch (Throwable cause) {
                    fail(cause);
                }
            }
            int node = -1;
            Request request;
            long observed;
            boolean exit;
            boolean broadcast = false;
            Thread wake = null;
            synchronized (gate) {
                disarm(self);
                if (completed >= 0) broadcast = complete(self, completed);
                if (broadcast && canWakeExecutorOnly()) {
                    wake = waitingExecutor();
                    broadcast = false;
                }
                request = coordinator ? claimExclusive(owner) : null;
                exit = yield || failure != null || closing || (coordinator ? remaining == 0 : contactPlanInvalidated);
                if (failure == null && !closing && request == null && firstWaiter == null && selected == null) {
                    if (!exit) {
                        if (contactPlanInvalidated) {
                            if (active == 0 && serialTurn() == null) {
                                // Every predecessor has a lower index. Once all entered stacks
                                // return, the first unentered node is always ready.
                                while (pending[serialCursor] < 0) serialCursor++;
                                node = serialCursor++;
                            }
                        } else if (head < tail) {
                            node = takeReady(completed);
                        }
                        if (node >= 0) {
                            pending[node] = -1;
                            self.node = node;
                            active++;
                            if (!coordinator) helperBodies++;
                        }
                    }
                    if (!contactPlanInvalidated) wake = nudgeReadyWorker();
                }
                observed = progress;
            }
            if (broadcast) wakeParked();
            else unpark(wake);
            if (exit) return;
            if (node >= 0) {
                try {
                    run.accept(node);
                } catch (Throwable cause) {
                    fail(cause);
                }
            } else if (request != null) {
                runExclusive(request);
            } else {
                pause(self, observed, true);
            }
            completed = node;
        }
    }

    private boolean complete(Participant self, int node) {
        self.node = -1;
        active--;
        remaining--;
        if (contactPlanInvalidated) {
            if (serialRunner == self) serialRunner = null;
            return active == 0 && signal();
        }
        if (failure != null || closing) return active == 0 && firstWaiter != null && signal();
        int oldTail = tail;
        for (int edge = plan.edgeEnd(node) - 1, first = plan.edgeStart(node); edge >= first; edge--) {
            int next = plan.successor(edge);
            if (--pending[next] == 0) addReady(next);
        }
        if (tail != oldTail) progress++;
        return (remaining == 0 || (active == 0 && firstWaiter != null)) && signal();
    }

    private void addReady(int node) {
        if (priorityShift < 0) ready[tail] = node;
        else readyBuckets.add(ready, (plan.reverseDepth(node) - 1) >>> priorityShift, node);
        tail++;
    }

    private int takeReady(int completed) {
        int index = head++;
        if (priorityShift < 0) return ready[index];
        if (!preferLocal || completed < 0) return readyBuckets.take(ready, preferLocal ? plan : null, -1);
        int available = tail - index;
        // Only the body just completed on this carrier can seed locality. Keep FIFO
        // when there isn't ready work to spare after filling the unoccupied carriers.
        int previous = available >= LOCAL_LOOKAHEAD && available > helpers + 1 - active ? completed : -1;
        return readyBuckets.take(ready, plan, previous);
    }

    private void requestExclusive(int node, Runnable body, boolean onCoordinator, boolean invalidate) {
        Objects.requireNonNull(body);
        Thread caller = Thread.currentThread();
        Participant self;
        Request request;
        boolean nestedHop = false;
        boolean wake = false;
        Thread executor = null;
        synchronized (gate) {
            if (failure != null) rethrow(failure);
            if (caller == exclusiveThread) {
                self = selected;
                requireNode(self, node);
                request = null;
                if (onCoordinator && caller != owner.thread) {
                    coordinatorHop.body = body;
                    nestedHop = true;
                    wake = signal();
                }
            } else {
                self = participants;
                while (self != null && self.thread != caller) self = self.next;
                requireNode(self, node);
                request = self.request;
                request.body = body;
                request.onCoordinator = onCoordinator;
                // Charge the wait for active peers, not just the time inside the callback.
                if (firstWaiter == null && selected == null) stoppedAt = System.nanoTime();
                if (firstWaiter == null || node < firstWaiter.node) firstWaiter = self;
                self.nextBlockedProbe = System.nanoTime() + BLOCKED_PROBE_NANOS;
                self.quiesced = true;
                active--;
                if (active == 0) wake = signal();
            }
            if (invalidate && !contactPlanInvalidated) {
                // Keep this stack's turn through the effect and until it leaves the body.
                // Peers may finish or suspend, but none can enter or resume before the effect.
                serialRunner = self;
                contactPlanInvalidated = true;
                wake = signal();
            }
            if (wake && !nestedHop && canWakeExecutorOnly()) {
                executor = waitingExecutor();
                wake = false;
            }
        }
        if (wake) wakeParked();
        else unpark(executor);
        if (nestedHop) awaitCoordinatorHop(self);
        else if (request == null) {
            try {
                body.run();
            } catch (Throwable cause) {
                fail(cause);
                rethrow(cause);
            }
        } else awaitExclusive(self, request);
    }

    private void awaitExclusive(Participant self, Request own) {
        for (;;) {
            Request request;
            long observed;
            synchronized (gate) {
                disarm(self);
                // A normal batch releases together. An invalidated window grants exactly one
                // continuation, and only after that continuation's own effect has run.
                if (selected == null && (failure != null || (contactPlanInvalidated
                        ? active == 0 && serialTurn() == self && own.body == null
                        : firstWaiter == null))) {
                    Throwable cause = own.failure != null ? own.failure : failure;
                    own.body = null;
                    own.failure = null;
                    self.quiesced = false;
                    active++;
                    if (cause != null) rethrow(cause);
                    return;
                }
                request = claimExclusive(self);
                observed = progress;
            }
            if (request != null) runExclusive(request);
            else pause(self, observed, false);
        }
    }

    private void awaitCoordinatorHop(Participant self) {
        for (;;) {
            long observed;
            synchronized (gate) {
                disarm(self);
                // Once claimed, the helper cannot unwind until the coordinator gives back the stop.
                if (coordinatorHop.body == null || (failure != null && exclusiveThread != owner.thread)) {
                    Throwable cause = coordinatorHop.body == null ? coordinatorHop.failure : failure;
                    coordinatorHop.body = null;
                    coordinatorHop.failure = null;
                    if (cause != null) rethrow(cause);
                    return;
                }
                observed = progress;
            }
            pause(self, observed, false);
        }
    }

    private Request claimExclusive(Participant self) {
        if (failure != null) return null;
        if (self == owner && coordinatorHop.body != null) {
            exclusiveThread = owner.thread;
            return coordinatorHop;
        }
        if (selected != null || firstWaiter == null) return null;
        if (active != 0) return diagnoseMonitorCycle(self) ? FAILED_STOP : null;
        Participant next = contactPlanInvalidated ? serialTurn() : firstWaiter;
        if (next.request.body == null || self != (next.request.onCoordinator ? owner : next)) return null;
        selected = next;
        exclusiveThread = self.thread;
        firstWaiter = null;
        sharedStop = false;
        for (Participant p = participants; p != null; p = p.next) {
            if (p == next) continue;
            // Served callers also wait for the rest of the batch and its possible failure.
            if (p.quiesced) sharedStop = true;
            if (p.request.body != null && (firstWaiter == null || p.node < firstWaiter.node)) {
                firstWaiter = p;
            }
        }
        if (!stopped) {
            stopped = true;
            exclusiveStops++;
        }
        return next.request;
    }

    /** Called at quiescence. The selected turn stays with this participant until its body returns. */
    private Participant serialTurn() {
        if (serialRunner == null) {
            for (Participant p = participants; p != null; p = p.next) {
                if (p.quiesced && (serialRunner == null || p.node < serialRunner.node)) serialRunner = p;
            }
        }
        return serialRunner;
    }

    private void runExclusive(Request request) {
        if (request == FAILED_STOP) {
            wakeParked();
            return;
        }
        Throwable cause = null;
        try {
            request.body.run();
        } catch (Throwable thrown) {
            cause = thrown;
        }
        boolean wake;
        Thread resume = null, readyWorker = null;
        synchronized (gate) {
            Participant caller = selected;
            request.failure = cause;
            request.body = null;
            if (cause != null) recordFailure(cause);
            if (request == coordinatorHop) {
                exclusiveThread = selected.thread;
            } else {
                selected = null;
                exclusiveThread = null;
                if (firstWaiter == null) finishStop();
            }
            wake = signal();
            if (wake && selected == null && failure == null && !closing && !contactPlanInvalidated) {
                if (firstWaiter != null) {
                    resume = waitingExecutor();
                    wake = false;
                } else if (!sharedStop) {
                    if (caller.parked) resume = caller.thread;
                    readyWorker = nudgeReadyWorker();
                    wake = false;
                }
            }
        }
        if (wake) wakeParked();
        else {
            unpark(resume);
            unpark(readyWorker);
        }
    }

    // Called under gate after signal(). A thread not parked yet sees the changed
    // progress before arming. Only claimExclusive grants permission to run.
    private boolean canWakeExecutorOnly() {
        return firstWaiter != null && selected == null && !closing && failure == null && !contactPlanInvalidated;
    }

    private Thread waitingExecutor() {
        Participant executor = firstWaiter.request.onCoordinator ? owner : firstWaiter;
        return executor.parked ? executor.thread : null;
    }

    private Thread nudgeReadyWorker() {
        if (idle == null || head + waking >= tail) return null;
        Participant worker = idle;
        removeIdle(worker);
        worker.nudged = true;
        waking++;
        return worker.thread;
    }

    /**
     * Diagnose a direct monitor cycle, never authorize an exclusive from thread inspection.
     * This waiter owns the monitor below its request frame, so it cannot release the monitor
     * until its request finishes. The active peer cannot reach a safepoint until it acquires it.
     */
    private boolean diagnoseMonitorCycle(Participant waiter) {
        if (waiter.request.body == null) return false;
        long now = System.nanoTime();
        if (now - waiter.nextBlockedProbe < 0) return false;
        waiter.nextBlockedProbe = now + BLOCKED_PROBE_NANOS;
        long waiterId = waiter.thread.threadId();
        for (Participant peer = participants; peer != null; peer = peer.next) {
            if (peer.node < 0 || peer.quiesced || peer.thread.getState() != Thread.State.BLOCKED) continue;
            ThreadMXBean bean = ThreadAccounting.BEAN;
            if (!bean.isObjectMonitorUsageSupported()) return false;
            ThreadInfo blocked = bean.getThreadInfo(peer.thread.threadId());
            if (blocked == null || blocked.getThreadState() != Thread.State.BLOCKED || blocked.getLockOwnerId() != waiterId) {
                continue;
            }
            LockInfo lock = blocked.getLockInfo();
            if (lock == null || (lock.getIdentityHashCode() == gateIdentity && lock.getClassName().equals("java.lang.Object"))) {
                continue;
            }
            ThreadInfo holder = bean.getThreadInfo(new long[]{waiterId}, true, false)[0];
            if (holder == null) continue;
            StackTraceElement[] stack = holder.getStackTrace();
            for (int frame = 0; frame < stack.length; frame++) {
                if (!stack[frame].getClassName().equals(CrowdWindow.class.getName())
                        || !stack[frame].getMethodName().equals("requestExclusive")) continue;
                for (MonitorInfo owned : holder.getLockedMonitors()) {
                    if (owned.getLockedStackDepth() > frame && owned.getIdentityHashCode() == lock.getIdentityHashCode()
                            && owned.getClassName().equals(lock.getClassName())) {
                        recordFailure(new IllegalStateException("Crowd node " + waiter.node + " entered a safepoint holding "
                                + lock + "; node " + peer.node + " needs that monitor. Move the safepoint above the lock."));
                        return true;
                    }
                }
                break;
            }
        }
        return false;
    }

    private static final class ThreadAccounting {
        static final ThreadMXBean BEAN = ManagementFactory.getThreadMXBean();
    }

    private boolean recordFailure(Throwable cause) {
        if (failure == null) {
            failure = cause;
            firstWaiter = null;
            if (selected == null && stopped) finishStop();
            return signal();
        }
        if (cause != failure) {
            for (Throwable secondary : failure.getSuppressed()) {
                if (cause == secondary) return false;
            }
            failure.addSuppressed(cause);
        }
        return false;
    }

    private void finishStop() {
        nanosStopped += System.nanoTime() - stoppedAt;
        stopped = false;
    }

    private boolean signal() {
        progress++;
        return parkedCount != 0;
    }

    private void pause(Participant self, long observed, boolean forWork) {
        for (int spin = 0; spin < IDLE_SPINS; spin++) {
            if (progress != observed) return;
            Thread.onSpinWait();
        }
        synchronized (gate) {
            if (progress != observed) return;
            self.parked = true;
            parkedCount++;
            if (forWork) {
                if (idle != null) idle.idlePrevious = self;
                self.idleNext = idle;
                idle = self;
            }
        }
        boolean interrupted = Thread.interrupted();
        LockSupport.parkNanos(this, MAX_PARK_NANOS);
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void disarm(Participant self) {
        if (!self.parked) return;
        if (self.nudged) {
            self.nudged = false;
            waking--;
        } else if (idle == self || self.idlePrevious != null) {
            removeIdle(self);
        }
        self.parked = false;
        parkedCount--;
    }

    private void removeIdle(Participant self) {
        if (self.idlePrevious == null) idle = self.idleNext;
        else self.idlePrevious.idleNext = self.idleNext;
        if (self.idleNext != null) self.idleNext.idlePrevious = self.idlePrevious;
        self.idlePrevious = null;
        self.idleNext = null;
    }

    private void wakeParked() {
        for (Participant p = participants; p != null; p = p.next) {
            if (p.parked) unpark(p.thread);
        }
    }

    private static void unpark(Thread thread) {
        if (thread != null) LockSupport.unpark(thread);
    }

    private void requireIdleCoordinator() {
        if (plan == null || owner.thread != Thread.currentThread() || owner.node >= 0 || exclusiveThread == owner.thread) {
            throw new IllegalStateException("Expected the idle crowd coordinator");
        }
    }

    private static void requireNode(Participant self, int node) {
        if (self == null || node < 0 || self.node != node) {
            throw new IllegalStateException("Expected running crowd node " + node);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void rethrow(Throwable cause) throws T {
        throw (T) cause;
    }

    /** FIFO lists keyed by reverse depth. The ready array supplies a next link per queued node. */
    private static final class ReadyBuckets {
        final int[] head;
        private final int[] tail;
        private final long[] nonempty;
        private long groups;
        // Consecutive bypasses of the current FIFO head, shared by every carrier.
        private byte[] localBypasses;

        ReadyBuckets(int capacity) {
            head = new int[capacity];
            tail = new int[capacity];
            nonempty = new long[(capacity + Long.SIZE - 1) / Long.SIZE];
        }

        void clear(boolean locality) {
            Arrays.fill(nonempty, 0);
            groups = 0;
            if (locality) {
                if (localBypasses == null) localBypasses = new byte[head.length];
                else Arrays.fill(localBypasses, (byte) 0);
            }
        }

        void add(int[] next, int bucket, int node) {
            int group = bucket / Long.SIZE;
            long bit = 1L << bucket;
            long mask = nonempty[group];
            if ((mask & bit) != 0) {
                next[tail[bucket]] = node;
            } else {
                head[bucket] = node;
                nonempty[group] = mask | bit;
                groups |= 1L << group;
            }
            tail[bucket] = node;
        }

        int take(int[] next, ContactPlan locality, int previous) {
            int group = Long.SIZE - 1 - Long.numberOfLeadingZeros(groups);
            long mask = nonempty[group];
            int bucket = group * Long.SIZE + Long.SIZE - 1 - Long.numberOfLeadingZeros(mask);
            int node = head[bucket];
            if (locality != null) {
                if (previous >= 0 && node != tail[bucket] && localBypasses[bucket] < MAX_LOCAL_BYPASSES) {
                    int local = takeNearby(next, bucket, locality, previous);
                    if (local != node) return local;
                }
                localBypasses[bucket] = 0;
            }
            if (node != tail[bucket]) {
                head[bucket] = next[node];
            } else {
                mask &= ~(1L << bucket);
                nonempty[group] = mask;
                if (mask == 0) groups &= ~(1L << group);
            }
            return node;
        }

        private int takeNearby(int[] next, int bucket, ContactPlan plan, int previous) {
            int first = head[bucket];
            long anchor = plan.cellKey(previous);
            if (nearby(anchor, plan.cellKey(first))) return first;
            int last = tail[bucket];
            int before = first;
            for (int checked = 1; checked < LOCAL_LOOKAHEAD && before != last; checked++) {
                int candidate = next[before];
                if (nearby(anchor, plan.cellKey(candidate))) {
                    if (candidate == last) tail[bucket] = before;
                    else next[before] = next[candidate];
                    localBypasses[bucket]++;
                    return candidate;
                }
                before = candidate;
            }
            return first;
        }

        private static boolean nearby(long a, long b) {
            return Math.abs((a >> 32) - (b >> 32)) <= LOCAL_CELL_RADIUS
                    && Math.abs((long) (int) a - (int) b) <= LOCAL_CELL_RADIUS;
        }
    }

    private static final class Participant {
        final Request request = new Request();
        volatile Thread thread;
        volatile Participant next;
        volatile boolean parked;
        Participant idleNext;
        Participant idlePrevious;
        boolean nudged;
        int node = -1;
        boolean quiesced;
        long nextBlockedProbe;
    }

    private static final class Request {
        Runnable body;
        boolean onCoordinator;
        Throwable failure;
    }
}
