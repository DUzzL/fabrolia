package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.orderid.ScoreboardCommandStateMixin;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.network.chat.Component;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.getStatic;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.setStatic;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A score read skips the command-state read side only on the thread that owns an ordinary held
 * all-island frame. Runs the production wrapper; the frame and lease are installed by reflection.
 */
@Isolated
class ExclusiveFenceScoreReadTest {

    private ReentrantReadWriteLock lock;

    @BeforeEach
    void cleanFenceState() throws Exception {
        assumeTrue(CommandState.ENABLED);
        lock = getStatic(CommandState.class, "LOCK");
        assertNull(get(IslandCommands.class, null, "ACTIVE_FENCE"), "no fence frame left by another test");
        assertNull(get(IslandCommands.class, null, "LEASE"), "no lease left by another test");
    }

    @AfterEach
    void clearFenceState() throws Exception {
        setStatic(IslandCommands.class, "LEASE", null);
        setStatic(IslandCommands.class, "ACTIVE_FENCE", null);
    }

    private static Class<?> nested(String name) throws ClassNotFoundException {
        return Class.forName(IslandCommands.class.getName() + "$" + name);
    }

    /** Installs a frame in {@code phase} as the active fence. */
    private static Object frame(Thread owner, IslandRegistry.PIsland except, boolean routedBatch, String phase)
            throws Exception {
        Constructor<?> constructor = nested("GlobalFenceFrame")
                .getDeclaredConstructor(Thread.class, IslandRegistry.PIsland.class, boolean.class);
        constructor.setAccessible(true);
        Object frame = constructor.newInstance(owner, except, routedBatch);
        phase(frame, phase);
        setStatic(IslandCommands.class, "ACTIVE_FENCE", frame);
        return frame;
    }

    private static void phase(Object frame, String phase) throws Exception {
        for (Object value : nested("GlobalFencePhase").getEnumConstants()) {
            if (((Enum<?>) value).name().equals(phase)) {
                set(frame.getClass(), frame, "phase", value);
                return;
            }
        }
        throw new AssertionError("no fence phase " + phase);
    }

    private static void openLease(Object frame) throws Exception {
        Constructor<?> constructor = nested("Lease").getDeclaredConstructor(
                IslandRegistry.PIsland.class, nested("GlobalFenceFrame"), Thread.class);
        constructor.setAccessible(true);
        setStatic(IslandCommands.class, "LEASE", constructor.newInstance(
                new IslandRegistry.PIsland(4301L, 0L), frame, Thread.currentThread()));
    }

