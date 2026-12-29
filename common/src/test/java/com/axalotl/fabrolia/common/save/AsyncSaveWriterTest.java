package com.axalotl.fabrolia.common.save;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class AsyncSaveWriterTest {

    /** Holds submitted drains until the test runs them (or never). */
    private static final class ManualExecutor implements Executor {
        final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();

        @Override
        public void execute(Runnable command) {
            tasks.add(command);
        }

        void runAll() {
            Runnable task;
            while ((task = tasks.poll()) != null) task.run();
        }
    }

    private static Path file(String name) {
        return Path.of("/save-writer-test", name);
    }

    @Test
    void jobsOfOneFileRunInSubmissionOrderAndNeverOverlap() {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            AsyncSaveWriter writer = new AsyncSaveWriter(4, failure -> {}, pool);
            int files = 4;
            int perFile = 300;
            List<List<Integer>> order = new ArrayList<>();
            List<AtomicInteger> inFlight = new ArrayList<>();
            AtomicInteger overlaps = new AtomicInteger();
            for (int f = 0; f < files; f++) {
                order.add(Collections.synchronizedList(new ArrayList<>()));
                inFlight.add(new AtomicInteger());
            }
            for (int i = 0; i < perFile; i++) {
                for (int f = 0; f < files; f++) {
                    int file = f;
                    int seq = i;
                    writer.submit(file("f" + f), () -> {
                        if (inFlight.get(file).incrementAndGet() != 1) overlaps.incrementAndGet();
                        LockSupport.parkNanos((seq * 7919L % 50) * 1_000L);
                        order.get(file).add(seq);
                        inFlight.get(file).decrementAndGet();
                    });
                }
            }
            writer.awaitAll();
            assertEquals(0, overlaps.get());
            for (int f = 0; f < files; f++) {
                List<Integer> seen = order.get(f);
                assertEquals(perFile, seen.size());
                for (int i = 0; i < perFile; i++) assertEquals(i, seen.get(i));
            }
            assertEquals(0, writer.pendingCount());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void differentFilesAreWrittenInParallel() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            AsyncSaveWriter writer = new AsyncSaveWriter(2, failure -> {}, pool);
            CountDownLatch bothRunning = new CountDownLatch(2);
            AtomicReference<Boolean> overlapped = new AtomicReference<>(true);
            for (String name : List.of("a", "b")) {
                writer.submit(file(name), () -> {
                    bothRunning.countDown();
                    if (!bothRunning.await(10, TimeUnit.SECONDS)) overlapped.set(false);
                });
            }
            writer.awaitAll();
            assertTrue(overlapped.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void waiterWritesItsOwnFileInsteadOfQueueingBehindAnotherFile() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch blockerStarted = new CountDownLatch(1);
        try {
            AsyncSaveWriter writer = new AsyncSaveWriter(1, failure -> {}, pool);
            AsyncSaveWriter.Ticket blocker = writer.submit(file("autosave-backlog"), () -> {
                blockerStarted.countDown();
                release.await();
            });
            assertTrue(blockerStarted.await(10, TimeUnit.SECONDS));
            AtomicReference<Thread> ranOn = new AtomicReference<>();
            AsyncSaveWriter.Ticket logout = writer.submit(file("leaving-player"),
                    () -> ranOn.set(Thread.currentThread()));
            writer.await(logout);
            assertSame(Thread.currentThread(), ranOn.get());
            release.countDown();
            writer.await(blocker);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void awaitCoversEarlierJobsOfTheSameFile() {
        ManualExecutor never = new ManualExecutor();
        AsyncSaveWriter writer = new AsyncSaveWriter(1, failure -> {}, never);
        List<String> written = new ArrayList<>();
        writer.submit(file("p"), () -> written.add("autosave"));
        writer.submit(file("other"), () -> written.add("other"));
        AsyncSaveWriter.Ticket logout = writer.submit(file("p"), () -> written.add("logout"));
        writer.await(logout);
        assertEquals(List.of("autosave", "logout"), written);
        writer.awaitAll();
        assertEquals(List.of("autosave", "logout", "other"), written);
        assertEquals(0, writer.pendingCount());
        // The queued pool drains find nothing left to do.
        never.runAll();
        assertEquals(3, written.size());
    }

    @Test
    void aSecondUnstartedWriteOfOneFileWritesTheFirstOneFirst() {
        ManualExecutor never = new ManualExecutor();
        AsyncSaveWriter writer = new AsyncSaveWriter(1, failure -> {}, never);
        List<String> written = new ArrayList<>();
        writer.submit(file("p"), () -> written.add("autosave 1"));
        writer.submit(file("other"), () -> written.add("other"));
        assertEquals(List.of(), written);
        writer.submit(file("p"), () -> written.add("autosave 2"));
        assertEquals(List.of("autosave 1"), written);
        assertEquals(2, writer.pendingCount());
        writer.awaitAll();
        assertEquals(List.of("autosave 1", "other", "autosave 2"), written);
    }

    @Test
    void readBarrierWritesQueuedJobsOfThatFileOnly() {
        ManualExecutor never = new ManualExecutor();
        AsyncSaveWriter writer = new AsyncSaveWriter(1, failure -> {}, never);
        List<String> written = new ArrayList<>();
        writer.submit(file("p"), () -> written.add("p"));
        writer.submit(file("other"), () -> written.add("other"));
        writer.awaitFile(file("p"));
        assertEquals(List.of("p"), written);
        writer.awaitFile(file("never-saved"));
        assertEquals(List.of("p"), written);
        writer.awaitAll();
    }

    @Test
    void escapedJobFailureIsFatalAndDoesNotStopLaterWrites() {
        ManualExecutor never = new ManualExecutor();
        List<Throwable> fatal = new ArrayList<>();
        AsyncSaveWriter writer = new AsyncSaveWriter(1, fatal::add, never);
        IllegalStateException boom = new IllegalStateException("encode failed");
        AsyncSaveWriter.Ticket failed = writer.submit(file("p"), () -> { throw boom; });
        List<String> written = new ArrayList<>();
        AsyncSaveWriter.Ticket next = writer.submit(file("p"), () -> written.add("next"));
        assertSame(boom, assertThrows(IllegalStateException.class, () -> writer.await(failed)));
        assertEquals(List.of(boom), fatal);
        writer.await(next);
        assertEquals(List.of("next"), written);
        assertFalse(fatal.size() > 1);
    }

    @Test
    void shutdownWaitsForTheFailedWriteToPublishItsFailure() throws Exception {
        ManualExecutor executor = new ManualExecutor();
        CountDownLatch publishing = new CountDownLatch(1);
        CountDownLatch publish = new CountDownLatch(1);
        AtomicReference<Throwable> reported = new AtomicReference<>();
        AsyncSaveWriter writer = new AsyncSaveWriter(1, failure -> {
            publishing.countDown();
            try {
                if (!publish.await(10, TimeUnit.SECONDS)) throw new AssertionError("publication not released");
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
            reported.set(failure);
        }, executor);
        var boom = new IllegalStateException("encode failed");
        writer.submit(file("p"), () -> { throw boom; });
        Thread writing = Thread.ofPlatform().daemon().start(executor::runAll);
        var shutdown = new FutureTask<>(() -> {
            var failure = assertThrows(IllegalStateException.class, writer::awaitAll);
            assertSame(failure, reported.get(), "shutdown observed an unpublished failure");
            return failure;
        });
        Thread stopping = Thread.ofPlatform().daemon().unstarted(shutdown);
        try {
            assertTrue(publishing.await(5, TimeUnit.SECONDS));
            stopping.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!shutdown.isDone() && stopping.getState() != Thread.State.TIMED_WAITING
                    && System.nanoTime() < deadline) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            assertFalse(shutdown.isDone(), "shutdown completed while the writer still owed fatal publication");
            assertEquals(Thread.State.TIMED_WAITING, stopping.getState(), "shutdown did not reach the barrier");
        } finally {
            publish.countDown();
            writing.join(5_000);
            stopping.join(5_000);
        }
        assertSame(boom, shutdown.get(5, TimeUnit.SECONDS));
    }

    @Test
    void awaitAllReportsAFailureOfAnyAwaitedFile() {
        ManualExecutor never = new ManualExecutor();
        AsyncSaveWriter writer = new AsyncSaveWriter(1, failure -> {}, never);
        writer.submit(file("ok"), () -> {});
        writer.submit(file("bad"), () -> { throw new IllegalArgumentException("bad"); });
        assertThrows(IllegalArgumentException.class, writer::awaitAll);
        assertEquals(0, writer.pendingCount());
    }

    @Test
    void durabilityScopes() {
        ManualExecutor never = new ManualExecutor();
        AsyncSaveWriter writer = new AsyncSaveWriter(1, failure -> {}, never);
        List<String> written = new ArrayList<>();

        // Outside any scope a save is on disk before afterSubmit returns (vanilla).
        SaveDurability.afterSubmit(writer, writer.submit(file("p"), () -> written.add("plain")));
        assertEquals(List.of("plain"), written);

        // saveAll/autosave: returns after the snapshot; the flush barrier writes it.
        SaveDurability.runDeferred(() -> SaveDurability.afterSubmit(writer,
                writer.submit(file("p"), () -> written.add("autosave"))));
        assertEquals(List.of("plain"), written);
        writer.awaitAll();
        assertEquals(List.of("plain", "autosave"), written);

        // A logout batch writes when awaited (after the owner claim is released).
        SaveDurability.Batch logout = SaveDurability.openBatch(true);
        try {
            SaveDurability.afterSubmit(writer, writer.submit(file("p"), () -> written.add("logout")));
            assertEquals(2, written.size());
        } finally {
            logout.close();
        }
        logout.awaitDurable();
        assertEquals(List.of("plain", "autosave", "logout"), written);

        // A batch opened inside saveAll does not wait.
        SaveDurability.runDeferred(() -> {
            SaveDurability.Batch inSaveAll = SaveDurability.openBatch(false);
            try {
                SaveDurability.afterSubmit(writer, writer.submit(file("p"), () -> written.add("saveAll")));
            } finally {
                inSaveAll.close();
            }
            inSaveAll.awaitDurable();
        });
        assertEquals(3, written.size());
        writer.awaitAll();
        assertEquals(List.of("plain", "autosave", "logout", "saveAll"), written);
    }
}
