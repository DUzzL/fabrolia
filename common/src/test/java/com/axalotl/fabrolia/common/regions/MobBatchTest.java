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
        turn.contact.include(new AABB(x - .45, 0, -.45, x + .45, 1, .45), Vec3.ZERO, 0, 0);
        return turn;
    }

    @Test void aBridgingCowJoinsTwoGroupsAndReceivesBothPushesBeforeItMoves() {
        var turns = new MobTurn[]{cow(.85), cow(10), cow(-.85), cow(0)};
        var plan = new MobContacts();
        plan.plan(turns, turns.length);
        var impulses = new ArrayList<Integer>();
        var scene = new Scene() {
            @Override public MobContacts contacts() { return plan; }
            @Override public void run(int index, Consumer<String> gate) {
                if (index == 3) turns[index].contact.apply();
                else turns[3].contact.receive(turns[index].contact, () -> impulses.add(index));
            }
        };
        new MobBatch(scene, SPARES, turns.length).finish(null);
        assertEquals(List.of(0, 2), impulses);
    }

    @Test void independentEndsOfALargeHerdPushInRankOrderAcrossAWordBoundary() throws Exception {
        var turns = new MobTurn[66];
        for (int i = 0; i < 64; i++) turns[i] = cow(-.85 - i * .82);
        turns[64] = cow(.85);
        turns[65] = cow(0);
        var plan = new MobContacts();
        plan.plan(turns, turns.length);
        var right = new CountDownLatch(1);
        var pushes = new ArrayList<Integer>();
        var scene = new Scene() {
            @Override public MobContacts contacts() { return plan; }
            @Override public void run(int index, Consumer<String> gate) {
                if (index == 0) {
                    try {
                        assertTrue(right.await(3, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                }
                if (index == 0 || index == 64) {
                    turns[65].contact.receive(turns[index].contact, () -> pushes.add(index));
                    if (index == 64) right.countDown();
                } else if (index == 65) {
                    turns[65].contact.apply();
                }
            }
        };
        var batch = new MobBatch(scene, SPARES, turns.length);
        var helper = Thread.ofPlatform().daemon().start(batch::help);
        batch.finish(null);
        helper.join(3000);
        assertFalse(helper.isAlive());
        assertEquals(List.of(0, 64), pushes);
    }

    @Test void aStoppedFrontHoldsItsDescendantsButNotTheOtherEndOfTheHerd() {
        var turns = new MobTurn[66];
        for (int i = 0; i < 64; i++) turns[i] = cow(-.85 - i * .82);
        turns[64] = cow(.85);
        turns[65] = cow(0);
        var plan = new MobContacts();
        plan.plan(turns, turns.length);
        var scene = new Scene() {
            @Override public MobContacts contacts() { return plan; }
            @Override public void run(int index, Consumer<String> gate) {
                if (index == 0) gate.accept("hurt");
                else assertEquals(64, index);
            }
            @Override public void apply(int index, String reason) {
                assertEquals(index != 0 && index != 64, turns[index].contact.blocked());
                if (reason != null) history.add(reason + index);
            }
        };
        new MobBatch(scene, SPARES, turns.length).finish(null);
        assertEquals(List.of("hurt0"), scene.history);
    }

    @Test void aGateHoldsOnlyItsContactChainAndDoesNotResumeAtItsQueueIndex() {
        var turns = new MobTurn[]{cow(-.93), cow(10), cow(0), cow(1.01)};
        var plan = new MobContacts();
        plan.plan(turns, turns.length);
        // The first push extends the second cow's sweep far enough to reach the third.
        assertTrue(turns[3].contact.follows(turns[2].contact));
        var scene = new Scene() {
            @Override public MobContacts contacts() { return plan; }
            @Override public void run(int index, Consumer<String> gate) {
                if (index == 3) fail("the third cow moved before its stopped predecessor");
                if (index == 1 || index == 2) {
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
        assertEquals(List.of("effects0", "effects1", "resume1", "effects2", "resume2", "move3"), scene.history);
    }

    @Test void aHeldTurnAndOneThatChangedItsSectionLeaveTheirContactsToTheOwner() {
        for (int herd : new int[]{3, 70}) {
            // Two rows: the first starts with a held boat, the second with a cow that changes its section.
            var turns = new MobTurn[2 * herd];
            for (int i = 0; i < herd; i++) {
                turns[i] = cow(i * .85);
                turns[herd + i] = cow(1000 + i * .85);
            }
            turns[0].contact.hold();
            var plan = new MobContacts();
            plan.plan(turns, turns.length);
            var ran = new ArrayList<Integer>();
            var ordered = new ArrayList<Integer>();
            var scene = new Scene() {
                @Override public MobContacts contacts() { return plan; }
                @Override public void run(int index, Consumer<String> gate) { ran.add(index); }
                @Override public boolean settled(int index) { return index != herd; }
                @Override public void apply(int index, String reason) {
                    if (turns[index].contact.blocked()) ordered.add(index);
                }
            };
            new MobBatch(scene, SPARES, turns.length).finish(null);
            assertEquals(List.of(herd), ran);
            assertEquals(turns.length - 1, ordered.size());
            assertEquals(ordered.stream().sorted().toList(), ordered);
        }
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
