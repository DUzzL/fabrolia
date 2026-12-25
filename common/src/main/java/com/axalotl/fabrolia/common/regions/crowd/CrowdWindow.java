package com.axalotl.fabrolia.common.regions.crowd;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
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
 * <p>A carrier keeps running along one dependency chain without the gate. A predecessor's body
 * happens-before the atomic decrement that releases its successor, on whichever thread that runs.
 * Surplus ready nodes go straight to the mailbox of an idle participant, or to the shared queue
 * under the gate when everyone is busy. {@code active} only falls under the gate and only an active
 * carrier (or the gate) raises it, so zero seen under the gate is a safepoint. Before an exclusive runs,
 * every admitted body has finished or published its suspension through the gate. The exclusive
 * publishes its effects through the gate before another exclusive, a resumption or a new node
 * can proceed. Parking and unparking are scheduling hints, not publication edges.
 *
 * <p>Invalidation closes parallel admission before publishing the escaping effect. After that
 * safepoint, entered stacks finish one at a time on their original carriers. The coordinator
 * services their synchronous effects and starts every unentered node in ascending index order.
 */
public final class CrowdWindow implements AutoCloseable {
    // About ten microseconds: shorter than waking a parked thread for the next link of a chain.
    private static final int IDLE_SPINS = 1024;
    /** Several times an ordinary body. */
    private static final int CLAIM_SPINS = 8192;
    private static final long MAX_PARK_NANOS = 100_000L;
    private static final long BLOCKED_PROBE_NANOS = 100_000L;
    private static final Request FAILED_STOP = new Request();
    private static final int[] NO_NODES = new int[0];
    private static final int MAX_READY_BUCKETS = Long.SIZE * Long.SIZE;
    /** Buckets by which a carrier may lag behind the shared queue before it returns there. */
    private static final int PRIORITY_SLACK = 2;
    /** One idle bit per participant; the coordinator has the first. */
    private static final int MAX_PARTICIPANTS = Long.SIZE;
    private static final int ENTERED = -1;
    private static final VarHandle PENDING = MethodHandles.arrayElementVarHandle(int[].class);
    private static final VarHandle HELD = MethodHandles.arrayElementVarHandle(int[].class);
    private static final VarHandle ACTIVE;
    private static final VarHandle IDLE;

