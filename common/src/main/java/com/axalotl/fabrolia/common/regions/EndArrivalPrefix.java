package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.CrossDimArrivals.StagedOp;
import net.minecraft.world.entity.item.FallingBlockEntity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * The already accepted, gate-held front of one arrival lane. Guarded by the
 * lane's existing monitor (or confined to Main for the fallback). Every run
 * here is a complete machine cohort for the same chunk. Reconsider the first
 * run, not every operation in an hours-long save, when a destination ticks.
 * Fresh offers, including unrelated traffic, still go through the full gate.
 */
final class EndArrivalPrefix {
    private ArrayDeque<StagedOp> held;

    boolean isEmpty() {
        return held == null;
    }

    long chunk() {
        return held.getFirst().chunkKey();
    }

    java.util.Collection<StagedOp> members() {
        return held;
    }

    void copyTo(List<StagedOp> out) {
        if (held != null) out.addAll(held);
    }

    void restore(List<StagedOp> tail) {
        if (held == null) return;
        tail.addAll(0, held);
        held = null;
    }

    void clear() {
        held = null;
    }

    /** Only the selector's held output is eligible, never an unfiltered arrival batch. */
    void retain(List<StagedOp> gated) {
        if (gated.isEmpty()) return;
        long key = held == null ? gated.getFirst().chunkKey() : chunk();
        for (StagedOp op : gated) {
            if (op.chunkKey() != key) return; // Keep multi-chunk dependencies in the general selector.
        }
        if (held == null) held = new ArrayDeque<>(gated.size());
        held.addAll(gated);
        gated.clear();
    }

    private static boolean sameCohort(StagedOp first, StagedOp next) {
        return first.sourceTick() >= 0 && first.sourceTick() == next.sourceTick()
                && first.sourceDomain() == next.sourceDomain();
    }

    /** Called after receipt resolution on the captured tail only. */
    ArrayList<StagedOp> release(List<StagedOp> tail, EndPlatformHandoff.Tracker tracker) {
        if (held == null) return null;
        if (tracker == null || (!tail.isEmpty() && sameCohort(held.getLast(), tail.getFirst()))) {
            // An offer boundary (or a cancelled offer) must not split a source tick.
            restore(tail);
            return null;
        }
        ArrayList<StagedOp> released = null;
        while (!held.isEmpty()) {
            StagedOp first = held.getFirst();
            if (tracker.blocks(first.chunkKey(), first.sourceDomain(), first.sourceTick(), first.aligned())) break;
            if (released == null) released = new ArrayList<>();
            do {
                StagedOp op = held.removeFirst();
                if (op.entity() instanceof FallingBlockEntity block) {
                    tracker.track(op.chunkKey(), block, op.sourceDomain(), op.sourceTick(), first.aligned());
                }
                released.add(op);
            } while (!held.isEmpty() && sameCohort(first, held.getFirst()));
        }
        if (held.isEmpty()) held = null;
        return released;
    }
}
