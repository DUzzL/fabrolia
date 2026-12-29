package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MobBatchTest {
    private static final Executor SPARES = r -> Thread.ofPlatform().daemon().start(r);

    private abstract static class Scene implements MobBatch.Turns {
        final List<String> history = new ArrayList<>();
        @Override public void apply(int index, String reason) { history.add("effects" + index); }
    }

    @Test void stoppedStackKeepsItsOwnerAndFinishesAfterTheLastReader() {
        var scene = new Scene() {
            int finished;
            @Override public void run(int index, Consumer<String> gate) {
                if (index == 1) { finished++; return; }
                Thread carrier = Thread.currentThread();
                gate.accept("hurt");
                assertSame(carrier, Thread.currentThread());
                assertEquals(1, finished);
                history.add("resume" + index);
            }
        };
        new MobBatch(scene, SPARES, 3).finish(null);
        assertEquals(List.of("effects0", "resume0", "effects1", "effects2", "resume2"), scene.history);
    }

    @Test void higherSliceStoppingFirstDoesNotChangePublicationOrder() throws Exception {
        var late = new CountDownLatch(1);
        var scene = new Scene() {
            @Override public void run(int index, Consumer<String> gate) {
                if (index == 0) {
                    try {
                        if (!late.await(3, TimeUnit.SECONDS)) throw new AssertionError("higher slice never entered");
                    } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                }
                if (index == 8) late.countDown();
                if (index != 2) gate.accept("plate");
            }
        };
        var batch = new MobBatch(scene, SPARES, 12);
        var helper = Thread.ofPlatform().daemon().start(batch::help);
        batch.finish(null);
        helper.join(3000);
        assertFalse(helper.isAlive());
        assertEquals(List.of("effects0", "effects1", "effects2", "effects3", "effects4", "effects5",
                "effects6", "effects7", "effects8", "effects9", "effects10", "effects11"), scene.history);
    }

    private static MobTurn cow(double x) {
        var turn = new MobTurn();
        turn.contact.include(new AABB(x - .45, 0, -.45, x + .45, 1, .45), Vec3.ZERO, 0);
        return turn;
    }

    @Test void twoIndependentPushersFeedOneMoveInListOrderEvenWhenTheSecondFinishesFirst() throws Exception {
        var turns = new MobTurn[10];
        for (int i = 1; i < 8; i++) turns[i] = cow(i * 10);
        turns[0] = cow(.85);
        turns[8] = cow(-.85);
        turns[9] = cow(0);
        var plan = new MobContacts();
        plan.plan(turns, turns.length);
        var second = new CountDownLatch(1);
        var impulses = new ArrayList<Integer>();
        var scene = new Scene() {
            @Override public MobContacts contacts() { return plan; }
            @Override public void run(int index, Consumer<String> gate) {
                if (index == 0) {
                    try {
                        assertTrue(second.await(3, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                }
                if (index == 0 || index == 8) {
                    turns[9].contact.receive(turns[index].contact, () -> impulses.add(index));
                    if (index == 8) second.countDown();
                } else if (index == 9) {
                    turns[index].contact.apply();
                    assertEquals(List.of(0, 8), impulses);
                }
            }
        };
        var batch = new MobBatch(scene, SPARES, turns.length);
        var helper = Thread.ofPlatform().daemon().start(batch::help);
        batch.finish(null);
        helper.join(3000);
        assertFalse(helper.isAlive());
        assertEquals(List.of(0, 8), impulses);
    }

    @Test void aGateHoldsOnlyItsContactChainAndDoesNotResumeAtItsQueueIndex() {
        var turns = new MobTurn[]{cow(-.93), cow(0), cow(1.01), cow(10)};
        var plan = new MobContacts();
        plan.plan(turns, turns.length);
        // The first push extends the second cow's sweep far enough to reach the third.
        assertTrue(turns[2].contact.follows(turns[1].contact));
        var scene = new Scene() {
            @Override public MobContacts contacts() { return plan; }
            @Override public void run(int index, Consumer<String> gate) {
                if (index == 2) fail("the third cow moved before its stopped predecessor");
                if (index == 1 || index == 3) {
                    gate.accept("hurt");
                    history.add("resume" + index);
                }
            }
            @Override public void apply(int index, String reason) {
                if (turns[index].contact.blocked()) history.add("move" + index);
                else super.apply(index, reason);
            }
        };
        new MobBatch(scene, SPARES, turns.length).finish(null);
        assertEquals(List.of("effects0", "effects1", "resume1", "move2", "effects3", "resume3"), scene.history);
    }

    @Test void exceptionUnwindsOtherStoppedStacksBeforeReturning() {
        var failure = new IllegalStateException("damage event");
        var scene = new Scene() {
            @Override public void run(int index, Consumer<String> gate) {
                try {
                    gate.accept("hurt");
                    if (index == 0) throw failure;
                    history.add("unsafe");
                } finally { history.add("exit" + index); }
            }
        };
        assertSame(failure, assertThrows(IllegalStateException.class, () -> new MobBatch(scene, SPARES, 3).finish(null)));
        assertEquals(List.of("effects0", "exit0", "exit1", "exit2"), scene.history);
    }

    @Test void aSecondGateDuringFailureUnwindCannotRearmAStoppedStack() throws Exception {
        var failure = new IllegalStateException("listener");
        var scene = new Scene() {
            @Override public void run(int index, Consumer<String> gate) {
                try { gate.accept("hurt"); }
                finally { gate.accept("remove"); }
            }
            @Override public void apply(int index, String reason) { throw failure; }
        };
        var outcome = new java.util.concurrent.FutureTask<>(() ->
                assertThrows(IllegalStateException.class, () -> new MobBatch(scene, SPARES, 1).finish(null)));
        SPARES.execute(outcome);
        assertSame(failure, outcome.get(3, TimeUnit.SECONDS));
    }

    @Test void rejectedSpareReleasesItsParentAndPropagates() {
        var failure = new RejectedExecutionException();
        var scene = new Scene() {
            @Override public void run(int index, Consumer<String> gate) {
                try { gate.accept("pickup"); } finally { history.add("exit" + index); }
            }
        };
        var issued = new java.util.concurrent.atomic.AtomicBoolean();
        var batch = new MobBatch(scene, r -> {
            if (issued.getAndSet(true)) throw failure;
            SPARES.execute(r);
        }, 2);
        assertSame(failure, assertThrows(RejectedExecutionException.class, () -> batch.finish(null)));
        assertEquals(List.of("exit0"), scene.history);
    }

    @Test void failedEffectReleasesAlreadySuspendedTurnsWithoutPerformingTheirActs() {
        var failure = new IllegalStateException("listener");
        var scene = new Scene() {
            @Override public void run(int index, Consumer<String> gate) {
                try {
                    gate.accept("block");
                    history.add("unsafe");
                } finally {
                    history.add("exit" + index);
                }
            }

            @Override public void apply(int index, String reason) { throw failure; }
        };
        assertSame(failure, assertThrows(IllegalStateException.class, () -> new MobBatch(scene, SPARES, 2).finish(null)));
        assertEquals(List.of("exit0", "exit1"), scene.history);
    }
}
