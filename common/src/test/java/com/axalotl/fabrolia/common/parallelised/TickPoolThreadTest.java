package com.axalotl.fabrolia.common.parallelised;

import com.axalotl.fabrolia.common.ParallelProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;

import static org.junit.jupiter.api.Assertions.assertSame;

@Isolated("replaces the shared tick pool")
class TickPoolThreadTest {

    /** NeoForge's EffectiveSide takes every thread outside the server thread's group for the client. */
    @Test
    void poolThreadsBelongToTheServerThreadsGroup() throws Exception {
        ExecutorService before = ParallelProcessor.executor;
        ParallelProcessor.setupThreadPool(1);
        ExecutorService pool = ParallelProcessor.executor;
        try {
            ThreadGroup server = new ThreadGroup("server side");
            FutureTask<ThreadGroup> firstTask = new FutureTask<>(
                    () -> pool.submit(() -> Thread.currentThread().getThreadGroup()).get());
            new Thread(server, firstTask, "server thread").start();
            assertSame(server, firstTask.get());
        } finally {
            ParallelProcessor.executor = before;
            pool.shutdownNow();
        }
    }
}
