package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.util.function.LongUnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 26.4, owner question 9 (option A): the level-order wait runs on a scripted clock. A stall of
 * the waiter (a GC pause during a park) does not count against the budget, ordinary park oversleep
 * does, and the wall cap ends every wait.
 */
class CommandLevelOrderWaitTest {
    private static final long MS = 1_000_000L;
    private static final long US = 1_000L;
    private static final long BUDGET = 10 * MS;
    private static final long CAP = 100 * MS;
    private static final long STALL = 1 * MS;

    /** A clock that advances only when the waiter parks, by the step the script gives for that park. */
    private static final class ScriptedClock implements CommandLevelOrder.WaitClock {
        long now = 5_000 * MS;
        int parks;
        private final LongUnaryOperator step;

        ScriptedClock(LongUnaryOperator step) {
            this.step = step;
        }

        @Override
        public long nanoTime() {
            return now;
        }

        @Override
        public void park(long nanos) {
            now += step.applyAsLong(parks++);
        }
    }

    /** Each park sleeps 15 us; park number {@code at} instead returns after {@code pause}. */
    private static LongUnaryOperator pauseAt(int at, long pause) {
        return i -> i == at ? pause : 15 * US;
    }

    @Test
    void gcPauseInsideTheWaitIsExcluded() {
        // The other island needs 5 ms of running time; a 30 ms pause stops both after 1 ms.
        ScriptedClock clock = new ScriptedClock(pauseAt(66, 30 * MS));
        CommandLevelOrder.Wait wait = new CommandLevelOrder.Wait(clock, BUDGET, CAP, STALL);
        long doneAt = wait.start + 35 * MS;
        var outcome = wait.await(() -> clock.now < doneAt, () -> false);
        assertEquals(CommandLevelOrder.Outcome.DONE, outcome);
        assertEquals(1, wait.stalls);
        assertEquals(30 * MS - CommandLevelOrder.PARK_NANOS, wait.stallNanos);
        assertEquals(wait.stallNanos, wait.stallMaxNanos);
        assertTrue(wait.elapsed() >= 35 * MS, "the wait outlived the budget in wall time");
    }

    @Test
    void withoutTheExclusionTheSamePauseTimesOut() {
        // Control: the 26.4 p1 behaviour (every gap counts) on the same script.
        ScriptedClock clock = new ScriptedClock(pauseAt(66, 30 * MS));
        CommandLevelOrder.Wait wait = new CommandLevelOrder.Wait(clock, BUDGET, CAP, Long.MAX_VALUE);
        long doneAt = wait.start + 35 * MS;
        assertEquals(CommandLevelOrder.Outcome.TIMEOUT, wait.await(() -> clock.now < doneAt, () -> false));
        assertEquals(0, wait.stalls);
    }

    @Test
    void anIslandThatIsReallyLateStillTimesOutAtTheBudget() {
        ScriptedClock clock = new ScriptedClock(i -> 15 * US);
        CommandLevelOrder.Wait wait = new CommandLevelOrder.Wait(clock, BUDGET, CAP, STALL);
        long doneAt = wait.start + 15 * MS;
        assertEquals(CommandLevelOrder.Outcome.TIMEOUT, wait.await(() -> clock.now < doneAt, () -> false));
        assertEquals(0, wait.stalls);
        assertEquals(0, wait.stallNanos);
        long elapsed = wait.elapsed();
        assertTrue(elapsed > BUDGET && elapsed <= BUDGET + 15 * US, "elapsed " + elapsed);
    }

    @Test
    void ordinaryParkOversleepCountsAgainstTheBudget() {
        // 400 us per park is slow scheduling, not a stall: nothing is excluded, the budget holds.
        ScriptedClock clock = new ScriptedClock(i -> 400 * US);
        CommandLevelOrder.Wait wait = new CommandLevelOrder.Wait(clock, BUDGET, CAP, STALL);
        long doneAt = wait.start + 12 * MS;
        assertEquals(CommandLevelOrder.Outcome.TIMEOUT, wait.await(() -> clock.now < doneAt, () -> false));
        assertEquals(0, wait.stalls);
        assertTrue(wait.elapsed() <= BUDGET + 400 * US);
    }

    @Test
    void theWallCapEndsAWaitOfRepeatedStalls() {
        // Every park stalls 20 ms; the other island never completes.
        ScriptedClock clock = new ScriptedClock(i -> 20 * MS);
        CommandLevelOrder.Wait wait = new CommandLevelOrder.Wait(clock, BUDGET, CAP, STALL);
        assertEquals(CommandLevelOrder.Outcome.CAP_TIMEOUT, wait.await(() -> true, () -> false));
        long elapsed = wait.elapsed();
        assertTrue(elapsed > CAP && elapsed <= CAP + 20 * MS, "elapsed " + elapsed);
        assertEquals(6, wait.stalls);
    }

    @Test
    void aPauseLongerThanTheCapEndsAtTheCap() {
        ScriptedClock clock = new ScriptedClock(pauseAt(10, 150 * MS));
        CommandLevelOrder.Wait wait = new CommandLevelOrder.Wait(clock, BUDGET, CAP, STALL);
        long doneAt = wait.start + 160 * MS;
        assertEquals(CommandLevelOrder.Outcome.CAP_TIMEOUT, wait.await(() -> clock.now < doneAt, () -> false));
        assertEquals(1, wait.stalls);
    }

    @Test
    void aSkipEndsTheWaitAtOnce() {
        ScriptedClock clock = new ScriptedClock(i -> 15 * US);
        CommandLevelOrder.Wait wait = new CommandLevelOrder.Wait(clock, BUDGET, CAP, STALL);
        int[] checks = {0};
        assertEquals(CommandLevelOrder.Outcome.SKIPPED,
                wait.await(() -> true, () -> ++checks[0] > 3));
        assertEquals(3, clock.parks);
    }

    @Test
    void oneBudgetCoversEveryIslandOfTheUnit() {
        // The first other island takes 6 ms, the second 6 ms more: together they exceed the 10 ms.
        ScriptedClock clock = new ScriptedClock(i -> 15 * US);
        CommandLevelOrder.Wait wait = new CommandLevelOrder.Wait(clock, BUDGET, CAP, STALL);
        long firstDone = wait.start + 6 * MS;
        long secondDone = wait.start + 12 * MS;
        assertEquals(CommandLevelOrder.Outcome.DONE, wait.await(() -> clock.now < firstDone, () -> false));
        assertEquals(CommandLevelOrder.Outcome.TIMEOUT, wait.await(() -> clock.now < secondDone, () -> false));
    }

    @Test
    void aWaitThatIsNotNeededNeverParks() {
        ScriptedClock clock = new ScriptedClock(i -> 15 * US);
        CommandLevelOrder.Wait wait = new CommandLevelOrder.Wait(clock, BUDGET, CAP, STALL);
        assertEquals(CommandLevelOrder.Outcome.DONE, wait.await(() -> false, () -> true));
        assertEquals(0, clock.parks);
    }

    @Test
    void theDefaultsMatchTheDocumentedBounds() {
        assertEquals(10 * MS, CommandLevelOrder.WAIT_NANOS);
        assertEquals(1 * MS, CommandLevelOrder.STALL_NANOS);
        assertEquals(100 * MS, CommandLevelOrder.WALL_CAP_NANOS);
    }
}
