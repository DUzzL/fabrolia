package com.axalotl.fabrolia.common.compat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SharedTurnTest {

    @Test
    void oneThreadAtATimeHasItsTurn() throws Exception {
        SharedTurn turn = new SharedTurn(TimeUnit.SECONDS.toNanos(30));
        int[] count = new int[1];
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread thread = new Thread(() -> {
                for (int round = 0; round < 2_000; round++) {
                    turn.take(1);
                    turn.take(1);
                    count[0]++;
                    turn.leave();
                    count[0]++;
                    turn.leave();
                }
            });
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) thread.join();
        assertEquals(16_000, count[0]);
    }

    @Test
    void whoGivesWayGoesOnAfterThoseWhoWaited() throws Exception {
        SharedTurn turn = new SharedTurn(TimeUnit.SECONDS.toNanos(30));
        List<String> order = new CopyOnWriteArrayList<>();
        turn.take(3);
        turn.letOthersGo();
        assertTrue(turn.heldByCurrentThread(), "nobody waits");
        Thread other = new Thread(() -> {
            turn.take(1);
            order.add("other");
            turn.leave();
        });
        other.start();
        while (other.getState() != Thread.State.TIMED_WAITING) Thread.onSpinWait();
        turn.letOthersGo();
        order.add("first");
        assertEquals(3, turn.leaveAll(), "its turn is as deep as before");
        other.join();
        assertEquals(List.of("other", "first"), order);
        assertEquals(0, turn.leaveAll());
        turn.take(0);
        assertFalse(turn.heldByCurrentThread());
    }

    @Test
    void nobodyWaitsForEver() throws Exception {
        SharedTurn turn = new SharedTurn(TimeUnit.MILLISECONDS.toNanos(20));
        CountDownLatch taken = new CountDownLatch(1);
        CountDownLatch over = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            turn.take(1);
            taken.countDown();
            try {
                over.await();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
            turn.leave();
        });
        holder.start();
        taken.await();
        for (int depth = 1; depth < 3; depth++) {
            turn.take(depth);
            assertFalse(turn.heldByCurrentThread());
            turn.leave(); // nothing to give back
        }
        over.countDown();
        holder.join();
        turn.take(1);
        assertTrue(turn.heldByCurrentThread());
        turn.leave();
        assertFalse(turn.heldByCurrentThread());
    }

    @Test
    void anInterruptStaysSet() throws Exception {
        SharedTurn turn = new SharedTurn(TimeUnit.SECONDS.toNanos(30));
        boolean[] interrupted = new boolean[1];
        Thread thread = new Thread(() -> {
            Thread.currentThread().interrupt();
            turn.take(1);
            interrupted[0] = Thread.currentThread().isInterrupted();
            turn.leave();
        });
        thread.start();
        thread.join(5_000L);
        assertTrue(interrupted[0]);
    }
}
