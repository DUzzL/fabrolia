package com.axalotl.fabrolia.common.regions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * Off-main chunk-bridge wait loop for {@code ServerChunkCacheMixin}.
 *
 * <p>{@code load=false} lookups may legally return {@code null}, so their wait is bounded by
 * {@link #SOFT_NULL_BUDGET_NS} to prevent a stranded future (e.g. ticket churn under C2ME) from
 * wedging the entity barrier. {@code load=true} waits on the original future and reports stalls
 * periodically without submitting a second ticket or schedule.
 */
public final class ChunkBridgeWait {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-ChunkBridge");

    /** {@code load=false} wait budget before returning a vanilla-legal {@code null} (4 game ticks). */
    static final long SOFT_NULL_BUDGET_NS = 200_000_000L;

    /** {@code load=true} forensic report cadence (observation only, never a retry timer). */
    static final long STALL_REPORT_INTERVAL_NS = 5_000_000_000L;

    private static final long INITIAL_PARK_NS = 50_000L;
    private static final long MAX_PARK_NS = 1_000_000L;

    // Aggregate load=false give-ups per window to avoid log floods during slow worldgen.
    private static final long GIVEUP_SUMMARY_WINDOW_NS = 5_000_000_000L;
    private static final AtomicLong GIVEUPS = new AtomicLong();
    private static final AtomicLong GIVEUP_FLUSH_AT = new AtomicLong();
    private static volatile String LAST_GIVEUP_POS = "";

    private static final long STALL_STACK_INTERVAL_NS = 60_000_000_000L;
    private static final AtomicLong LAST_STALL_STACK_AT = new AtomicLong();

    private static void logGiveUp(long waitedNs, String pos) {
        GIVEUPS.incrementAndGet();
        LAST_GIVEUP_POS = pos;
        long now = System.nanoTime();
        long flushAt = GIVEUP_FLUSH_AT.get();
        if (now - flushAt < GIVEUP_SUMMARY_WINDOW_NS
                || !GIVEUP_FLUSH_AT.compareAndSet(flushAt, now)) {
            LOGGER.debug("[fabrolia] load=false chunk bridge gave up after {}ms at {} — vanilla null",
                    waitedNs / 1_000_000, pos);
            return;
        }
        long total = GIVEUPS.getAndSet(0);
        LOGGER.warn("[fabrolia] load=false chunk bridge answered vanilla null for {} lookups "
                        + "in the last {}s (latest {}) — worldgen slower than the {}ms budget "
                        + "under load, or a chunk-system strand; per-event detail at DEBUG",
                total, GIVEUP_SUMMARY_WINDOW_NS / 1_000_000_000, LAST_GIVEUP_POS,
                SOFT_NULL_BUDGET_NS / 1_000_000);
    }

    private ChunkBridgeWait() {}

    public sealed interface Result<T, C> {
        record Done<T, C>(CompletableFuture<T> future) implements Result<T, C> {}
        record Ready<T, C>(C chunk) implements Result<T, C> {}
        record GiveUpNull<T, C>() implements Result<T, C> {}
    }

    /**
     * Waits for {@code initial} while polling lock-free {@code probe}. On repeated {@code load=true}
     * stalls, runs {@code loadStallInspector} to detect and fail-stop stranded holders (e.g. C2ME
     * {@code FLAG_BROKEN}).
     */
    public static <T, C> Result<T, C> await(CompletableFuture<T> initial,
                                            Supplier<C> probe,
                                            boolean loadOrGenerate,
                                            Supplier<String> posDescription,
                                            Runnable loadStallInspector) {
        long sleepNs = INITIAL_PARK_NS;
        final long start = System.nanoTime();
        long lastReport = start;
        int reports = 0;
        while (!initial.isDone()) {
            // Unwind on peer fatal failure since Main stops pumping mainThreadProcessor.
            RegionScheduler.throwWorkerFailureIfAny();
            C ready = probe.get();
            if (ready != null) {
                return new Result.Ready<>(ready);
            }
            AfterIslandTick.whileWaitingForChunk();
            long now = System.nanoTime();
            if (!loadOrGenerate && now - start > SOFT_NULL_BUDGET_NS) {
                logGiveUp(now - start, posDescription.get());
                return new Result.GiveUpNull<>();
            }
            if (loadOrGenerate && now - lastReport > STALL_REPORT_INTERVAL_NS) {
                lastReport = now;
                reports++;
                long stackAt = LAST_STALL_STACK_AT.get();
                boolean withStack = reports > 1
                        || (now - stackAt > STALL_STACK_INTERVAL_NS
                                && LAST_STALL_STACK_AT.compareAndSet(stackAt, now));
                String msg = "[fabrolia] load=true chunk bridge stalled {}s at {} — "
                        + "still waiting for the original request (report {}); "
                        + "no successor ticket/schedule submitted";
                Object[] args = {(now - start) / 1_000_000_000, posDescription.get(), reports,
                        withStack ? new Throwable("chunk bridge wait site") : null};
                if (reports > 1) {
                    LOGGER.error(msg + " — REPEATED stall: likely a chunk-system strand", args);
                    loadStallInspector.run();
                } else {
                    LOGGER.warn(msg, args);
                }
            }
            LockSupport.parkNanos(sleepNs);
            sleepNs = Math.min(sleepNs << 1, MAX_PARK_NS);
        }
        return new Result.Done<>(initial);
    }
}