    private static ReadOnlyScoreInfo read(ScoreHolder holder, Objective objective,
                                          Operation<ReadOnlyScoreInfo> original) throws Exception {
        Method wrapper = ScoreboardCommandStateMixin.class.getDeclaredMethod(
                "fabrolia$scoreInfoReadsCommandState", ScoreHolder.class, Objective.class, Operation.class);
        wrapper.setAccessible(true);
        try {
            return (ReadOnlyScoreInfo) wrapper.invoke(
                    new ScoreboardCommandStateMixin() {}, holder, objective, original);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException failure) throw failure;
            if (e.getCause() instanceof Error failure) throw failure;
            throw e;
        }
    }

    /** One wrapped read on this thread: the original runs once, with or without the read side. */
    private void assertRead(boolean locked, String why) throws Exception {
        int[] calls = {0};
        int[] holds = {-1};
        read(null, null, args -> {
            calls[0]++;
            holds[0] = lock.getReadHoldCount();
            return null;
        });
        assertEquals(1, calls[0], why);
        assertEquals(locked ? 1 : 0, holds[0], why);
        assertEquals(0, lock.getReadHoldCount(), why);
    }

    @Test
    void onlyTheOwnerOfAnOrdinaryHeldFrameReadsWithoutTheLock() throws Exception {
        assertRead(true, "no frame");
        Object frame = frame(Thread.currentThread(), null, false, "ACQUIRING");
        assertRead(true, "an acquiring frame is intent, not ownership");
        phase(frame, "HELD");
        assertRead(false, "the owner of a held ordinary frame");

        AtomicReference<Throwable> foreign = new AtomicReference<>();
        Thread other = new Thread(() -> {
            try {
                assertRead(true, "another thread cannot borrow the frame");
            } catch (Throwable failure) {
                foreign.set(failure);
            }
        });
        other.start();
        other.join();
        if (foreign.get() != null) throw new AssertionError(foreign.get());

        openLease(frame);
        assertRead(true, "the lessee runs inside the held frame");
        setStatic(IslandCommands.class, "LEASE", null);
        assertRead(false, "the same frame after its lease");
        phase(frame, "RELEASING");
        assertRead(true, "a releasing frame returns its claims");

        frame(Thread.currentThread(), null, true, "HELD");
        assertRead(true, "the routed batch's own frame can become a lease");
        frame(Thread.currentThread(), new IslandRegistry.PIsland(4302L, 0L), false, "HELD");
        assertRead(true, "a frame with a survivor is not all-island ownership");
    }

    @Test
    void everyReadOfOneWindowSeesTheCurrentScore() throws Exception {
        FunctionPlanFixture.bootstrap();
        Scoreboard board = new Scoreboard();
        Objective objective = board.addObjective("o", ObjectiveCriteria.DUMMY, Component.literal("o"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        ScoreHolder holder = ScoreHolder.forNameOnly("#h");
        Operation<ReadOnlyScoreInfo> vanilla = args -> {
            assertEquals(0, lock.getReadHoldCount());
            return board.getPlayerScoreInfo((ScoreHolder) args[0], (Objective) args[1]);
        };
        frame(Thread.currentThread(), null, false, "HELD");

        assertNull(read(holder, objective, vanilla));
        board.getOrCreatePlayerScore(holder, objective).set(1);
        assertEquals(1, read(holder, objective, vanilla).value(), "an absent score is not remembered");
        board.getOrCreatePlayerScore(holder, objective).set(2);
        assertEquals(2, read(holder, objective, vanilla).value());
        board.resetSinglePlayerScore(holder, objective);
        assertNull(read(holder, objective, vanilla), "a reset score is absent at once");
    }

    @Test
    void aFailingReadEscapesUnchangedOnBothPaths() throws Exception {
        IllegalStateException failure = new IllegalStateException("score read");
        Operation<ReadOnlyScoreInfo> failing = args -> {
            throw failure;
        };
        assertSame(failure, assertThrows(IllegalStateException.class, () -> read(null, null, failing)));
        assertEquals(0, lock.getReadHoldCount(), "the locked path releases the read side");
        frame(Thread.currentThread(), null, false, "HELD");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> read(null, null, failing)));
        assertEquals(0, lock.getReadHoldCount());
        assertRead(false, "the frame stays usable after the failure");
    }

    /** The lessee is the one writer that can run inside a held frame: the frame's owner waits for it. */
    @Test
    void aReadDuringALeaseWaitsForTheRunningWriter() throws Exception {
        openLease(frame(Thread.currentThread(), null, false, "HELD"));
        AtomicInteger score = new AtomicInteger();
        AtomicInteger seen = new AtomicInteger(-1);
        CountDownLatch writing = new CountDownLatch(1);
        Thread writer = new Thread(() -> {
            lock.writeLock().lock();
            try {
                score.set(1);
                writing.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!CommandState.lockQueued() && seen.get() < 0 && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                score.set(2);
            } finally {
                lock.writeLock().unlock();
            }
        }, "test-lessee-writer");
        writer.setDaemon(true);
        writer.start();
        assertTrue(writing.await(5, TimeUnit.SECONDS), "the writer never took the write side");
        read(null, null, args -> {
            seen.set(score.get());
            return null;
        });
        writer.join(TimeUnit.SECONDS.toMillis(5));
        assertFalse(writer.isAlive());
        assertEquals(2, seen.get(), "the read sees the whole write");
    }
}
