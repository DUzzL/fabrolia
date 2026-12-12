package com.axalotl.fabrolia.common.regions;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One linearization point for an entity's tick: the owner is the exact executing
 * {@link Thread} or {@code null}.
 */
public final class EntityTickLease extends AtomicReference<Object> {

    private static final long serialVersionUID = 1L;
    private static final VarHandle ARRIVAL_PENDING;
    private static final VarHandle TICK_LIST_REGISTRATION;
    private static final Object SEEN = new Object();
    /**
     * Upper bound of leases whose flag is set: incremented before a flag turns
     * true and decremented only after it turned false, so a zero read proves
     * every flag false at that instant. Hot publication paths read this shared,
     * almost never written counter instead of each entity's lease.
     */
    private static final AtomicInteger PENDING_ARRIVALS = new AtomicInteger();

    static {
        try {
            ARRIVAL_PENDING = MethodHandles.lookup().findVarHandle(
                    EntityTickLease.class, "arrivalPending", boolean.class);
            TICK_LIST_REGISTRATION = MethodHandles.lookup().findVarHandle(
                    EntityTickLease.class, "tickListRegistration", Object.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    // Readiness is not a tick owner: an arrival must not look like a running
    // tick, nor like a removed source entity.
    private volatile boolean arrivalPending;

    // Independent of the transferable tick/arrival state. A non-SEEN value is
    // an empty identity for one parallel dispatch, never a reference to its world.
    private transient volatile Object tickListRegistration;

    /** Publish the first canonical membership before any notifier can expose it in the index. */
    public void markFirstTickListRegistration(Object sourceCut) {
        if (tickListRegistration == null) {
            TICK_LIST_REGISTRATION.compareAndSet(this, null, sourceCut == null ? SEEN : sourceCut);
        }
    }

    boolean isRootVisitDeferred(Object dispatch) {
        return dispatch != null && tickListRegistration == dispatch;
    }

    public boolean isArrivalPending() {
        return arrivalPending;
    }

    /** False proves no lease has a pending arrival; true says nothing about a given lease. */
    public static boolean anyArrivalPending() {
        return PENDING_ARRIVALS.get() != 0;
    }

    /** Tail-mode arrivals only: published before destination insertion; cleared after source retirement. */
    void setArrivalPending(boolean pending) {
        if (pending) {
            PENDING_ARRIVALS.incrementAndGet();
            if (!ARRIVAL_PENDING.compareAndSet(this, false, true)) {
                PENDING_ARRIVALS.decrementAndGet();
            }
        } else if (ARRIVAL_PENDING.compareAndSet(this, true, false)) {
            PENDING_ARRIVALS.decrementAndGet();
        }
    }


    /** Entity-consumer admission: the executing thread becomes the owner. */
    public boolean tryBegin() {
        return compareAndSet(null, Thread.currentThread());
    }

    /** Strict release: a wrong-thread/double release is a correctness failure, never a set(false). */
    public void end() {
        Thread thread = Thread.currentThread();
        if (!compareAndSet(thread, null)) {
            throw new IllegalStateException("entity tick lease released by a non-owner thread");
        }
    }
}
