package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * Bounds island clocks by Main's game time ({@code -Dfabrolia.islandClock.main=false} restores wall-clock pacing).
 *
 * <p>An island may run unit {@code U} only after Main publishes tick {@code U} at the first level's
 * {@code tickPending} (after {@code #tick} functions, timer queue, and game-time advance), handing off
 * queued island block events and folding Main-registered block entities first. Deadlines track Main's
 * grid so late islands catch up toward Main's tick; islands ahead or past vanilla's overload skip bound
 * restart on Main's clock at the next topology rebuild ({@link #restarts}).
 *
 * <p>In reverse, during Main catch-up ({@link #awaitsIslands}), Main waits up to one tick period
 * ({@link #leadBound}) for islands keeping its pace to finish the previous tick, skipping idle islands
 * held by Main itself (pending rebuild or entity-status claim). Otherwise Main's back-to-back catch-up ticks
 * outrun the islands and Main-clock tickets expire (a Nether loader cart's PORTAL ticket).
 */
public final class MainClock {
    public static final boolean ENABLED = LandingGate.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.islandClock.main", "true"));
    /** Re-check cadence of an island waiting for Main's tick if no publish wakes it first. */
    static final long RETRY_NANOS = 25_000_000L;
    static final long LONG_WAIT_NANOS = 1_000_000_000L;
    /** Spacing of the post-tick boundary service while Main waits for islands. */
    private static final long LEAD_SERVICE_NANOS = 1_000_000L;
    /** Gaps at least this long inside a lead wait are nested server/chunk tasks, booked apart from wait time. */
    private static final long LEAD_NESTED_GAP_NANOS = 2_000_000L;
    /** Lead over Main that indicates a local sprint rather than normal tick jitter. */
    private static final long AHEAD_TICKS = 2L;
    // Vanilla's MinecraftServer.runServer OVERLOADED_* skip thresholds.
    private static final long SKIP_NANOS = 1_000_000_000L;
    private static final long SKIP_TICKS = 20L;
    private static final long SKIP_INTERVAL_NANOS = 10_000_000_000L;
    private static final long SKIP_INTERVAL_TICKS = 100L;
    /** Lag threshold past which an island counts as overloaded (arrivals stop skipping already-run ticks). */
    static final int OVERLOAD_LAG = 5;

    record Published(long tick, long dueNext, long period) {}

    private static volatile Published published;

    static final LongAdder PUBLISHES = new LongAdder();
    static final LongAdder GATED = new LongAdder();
    static final LongAdder WAITS = new LongAdder();
    static final LongAdder WAIT_NANOS = new LongAdder();
    static final AtomicLong WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder LONG_WAITS = new LongAdder();
    static final LongAdder WAKES = new LongAdder();
    static final LongAdder CATCH_UP_UNITS = new LongAdder();
    static final AtomicLong BEHIND_MAX = new AtomicLong();
    static final LongAdder RESTARTS = new LongAdder();
    static final LongAdder SKIPPED_TICKS = new LongAdder();
    static final LongAdder LEAD_WAITS = new LongAdder();
    static final LongAdder LEAD_WAIT_NANOS = new LongAdder();
    static final AtomicLong LEAD_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder LEAD_WAIT_BOUNDS = new LongAdder();
    static final LongAdder LEAD_NESTED_NANOS = new LongAdder();
    static final AtomicLong LEAD_SERVICE_MAX_NANOS = new AtomicLong();
    static final AtomicLong LEAD_GAP_MAX_NANOS = new AtomicLong();
    static final LongAdder LEAD_NESTED_BOUNDS = new LongAdder();
    static final LongAdder REBUILD_PULLS = new LongAdder();

    // Physical Main only, on Util.getNanos (vanilla's schedule).
    private static Published leadTickPublished;
    private static boolean inTick;
    private static long leadBound;
    private static boolean leadBoundReached;
    private static long leadWaitSince;
    private static long leadServedAt;
    private static long leadCheckedAt;
    private static long leadNestedNanos;

    private MainClock() {}

    /** Physical Main, at {@code tickPending} after gameTime advances; first level of the tick publishes. */
    static void publish(MinecraftServer server, long gameTime) {
        if (!ENABLED || server == null) return;
        ServerTickRateManager rate = server.tickRateManager();
        long period = rate.nanosecondsPerTick();
        Published p = published;
        if (p != null && p.tick >= gameTime && p.period == period) return;
        // Hand off queued island block events and Main-registered BEs before any island can start the tick.
        IslandBlockEvents.handOffAtPublish(server, gameTime);
        IslandBlockEntityTicks.foldAtPublish(server);
        PlayerObservation.publishOnline(server);
        published = new Published(gameTime, server.getNextTickTime(), period);
        PUBLISHES.increment();
        TemporalControl.PACER.mainTickPublished();
        if (ClockTrace.ENABLED) ClockTrace.mainEdge("publish");
    }

    static void publishForTest(long tick, long dueNext, long period) {
        published = new Published(tick, dueNext, period);
    }

    static void resetForTest() {
        reset();
    }

    static void reset() {
        published = null;
        leadTickPublished = null;
        inTick = false;
        leadBound = 0L;
        leadBoundReached = false;
        leadWaitSince = 0L;
        leadServedAt = 0L;
        leadCheckedAt = 0L;
        leadNestedNanos = 0L;
    }

    static long tick() {
        Published p = published;
        return p == null ? Long.MIN_VALUE : p.tick;
    }

    /** Physical Main: the tick it is in (including before publish), or the last tick between ticks. */
    static long currentTick() {
        Published p = published;
        return p == null ? Long.MIN_VALUE : inTick && p == leadTickPublished ? p.tick + 1 : p.tick;
    }

    static long period(long fallback) {
        Published p = published;
        return p == null ? fallback : p.period;
    }

    /** Wait through Main's next scheduled rebuild, but not indefinitely if its clock stalls. */
    static RebuildWait rebuildWait(long fallback) {
        return rebuildWait(fallback, System::nanoTime);
    }

    static RebuildWait rebuildWait(long fallback, LongSupplier elapsedClock) {
        Published p = published;
        if (p == null) {
            long elapsedStart = elapsedClock.getAsLong();
            return new RebuildWait(elapsedStart, elapsedStart + fallback, 0L, false);
        }
        // With one clock, the cap sampled later cannot end before the schedule deadline.
        long scheduleStart = Util.getNanos();
        long scheduleEnd = scheduleStart + Math.clamp(p.dueNext - scheduleStart, 0L, p.period) + p.period;
        long elapsedStart = elapsedClock.getAsLong();
        return new RebuildWait(elapsedStart, elapsedStart + 2 * p.period, scheduleEnd, true);
    }

    record RebuildWait(long elapsedStart, long elapsedEnd, long scheduleEnd, boolean scheduled) {
        boolean expired(long elapsedNow) {
            return elapsedNow - elapsedEnd >= 0 || scheduled && Util.getNanos() - scheduleEnd >= 0;
        }
    }

    /** Whether {@code island} keeps Main's pace (cheap checks first; pacer check takes scheduler lifecycle lock). */
    static boolean keepsPace(RegionizedServer rs, IslandRegistry.PIsland island) {
        Published p = published;
        return p != null && rs != null
                && keepsPace(island.paceCostNanos, IslandMetrics.targetNanos(rs, island), p.period)
                && TemporalControl.pacedNormally(rs, island);
    }

    /** Whether {@code island} runs on Main's tick cadence (not paced slower by a rate session or coupling). */
    static boolean paces(RegionizedServer rs, IslandRegistry.PIsland island) {
        Published p = published;
        return ENABLED && p != null && IslandMetrics.targetNanos(rs, island) <= p.period;
    }

    static boolean keepsPace(long paceCost, long target, long period) {
        return paceCost < period && target <= period;
    }

    /** Whether {@code island} is waiting for Main's next topology rebuild (open halo frontier or clock restart). */
    static boolean heldForRebuild(RegionizedServer rs, IslandRegistry.PIsland island) {
        return island.clockRestartWanted || island.frontierHeldTick == island.logicalTick
                && island.frontierHeldRebuild == rs.topologyRebuilds;
    }

    static boolean ranAhead(long completed) {
        Published p = published;
        return p != null && completed - p.tick >= AHEAD_TICKS;
    }

    /** Vanilla overload-skip rule (> 1s + 20 ticks behind, >= 10s + 100 ticks since last skip) once light again. */
    static boolean skipsBacklog(long behind, long paceCost, long period, long sinceSkip) {
        return behind * period > SKIP_NANOS + SKIP_TICKS * period && paceCost < period
                && sinceSkip >= SKIP_INTERVAL_NANOS + SKIP_INTERVAL_TICKS * period;
    }

    /** Pacer: true when {@code island} stops ticking until Main's next topology rebuild restarts it on Main's clock. */
    static boolean restarts(RegionizedServer rs, IslandRegistry.PIsland island, long now) {
        if (island.clockRestartWanted) return true;
        Published p = published;
        if (p == null) return false;
        if (!ranAhead(island.logicalTick)) {
            long behind = p.tick - island.logicalTick;
            long last = island.backlogSkippedNanos;
            if (!skipsBacklog(behind, island.paceCostNanos, p.period, last == 0L ? Long.MAX_VALUE : now - last)
                    || IslandMetrics.targetNanos(rs, island) > p.period) return false;
            island.backlogSkippedNanos = now == 0L ? 1L : now;
            SKIPPED_TICKS.add(behind);
        }
        RESTARTS.increment();
        rs.requestClockRestart(island);
        return true;
    }

    /** Skip Main-held islands in lead-wait only while idle; an in-flight unit can still finish Main's tick. */
    static boolean skipsHeldByMain(boolean heldByMain, boolean unitInFlight) {
        return heldByMain && !unitInFlight;
    }

    /** True when the island may start its next unit (tick {@code logicalTick + 1}). Pure. */
    static boolean open(IslandRegistry.PIsland island) {
        Published p = published;
        return p == null || island.logicalTick + 1 <= p.tick;
    }

    /** Pacer: 0 when {@code island} may start its next unit, else retry delay while waiting for Main's publish. */
    static long gate(IslandRegistry.PIsland island, long now) {
        if (open(island)) {
            long since = island.mainClockWaitSince;
            if (since != 0L) {
                island.mainClockWaitSince = 0L;
                long waited = now - since;
                WAITS.increment();
                WAIT_NANOS.add(waited);
                WAIT_MAX_NANOS.accumulateAndGet(waited, Math::max);
                if (waited > LONG_WAIT_NANOS) LONG_WAITS.increment();
            }
            return 0L;
        }
        GATED.increment();
        if (island.mainClockWaitSince == 0L) island.mainClockWaitSince = now;
        return RETRY_NANOS;
    }

    /** Next deadline on Main's grid after completing {@code completed} (in the past when behind Main). */
    static long deadlineAfter(long completed, long fallback) {
        Published p = published;
        if (p == null) return fallback;
        if (completed < p.tick) {
            CATCH_UP_UNITS.increment();
            BEHIND_MAX.accumulateAndGet(p.tick - completed, Math::max);
        }
        long d = p.dueNext + (completed - p.tick) * p.period;
        return d == 0L ? 1L : d;
    }

    /** Landing boundary deadline for {@code tick} on Main's grid, or 0 before first publish. */
    static long boundaryOf(long tick) {
        Published p = published;
        if (!ENABLED || p == null) return 0L;
        long d = p.dueNext + (tick - 1 - p.tick) * p.period;
        return d == 0L ? 1L : d;
    }

    /** Idle island gated on Main's publish cannot start before Main lands. */
    static boolean holds(IslandRegistry.PIsland island) {
        return ENABLED && !open(island);
    }

    static void noteWake(int n) {
        if (n > 0) WAKES.add(n);
    }

    static void noteRebuildPulls(int n) {
        if (n > 0) REBUILD_PULLS.add(n);
    }

    /** Physical Main, before packets and tick: records the publish this tick starts with. */
    public static void notePackets() {
        leadTickPublished = published;
        inTick = true;
    }

    /** Physical Main, at {@code tickServer} start: computes the lead-wait bound for after this tick. */
    public static void noteTickStart(MinecraftServer server) {
        ModMobTurn.checkStall();
        leadBound = leadBound(Util.getNanos(), server.getNextTickTime(),
                server.tickRateManager().nanosecondsPerTick(), leadBound, leadBoundReached);
        leadBoundReached = false;
    }

    public static void noteTickEnd() {
        inTick = false;
        OwedLight.sweep(published == leadTickPublished);
    }

    /**
     * Lead-wait bound: {@code nextDue} when on schedule, else one period from {@code previousBound} or {@code
     * tickStart}.
     */
    static long leadBound(long tickStart, long nextDue, long period, long previousBound, boolean previousReached) {
        if (tickStart - nextDue < 0L) return nextDue;
        if (previousReached && tickStart - previousBound < period) return previousBound + period;
        return tickStart + period;
    }

    /**
     * Physical Main, in vanilla's wait for its next tick: returns {@code true} while a pace-keeping
     * island trails Main's published tick, up to {@link #leadBound}, servicing post-tick boundaries meanwhile.
     */
    public static boolean awaitsIslands(MinecraftServer server) {
        long now = Util.getNanos();
        Published p = published;
        if (!ENABLED || p == null || p == leadTickPublished || TemporalControl.manuallyDriven(server)) {
            return endLeadWait(now, false, false);
        }
        boolean waiting = leadWaitSince != 0L;
        if (waiting) noteLeadGap(now - leadCheckedAt);
        if (now - leadBound >= 0L) {
            boolean trailing = waiting && islandTrails(server, p.tick, p.period);
            return endLeadWait(now, trailing, trailing && crossedInNestedCall(leadCheckedAt, now, leadBound));
        }
        if (!islandTrails(server, p.tick, p.period)) return endLeadWait(now, false, false);
        if (!waiting) {
            leadWaitSince = now;
            leadServedAt = now;
            leadNestedNanos = 0L;
            LEAD_WAITS.increment();
            if (ClockTrace.ENABLED) ClockTrace.mainEdge("lead-wait");
        } else if (now - leadServedAt >= LEAD_SERVICE_NANOS) {
            RegionScheduler.repeatPostTickBoundary(server);
            long served = Util.getNanos();
            noteLeadService(served - now);
            leadServedAt = served;
            now = served;
        }
        leadCheckedAt = now;
        return true;
    }

    public static boolean awaitingIslands() {
        return leadWaitSince != 0L;
    }

    private static void noteLeadGap(long gap) {
        LEAD_GAP_MAX_NANOS.accumulateAndGet(gap, Math::max);
        if (gap < LEAD_NESTED_GAP_NANOS) return;
        leadNestedNanos += gap;
        if (ClockTrace.ENABLED) ClockTrace.mainSpan("lead-gap", gap);
    }

    private static void noteLeadService(long pass) {
        LEAD_SERVICE_MAX_NANOS.accumulateAndGet(pass, Math::max);
        leadNestedNanos += pass;
        if (ClockTrace.ENABLED && pass >= LEAD_NESTED_GAP_NANOS) ClockTrace.mainSpan("lead-service", pass);
    }

    /** True when the bound passed inside a nested boundary pass or server task rather than the park. */
    static boolean crossedInNestedCall(long lastCheck, long now, long bound) {
        return lastCheck - bound >= 0L || now - lastCheck >= LEAD_NESTED_GAP_NANOS;
    }

    private static boolean endLeadWait(long now, boolean atBound, boolean nestedBound) {
        if (leadWaitSince != 0L) {
            long waited = now - leadWaitSince;
            long nested = Math.min(leadNestedNanos, waited);
            leadWaitSince = 0L;
            leadNestedNanos = 0L;
            if (atBound) {
                // Counted apart when Main's own call ran past the bound; the grid is kept either way.
                if (nestedBound) LEAD_NESTED_BOUNDS.increment();
                else LEAD_WAIT_BOUNDS.increment();
                leadBoundReached = true;
            }
            LEAD_WAIT_NANOS.add(waited - nested);
            LEAD_WAIT_MAX_NANOS.accumulateAndGet(waited - nested, Math::max);
            LEAD_NESTED_NANOS.add(nested);
            if (ClockTrace.ENABLED) {
                ClockTrace.mainSpan(!atBound ? "lead-done" : nestedBound ? "lead-nested-bound" : "lead-bound", waited);
            }
        }
        return false;
    }

    private static boolean islandTrails(MinecraftServer server, long tick, long period) {
        for (ServerLevel level : server.getAllLevels()) {
            RegionizedServer rs = RegionScheduler.forLevel(level);
            if (rs == null || !rs.asyncActive) continue;
            for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
                if (trails(island.logicalTick, island.paceCostNanos, tick, period)
                        && !skipsHeldByMain(island.statusClaimWanted || heldForRebuild(rs, island),
                                island.unitInFlight())
                        && keepsPace(rs, island)) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean trails(long logicalTick, long paceCost, long tick, long period) {
        return logicalTick < tick && paceCost < period;
    }

    static String diagnostics() {
        if (!ENABLED) return " mainClock=false";
        return " mainClock=true mainClockTick=" + tick()
                + " mainClockPublishes=" + PUBLISHES.sum()
                + " mainClockGated=" + GATED.sum()
                + " mainClockWaits=" + WAITS.sum()
                + " mainClockWaitUs=" + WAIT_NANOS.sum() / 1_000
                + " mainClockWaitMaxUs=" + WAIT_MAX_NANOS.get() / 1_000
                + " mainClockLongWaits=" + LONG_WAITS.sum()
                + " mainClockWakes=" + WAKES.sum()
                + " mainClockCatchUpUnits=" + CATCH_UP_UNITS.sum()
                + " mainClockBehindMax=" + BEHIND_MAX.get()
                + " mainClockRestarts=" + RESTARTS.sum()
                + " mainClockSkippedTicks=" + SKIPPED_TICKS.sum()
                + " mainClockLeadWaits=" + LEAD_WAITS.sum()
                + " mainClockLeadWaitUs=" + LEAD_WAIT_NANOS.sum() / 1_000
                + " mainClockLeadWaitMaxUs=" + LEAD_WAIT_MAX_NANOS.get() / 1_000
                + " mainClockLeadWaitBounds=" + LEAD_WAIT_BOUNDS.sum()
                + " mainClockLeadNestedBounds=" + LEAD_NESTED_BOUNDS.sum()
                + " mainClockLeadNestedUs=" + LEAD_NESTED_NANOS.sum() / 1_000
                + " mainClockLeadServiceMaxUs=" + LEAD_SERVICE_MAX_NANOS.get() / 1_000
                + " mainClockLeadGapMaxUs=" + LEAD_GAP_MAX_NANOS.get() / 1_000
                + " mainClockRebuildPulls=" + REBUILD_PULLS.sum()
                + " mainClockEventHandoffs=" + IslandBlockEvents.PUBLISH_HANDOFFS.sum()
                + " mainClockEventsLeft=" + IslandBlockEvents.PUBLISH_LEFT.sum()
                + " mainClockBeFolds=" + IslandBlockEntityTicks.PUBLISH_FOLDS.sum();
    }
}
