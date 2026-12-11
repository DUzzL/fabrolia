package com.axalotl.fabrolia.common.regions;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/** Detached receipt, created only for an item constructed in an eligible unit. */
public final class ItemOrderPhase {
    public static final int EXPIRY_TICK = OrderIdResolver.MAX_ITEM_PENDING_TICKS + 1;
    static final long PENDING = 1L << Integer.SIZE;
    static final int ALL_PHASES = 0b1111;
    private static final VarHandle DECISION;
    static {
        try {
            DECISION = MethodHandles.lookup().findVarHandle(ItemOrderPhase.class, "decision", long.class);
        } catch (ReflectiveOperationException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private final OrderIdResolver.Unit unit;
    // Pending holds a mask; terminal holds an unsigned movement operand.
    private volatile long decision = PENDING | ALL_PHASES;
    private boolean expiryChecked;

    ItemOrderPhase(OrderIdResolver.Unit unit) {
        this.unit = unit;
    }

    /** The rotations that reproduce the gate decisions already taken by this item. */
    int compatibleRotations(int orderId) {
        int phases = (int) decision;
        int offset = orderId & 3;
        return ((phases >>> offset) | (phases << (4 - offset))) & ALL_PHASES;
    }

    /** Main owns publication once the unit is claimed for ranking. */
    int publish(int candidate, int realId) {
        long current;
        int chosen;
        do {
            current = decision;
            // Each failed CAS has consumed at least one of the four possible phases.
            chosen = ((int) current & (1 << (candidate & 3))) != 0 ? candidate : realId;
        } while (!DECISION.compareAndSet(this, current, Integer.toUnsignedLong(chosen)));
        return chosen;
    }

    boolean expire() {
        if (expiryChecked) return false;
        expiryChecked = true;
        return unit.fail();
    }

    /** The low word selects a phase. The high bit marks a native decision taken while pending. */
    long read(int realId, int tickCount) {
        long current = decision;
        if ((current & PENDING) == 0) return current;
        if (tickCount >= EXPIRY_TICK) expire();
        int movingPhase = 1 << (-tickCount & 3);
        int allowed = ((tickCount + realId) & 3) == 0 ? movingPhase : ALL_PHASES ^ movingPhase;
        while ((current & PENDING) != 0) {
            if (unit.state() == OrderIdResolver.State.FAILED) return Integer.toUnsignedLong(realId);
            long narrowed = current & (PENDING | allowed);
            // An unchanged mask already permits exactly this decision. Otherwise publication
            // and the observation race on the same word; the loser uses the winner's state.
            if (narrowed == current || DECISION.compareAndSet(this, current, narrowed)) {
                return PENDING | Integer.toUnsignedLong(realId);
            }
            current = decision;
        }
        return current;
    }
}