    static {
        try {
            var lookup = MethodHandles.lookup();
            ACTIVE = lookup.findVarHandle(CrowdWindow.class, "active", int.class);
            IDLE = lookup.findVarHandle(CrowdWindow.class, "idle", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final Object gate = new Object();
    private final int gateIdentity = System.identityHashCode(gate);
    private final Participant owner = new Participant();
    private final Request coordinatorHop = new Request();
    // The linked list and parked flags are also read outside the gate to broadcast cold transitions.
    private volatile Participant participants;
    private final Participant[] slots = new Participant[MAX_PARTICIPANTS];
    private volatile long generation;
    /** Changes with every cold transition: a stop, its end, a failure, invalidation or closing. */
    private volatile long progress;
    private volatile boolean contactPlanInvalidated;
    /** Set while carriers have to come to the gate instead of entering another body. */
    private volatile boolean attention;
    /** Participants that wait for a node in their mailbox. Clearing a bit is the right to fill it. */
    @SuppressWarnings("FieldMayBeFinal") private volatile long idle;
    /** Carriers inside a body or holding a node they may still enter. */
    @SuppressWarnings("FieldMayBeFinal") private volatile int active;
    /** Highest nonempty priority bucket of the shared queue, or -1. A hint outside the gate. */
    private volatile int queuedPriority = -1;

    private ContactPlan plan;
    private IntConsumer body;
    private boolean closing;
    private Throwable failure;
    private int[] ready = NO_NODES;
    // Number of outstanding predecessors, or ENTERED.
    private int[] pending = NO_NODES;
    // Nonzero while a node's body runs or another body has claimed it.
    private int[] held = NO_NODES;
    private ReadyBuckets readyBuckets;
    private int priorityShift;
    private int helperLimit;
    // Insertion and removal counts of the shared queue.
    private int head;
    private int tail;
    private int remaining;
    private int helpers;
    private Participant firstWaiter;
    private Participant selected;
    private Participant serialRunner;
    private int serialCursor;
    private Thread exclusiveThread;
    private boolean stopped;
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
        int[] nextHeld = held.length < size ? new int[capacity] : held;
        int depth = plan.criticalPathLength();
        int shift = -1;
        ReadyBuckets buckets = readyBuckets;
        if (size >= ContactPlan.PRIORITY_MIN_NODES && depth < size && depth > 1) {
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
            held = nextHeld;
            Arrays.fill(held, 0, size, 0);
            readyBuckets = buckets;
            priorityShift = shift;
            if (shift >= 0) buckets.clear();
            owner.thread = Thread.currentThread();
            participants = owner;
            slots[0] = owner;
            idle = 0;
            closing = false;
            contactPlanInvalidated = false;
            attention = false;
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
            publishQueue();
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
            if (generation != expectedGeneration || plan == null || remaining == 0 || attention) return;
            helper.thread = Thread.currentThread();
            if (helper.thread == owner.thread) throw new IllegalStateException("Coordinator cannot enter as a helper");
            int slot = 1;
            while (slot < MAX_PARTICIPANTS && slots[slot] != null) slot++;
            if (slot == MAX_PARTICIPANTS) return;
            slots[slot] = helper;
            helper.slot = slot;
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
                slots[helper.slot] = null;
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

    /**
     * Keeps another node's body from running until {@link #release}, wherever it is in the plan.
     * Waits out an ordinary body. Returns false if that takes longer, which includes two bodies that
     * want each other, or if anybody asked for a stop: the caller then needs one too.
     */
    public boolean claim(int node) {
        for (int spin = 0; !tryClaim(node); spin++) {
            if (spin == CLAIM_SPINS || attention) return false;
            Thread.onSpinWait();
        }
        return true;
    }

    private boolean tryClaim(int node) {
        return (int) HELD.getAcquire(held, node) == 0 && HELD.compareAndSet(held, node, 0, 1);
    }

    public void release(int node) {
        HELD.setRelease(held, node, 0);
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
        synchronized (gate) {
            if (plan == null) return;
            recordFailure(cause);
        }
        wakeParked();
    }

    /** Stops admission, joins every entered helper, then rethrows the first failure unchanged. */
    @Override
    public void close() {
        synchronized (gate) {
            if (plan == null) return;
            requireIdleCoordinator();
            closing = true;
            attention = true;
            progress++;
        }
        wakeParked();
        Throwable cause;
        for (;;) {
            Request request;
            long observed;
            synchronized (gate) {
                if (helpers == 0) {
                    cause = failure;
                    failure = null;
                    plan = null;
                    body = null;
                    participants = null;
                    slots[0] = null;
                    owner.thread = null;
                    break;
                }
                request = claimExclusive(owner);
                observed = progress;
            }
            if (request != null) runExclusive(owner, request);
            else pause(owner, observed);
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
        boolean carrying = false; // Whether this participant is counted in active.
        boolean yield = false;
        for (;;) {
            if (!carrying) yield = wantsToLeave(yieldForOtherWork);
            int node = -1;
            boolean serial = false;
            Request request;
            long observed;
            boolean exit = false;
            boolean broadcast = false;
            Thread executor = null;
            int wakes = 0;
            synchronized (gate) {
                if (carrying) publishResults(self);
                if (!attention) {
                    if (!yield && head != tail) {
                        node = takeReady();
                        if (!carrying) ACTIVE.getAndAdd(this, 1);
                        carrying = true;
                    }
                    wakes = dispatchReady(self);
                }
                if (node < 0 && carrying) {
                    carrying = false;
                    if (contactPlanInvalidated && serialRunner == self) serialRunner = null;
                    if ((int) ACTIVE.getAndAdd(this, -1) == 1 && (attention || remaining == 0)) {
                        progress++;
                        if (canWakeExecutorOnly()) executor = waitingExecutor();
                        else broadcast = true;
                    }
                }
                request = coordinator && node < 0 ? claimExclusive(owner) : null;
                if (node < 0 && request == null) {
                    exit = yield || failure != null || closing || (coordinator ? remaining == 0 : contactPlanInvalidated);
                    if (!exit) {
                        if (contactPlanInvalidated && firstWaiter == null && selected == null
                                && active == 0 && serialTurn() == null) {
                            // Every predecessor has a lower index. Once all entered stacks
                            // return, the first unentered node is always ready.
                            while (pending[serialCursor] == ENTERED) serialCursor++;
                            node = serialCursor++;
                            serial = true;
                            carrying = true;
                            ACTIVE.getAndAdd(this, 1);
                        } else {
                            IDLE.getAndBitwiseOr(this, 1L << self.slot);
                        }
                    }
                }
                observed = progress;
            }
            wakeTargets(self, wakes);
            if (broadcast) wakeParked();
            else unpark(executor);
            if (exit) return;
            if (request != null) {
                runExclusive(self, request);
            } else if (serial) {
                held[node] = 1; // Nobody else is active or suspended.
                enter(self, node);
            } else {
                if (node < 0) {
                    node = awaitNode(self, observed);
                    if (node < 0) continue;
                    carrying = true;
                }
                yield = runChain(self, node, yieldForOtherWork);
            }
        }
    }

    private boolean wantsToLeave(BooleanSupplier yieldForOtherWork) {
        if (yieldForOtherWork == null || contactPlanInvalidated) return false;
        try {
            return yieldForOtherWork.getAsBoolean();
        } catch (Throwable cause) {
            fail(cause);
            return false;
        }
    }

    /**
     * Runs a node and then, while nobody needs the gate, one released successor after another.
     * Returns whether the predicate asked this helper to leave. Nodes it could not run or hand
     * over stay in the participant for the next visit to the gate.
     */
    private boolean runChain(Participant self, int node, BooleanSupplier yieldForOtherWork) {
        for (;;) {
            if (attention || !tryClaim(node)) {
                // A claim is a few microseconds long unless its owner waits for a stop, so go back to the gate.
                self.keep(node);
                Thread.onSpinWait();
                return false;
            }
            enter(self, node);
            int next = release(self, node);
            boolean yield = wantsToLeave(yieldForOtherWork);
            offerSurplus(self);
            if (next < 0 || yield || self.surplus != 0 || attention || queuedPriority > priority(next) + PRIORITY_SLACK) {
                if (next >= 0) self.keep(next);
                return yield;
            }
            node = next;
        }
    }

    private void enter(Participant self, int node) {
        pending[node] = ENTERED;
        self.node = node;
        try {
            body.accept(node);
        } catch (Throwable cause) {
            fail(cause);
        }
        self.node = -1;
        self.completed++;
        release(node);
    }

    /** Releases the successors. Returns the one with the longest remaining chain; keeps the others. */
    private int release(Participant self, int node) {
        int next = -1;
        for (int edge = plan.edgeEnd(node) - 1, first = plan.edgeStart(node); edge >= first; edge--) {
            int to = plan.successor(edge);
            if ((int) PENDING.getAndAdd(pending, to, -1) != 1) continue;
            if (priorityShift < 0) {
                self.keep(to); // Small plans keep first-released-first-run order.
            } else if (next < 0) {
                next = to;
            } else if (plan.reverseDepth(to) > plan.reverseDepth(next)) {
                self.keep(next);
                next = to;
            } else {
                self.keep(to);
            }
        }
        return next;
    }

    /** Hands kept nodes to waiting participants without the gate. The caller is active throughout. */
    private void offerSurplus(Participant self) {
        while (self.surplus != 0 && idle != 0 && !attention) {
            Participant target = claimIdle();
            if (target == null) return;
            mail(target, self.kept[--self.surplus]);
            if (target.parked) unpark(target.thread);
        }
    }

    private Participant claimIdle() {
        for (long mask; (mask = idle) != 0; ) {
            // The lowest slots stay hot; the rest can sleep through a narrow part of the plan.
            long bit = Long.lowestOneBit(mask);
            if (IDLE.compareAndSet(this, mask, mask ^ bit)) return slots[Long.numberOfTrailingZeros(bit)];
        }
        return null;
    }

    private void mail(Participant target, int node) {
        ACTIVE.getAndAdd(this, 1);
        target.mail = node;
    }

    /** Under the gate: accounts for this carrier's bodies and queues what it could not place. */
    private void publishResults(Participant self) {
        remaining -= self.completed;
        if (self != owner) helperBodies += self.completed;
        self.completed = 0;
        for (int i = 0; i < self.surplus; i++) addReady(self.kept[i]);
        self.surplus = 0;
    }

    /** Under the gate: matches queued nodes with idle participants. Parked ones are woken outside it. */
    private int dispatchReady(Participant self) {
        int wakes = 0;
        while (head != tail) {
            Participant target = claimIdle();
            if (target == null) break;
            mail(target, takeReady());
            if (target.parked) self.wakes[wakes++] = target.thread;
        }
        publishQueue();
        return wakes;
    }

    private static void wakeTargets(Participant self, int wakes) {
        while (wakes != 0) {
            unpark(self.wakes[--wakes]);
            self.wakes[wakes] = null;
        }
    }

    private int priority(int node) {
        return (plan.reverseDepth(node) - 1) >>> priorityShift;
    }

    private void addReady(int node) {
        if (priorityShift < 0) ready[tail & ready.length - 1] = node; // A stop can return a node taken before.
        else readyBuckets.add(ready, priority(node), node);
        tail++;
    }

    private int takeReady() {
        int index = head++;
        return priorityShift < 0 ? ready[index & ready.length - 1] : readyBuckets.take(ready);
    }

    private void publishQueue() {
        int top = head == tail ? -1 : priorityShift < 0 ? 0 : readyBuckets.top();
        if (queuedPriority != top) queuedPriority = top;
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
                    progress++;
                    wake = true;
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
                attention = true;
                if ((int) ACTIVE.getAndAdd(this, -1) == 1) {
                    progress++;
                    wake = true;
                }
            }
            if (invalidate && !contactPlanInvalidated) {
                // Keep this stack's turn through the effect and until it leaves the body.
                // Peers may finish or suspend, but none can enter or resume before the effect.
                serialRunner = self;
                contactPlanInvalidated = true;
                attention = true;
                progress++;
                wake = true;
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
                // A normal batch releases together. An invalidated window grants exactly one
                // continuation, and only after that continuation's own effect has run.
                if (selected == null && (failure != null || (contactPlanInvalidated
                        ? active == 0 && serialTurn() == self && own.body == null
                        : firstWaiter == null))) {
                    Throwable cause = own.failure != null ? own.failure : failure;
                    own.body = null;
                    own.failure = null;
                    self.quiesced = false;
                    ACTIVE.getAndAdd(this, 1);
                    if (cause != null) rethrow(cause);
                    return;
                }
                request = claimExclusive(self);
                observed = progress;
            }
            if (request != null) runExclusive(self, request);
            else pause(self, observed);
        }
    }

    private void awaitCoordinatorHop(Participant self) {
        for (;;) {
            long observed;
            synchronized (gate) {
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
            pause(self, observed);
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
        for (Participant p = participants; p != null; p = p.next) {
            if (p == next) continue;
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

    private void runExclusive(Participant self, Request request) {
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
        boolean broadcast = false;
        Thread executor = null;
        int wakes = 0;
        synchronized (gate) {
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
            attention = failure != null || closing || contactPlanInvalidated || firstWaiter != null || selected != null;
            progress++;
            if (!attention) {
                wakes = dispatchReady(self);
                // Served callers waited for the rest of the batch and its possible failure.
                for (Participant p = participants; p != null; p = p.next) {
                    if (p.quiesced && p.parked) self.wakes[wakes++] = p.thread;
                }
            } else if (canWakeExecutorOnly()) {
                executor = waitingExecutor();
            } else {
                broadcast = true;
            }
        }
        wakeTargets(self, wakes);
        if (broadcast) wakeParked();
        else unpark(executor);
    }

    // Called under gate after progress changed. A thread not parked yet sees the changed
    // progress before arming. Only claimExclusive grants permission to run.
    private boolean canWakeExecutorOnly() {
        return firstWaiter != null && selected == null && !closing && failure == null && !contactPlanInvalidated;
    }

    private Thread waitingExecutor() {
        Participant executor = firstWaiter.request.onCoordinator ? owner : firstWaiter;
        return executor.parked ? executor.thread : null;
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

    private void recordFailure(Throwable cause) {
        if (failure == null) {
            failure = cause;
            firstWaiter = null;
            attention = true;
            progress++;
            if (selected == null && stopped) finishStop();
        } else if (cause != failure) {
            for (Throwable secondary : failure.getSuppressed()) {
                if (cause == secondary) return;
            }
            failure.addSuppressed(cause);
        }
    }

    private void finishStop() {
        nanosStopped += System.nanoTime() - stoppedAt;
        stopped = false;
    }

    /** Waits for a cold transition, or briefly for nothing: callers recheck their condition. */
    private void pause(Participant self, long observed) {
        for (int spin = 0; spin < IDLE_SPINS; spin++) {
            if (progress != observed) return;
            Thread.onSpinWait();
        }
        // The waker changes progress before it reads the flag.
        self.parked = true;
        if (progress == observed) park();
        self.parked = false;
    }

    /** Waits as idle for a node. Returns -1, no longer idle, when the caller has to look at the gate again. */
    private int awaitNode(Participant self, long observed) {
        int node;
        for (int spin = 0; (node = self.mail) < 0; spin++) {
            boolean look = (spin & 7) == 0 && progress != observed;
            if (!look && spin < IDLE_SPINS) {
                Thread.onSpinWait();
                continue;
            }
            if (!look) {
                self.parked = true;
                if (self.mail < 0 && progress == observed) park();
                self.parked = false;
            }
            long bit = 1L << self.slot;
            if (((long) IDLE.getAndBitwiseAnd(this, ~bit) & bit) != 0) return -1;
            // A sender took the bit first. It has counted this carrier and is about to name the node.
            while ((node = self.mail) < 0) Thread.onSpinWait();
            break;
        }
        self.mail = -1;
        return node;
    }

    private void park() {
        boolean interrupted = Thread.interrupted();
        LockSupport.parkNanos(this, MAX_PARK_NANOS);
        if (interrupted) Thread.currentThread().interrupt();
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

        ReadyBuckets(int capacity) {
            head = new int[capacity];
            tail = new int[capacity];
            nonempty = new long[(capacity + Long.SIZE - 1) / Long.SIZE];
        }

        void clear() {
            Arrays.fill(nonempty, 0);
            groups = 0;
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

        /** The bucket of the longest remaining chain. Requires a queued node. */
        int top() {
            int group = Long.SIZE - 1 - Long.numberOfLeadingZeros(groups);
            return group * Long.SIZE + Long.SIZE - 1 - Long.numberOfLeadingZeros(nonempty[group]);
        }

        int take(int[] next) {
            int bucket = top();
            int node = head[bucket];
            if (node != tail[bucket]) {
                head[bucket] = next[node];
            } else {
                int group = bucket / Long.SIZE;
                if ((nonempty[group] &= ~(1L << bucket)) == 0) groups &= ~(1L << group);
            }
            return node;
        }
    }

    private static final class Participant {
        final Request request = new Request();
        /** A node handed over by the holder of this participant's idle bit, or -1. */
        volatile int mail = -1;
        volatile Thread thread;
        volatile Participant next;
        volatile boolean parked;
        int slot;
        int node = -1;
        boolean quiesced;
        long nextBlockedProbe;
        // Only this carrier uses these between its visits to the gate.
        int[] kept = new int[8];
        int surplus;
        int completed;
        final Thread[] wakes = new Thread[MAX_PARTICIPANTS];

        void keep(int node) {
            if (surplus == kept.length) kept = Arrays.copyOf(kept, 2 * surplus);
            kept[surplus++] = node;
        }
    }

    private static final class Request {
        Runnable body;
        boolean onCoordinator;
        Throwable failure;
    }
}
