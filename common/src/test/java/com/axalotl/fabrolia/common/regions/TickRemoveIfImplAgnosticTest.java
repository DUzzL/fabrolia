package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import net.caffeinemc.mods.lithium.common.world.scheduler.OrderedTickQueue;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Area removal and selective inspection must both handle partially polled queues. */
class TickRemoveIfImplAgnosticTest {

    private static ScheduledTick<String> tick(String type, int x, long trigger, long subTick) {
        return new ScheduledTick<>(type, new BlockPos(x, 64, 0), trigger, TickPriority.NORMAL, subTick);
    }

    @Test
    void lithiumAreaRemovalOnlyVisitsSurvivingEntriesAfterPartialPoll() {
        var q = new OrderedTickQueue<String>();
        q.offer(tick("a", 0, 100, 0));
        q.offer(tick("b", 1, 100, 1));
        q.offer(tick("c", 2, 100, 2));
        q.sort();
        assertEquals("a", q.poll().type());
        var visited = new ArrayList<String>();
        assertTrue(q.removeIf(t -> {
            visited.add(t.type());
            return t.pos().getX() == 1;
        }));
        assertEquals(List.of("b", "c"), visited);
        assertEquals("c", q.poll().type());
        assertTrue(q.isEmpty());
    }

    /** drainRemoveIf on a REAL vanilla container in the partially-polled
     *  state: removes by predicate, keeps survivors, dedup set stays
     *  consistent (same pos+type re-schedules cleanly). */
    @Test
    void drainRemoveIfSurvivesPartialPollAndKeepsDedupConsistent() {
        LevelChunkTicks<String> c = new LevelChunkTicks<>();
        c.schedule(tick("a", 0, 100, 0));
        c.schedule(tick("b", 1, 100, 1));
        c.schedule(tick("c", 2, 200, 2));
        c.schedule(tick("d", 3, 200, 3));
        assertEquals("a", c.poll().type()); // the crashed state: mid-drain container

        int removed = TickDomains.drainRemoveIf(c, t -> t.type().equals("c"));
        assertEquals(1, removed);
        assertEquals(2, c.count(), "b and d survive");

        // dedup consistency: the removed (pos, type) can be scheduled again
        c.schedule(tick("c", 2, 300, 9));
        assertEquals(3, c.count(), "removed tick's dedup slot must be free again");

        List<String> order = new ArrayList<>();
        for (ScheduledTick<String> t; (t = c.poll()) != null; ) order.add(t.type());
        assertEquals(List.of("b", "d", "c"), order, "trigger/subTick order preserved");
    }

    /** shiftAll on a partially-polled container: survivors shifted by delta,
     *  order preserved, nothing lost or duplicated — the exact rebase that
     *  crashed through Lithium's removeIf. */
    @Test
    void shiftAllSurvivesPartialPoll() {
        LevelChunkTicks<String> c = new LevelChunkTicks<>();
        c.schedule(tick("a", 0, 100, 0));
        c.schedule(tick("b", 1, 150, 1));
        c.schedule(tick("c", 2, 200, 2));
        c.poll(); // partial

        int moved = TickDomains.shiftAll(c, 1000);
        assertEquals(2, moved);
        ScheduledTick<String> first = c.poll();
        ScheduledTick<String> second = c.poll();
        assertNull(c.poll());
        assertEquals("b", first.type());
        assertEquals(1150, first.triggerTick());
        assertEquals(1, first.subTickOrder(), "subTickOrder preserved exactly");
        assertEquals("c", second.type());
        assertEquals(1200, second.triggerTick());
    }

    /** Task #37b (2026-07-29 01:35 regression, 'Failed to load chunk'):
     *  Lithium's poll() Overwrite dereferences its nextTickQueue field and
     *  NPEs on an EMPTY container — their contract is peek-first (peek IS
     *  null-safe). A PACKED (deserialized, not yet unpacked) Lithium
     *  container reports count()>0 while the live queues are empty, so the
     *  count()>0 gate does not protect the drain. This emulation mirrors
     *  that exact contract: the drain must peek-guard and no-op, preserving
     *  the audit15 'packed state stays untouched' invariant. */
    static final class LithiumContractChunkTicks<T> extends LevelChunkTicks<T> {
        boolean emulatePacked;

        @Override public ScheduledTick<T> poll() {
            if (super.peek() == null) {
                throw new NullPointerException(
                        "emulated Lithium poll(): this.nextTickQueue is null");
            }
            return super.poll();
        }

        @Override public int count() {
            return emulatePacked ? 3 : super.count();
        }
    }

    @Test
    void drainAndShiftPeekGuardTheLithiumEmptyPollContract() {
        LithiumContractChunkTicks<String> packed = new LithiumContractChunkTicks<>();
        packed.emulatePacked = true; // count()>0, live queue empty — the crash state
        assertEquals(0, TickDomains.drainRemoveIf(packed, t -> true),
                "packed container must be a NO-OP, not an NPE");
        assertEquals(0, TickDomains.shiftAll(packed, 1000),
                "packed container rebase must retag-only, live queue untouched");

        LithiumContractChunkTicks<String> live = new LithiumContractChunkTicks<>();
        live.schedule(tick("a", 0, 100, 0));
        live.schedule(tick("b", 1, 200, 1));
        assertEquals(2, TickDomains.shiftAll(live, 50),
                "live entries still drain fully through the peek guard");
        assertEquals(150, live.poll().triggerTick());
        assertEquals(250, live.poll().triggerTick());
    }

    @Test
    void removingJustOneAcceptedDuplicateKeepsTheOtherKeyReserved() {
        // Vanilla unpack restores already accepted ticks without admission dedup.
        var first = tick("a", 1, 20, 0).toSavedTick(0L);
        var later = tick("a", 1, 30, 1).toSavedTick(0L);
        var c = new LevelChunkTicks<>(List.of(first, later));
        c.unpack(0L);
        assertEquals(2, c.count());
        assertEquals(1, TickDomains.drainRemoveIf(c, t -> t.triggerTick() == 20));
        c.schedule(tick("a", 1, 25, 2));
        assertEquals(later, c.poll().toSavedTick(0L));
        assertNull(c.peek());
    }
}
