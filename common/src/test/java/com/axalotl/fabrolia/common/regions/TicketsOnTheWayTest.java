package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tickets that islands leave to Main, and Main's own changes of the same tickets. */
final class TicketsOnTheWayTest {

    private static final Object HERE = new TicketsOnTheWay.Key("loader", 7L, 31);
    private static final Object THERE = new TicketsOnTheWay.Key("loader", 8L, 31);

    private final TicketsOnTheWay tickets = new TicketsOnTheWay();
    private final ArrayDeque<Runnable> queue = new ArrayDeque<>();
    private final List<String> done = new ArrayList<>();

    @Test
    void mainMakesTheChangesOfTheIslandsFirst() {
        island(HERE, "renewed");
        island(THERE, "elsewhere");
        main(HERE, "broken");
        assertEquals(List.of("renewed", "broken"), done, "another chunk's tickets wait for their turn");
        main(HERE, "placed");
        island(HERE, "renewed again");
        run();
        assertEquals(List.of("renewed", "broken", "placed", "renewed again", "elsewhere"), done,
                "the first task had nothing left to do and took the next change of its ticket");
    }

    /** The island's task enters the route of Main again. The later removal must not come before it. */
    @Test
    void aChangeFromTheQueueLeavesTheLaterOnesWaiting() {
        island(HERE, "load");
        island(HERE, "removed");
        queue.poll().run();
        assertEquals(List.of("load"), done);
        run();
        assertEquals(List.of("load", "removed"), done);
    }

    /** What the change of one ticket does to another one. */
    @Test
    void aChangeInsideAChangeSettlesItsOwnTicket() {
        queue.add(tickets.handOver(HERE, () -> {
            main(THERE, "inner");
            main(HERE, "outer");
        }));
        island(THERE, "earlier");
        island(HERE, "later");
        queue.poll().run();
        assertEquals(List.of("earlier", "inner", "outer"), done);
        run();
        assertEquals(List.of("earlier", "inner", "outer", "later"), done);
    }

    /** A command block's drain leaves out tasks of other islands. */
    @Test
    void tasksFromTheMiddleOfTheQueueKeepTheOrder() {
        island(HERE, "first");
        island(HERE, "second");
        queue.pollLast().run();
        assertEquals(List.of("first"), done);
        run();
        assertEquals(List.of("first", "second"), done);
    }

    @Test
    void aFailedChangeIsNotOnTheWayAnyMore() {
        Runnable change = tickets.handOver(HERE, () -> {
            throw new IllegalStateException("refused");
        });
        assertThrows(IllegalStateException.class, change::run);
        island(HERE, "next");
        main(HERE, "own");
        assertEquals(List.of("next", "own"), done, "the failure ended the change");
    }

    @Test
    void claimWaitServicesTicketsInOrderWithoutRunningOtherMainWork() {
        RegionWorkerPool pool = new RegionWorkerPool(1);
        TestUnsafe.setBooleanUnchecked(RegionWorkerPool.class, pool, "running", true);
        TestUnsafe.setBooleanUnchecked(RegionWorkerPool.class, pool, "accepting", true);
        try {
            assertTrue(pool.enqueueGlobalMainOnly(tickets.handOver(HERE, () -> main(HERE, "add"))));
            assertTrue(pool.stealOne(true));
            assertTrue(pool.enqueueGlobalMainOnly(() -> done.add("other Main work")));
            assertTrue(pool.enqueueGlobalMainOnly(tickets.handOver(HERE, () -> main(HERE, "load"))));
            assertTrue(pool.enqueueGlobalMainOnly(tickets.handOver(THERE, () -> main(THERE, "elsewhere"))));
            assertTrue(pool.enqueueGlobalMainOnly(tickets.handOver(HERE, () -> main(HERE, "remove"))));

            assertTrue(pool.pollMainTicketRequest());
            assertEquals(List.of("add", "load"), done);
            assertTrue(pool.pollMainTicketRequest());
            assertTrue(pool.pollMainTicketRequest());
            assertFalse(pool.pollMainTicketRequest());
            assertEquals(List.of("add", "load", "elsewhere", "remove"), done);

            pool.drainMainSafeAll(true);
            assertEquals(List.of("add", "load", "elsewhere", "remove", "other Main work"), done);
        } finally {
            pool.stop(() -> pool.drainMainSafeAll(true));
        }
    }

    private void run() {
        while (!queue.isEmpty()) queue.poll().run();
    }

    private void island(Object ticket, String change) {
        queue.add(tickets.handOver(ticket, () -> main(ticket, change)));
    }

    /** The route of {@code WorkerTicketRouteMixin} on Main. */
    private void main(Object ticket, String change) {
        tickets.settle(ticket);
        done.add(change);
    }
}
