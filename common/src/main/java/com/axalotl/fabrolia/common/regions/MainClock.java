package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ServerLevel;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * FIX11 c3 (A, owner decision 1): Main's game time bounds the island clocks.
 *
 * <p>Vanilla has one clock: Main's game time. Every level, block and entity of tick T runs inside
 * Main's tick T. Up to c2 an island ran on its own wall-clock grid (one unit per period, and in c2
 * catch-up of late units toward the wall clock). When Main fell behind its schedule (a slow tick,
 * a long fence), the islands kept the wall pace and ran ahead of Main's game time: 38–46 ticks in
 * the c2 impulse probe under {@code mixedMx}, where Main's writes then landed many island ticks
 * apart.
 *
 * <p>The rule: an island may run its unit of tick {@code U} only after Main has published tick
 * {@code U} ({@link #publish}). Main publishes tick T at the {@code tickPending} phase of the first
 * level of its tick T (the overworld), after the game time advanced. By then every head write of T
 * has run: the {@code #tick} functions (before the levels) and the timer queue (the overworld's time
 * tick). So island units of T start after Main's head writes of T, and no island ever completes a
 * tick Main has not reached: the lead that landing = placement needs is zero ticks beyond Main's
 * current tick. An island unit of T may run while Main is still inside tick T (that is the
 * parallelism); tail writes between Main's ticks T and T+1 find every island at most at T.
 *
 * <p>Deadlines follow Main's tick grid: after its unit of tick L an island is due at Main's due
 * time of tick L+1, {@code dueNext + (L - T) * period} for Main's published tick T and the due time
 * {@code dueNext} of T+1 ({@code nextTickTime} at the publish). The deadline keeps the tick's
 * identity also for an island behind Main's tick (L below T: it was held by a fence, or it is
 * slower than Main): its deadline lies in the past, so it is due at once and runs its late units
 * back to back toward Main's tick, never toward the wall clock, while the landing gate, which
 * compares deadlines with tick boundaries, still sees which tick each unit is. When Main is
 * slow, the islands are slow with it, as in vanilla. An island slower than Main lags (the accepted
 * limit "an overloaded island lags"); an island that is not overloaded returns to L = W at the rate
 * at which its back-to-back units outrun Main's ticks (for a unit of u ms and Main at 20 TPS, about
 * (50 - u) / u ticks gained per Main tick).
 *
 * <p>Block events: Main stashes an island's events from the level's shared set to the island in its
 * {@code runBlockEvents} slot, after the publish. So the publish first hands the island events queued
 * so far (by Main's writes between the ticks and by the head of the tick) to their islands
 * ({@link IslandBlockEvents#handOffAtPublish}); without it they ran one tick late whenever the
 * island's unit reached its event phase before Main's slot. The same holds for block entities that
 * Main registers: the publish folds them into the island cell index first
 * ({@link IslandBlockEntityTicks#foldAtPublish}), not only at the level's entity phase.
 *
 * <p>The wait for Main's tick is not a thread wait: the pacer does not start the unit, re-checks
 * the island when Main publishes (a wake) and at least every {@link #RETRY_NANOS}, and the worker
 * runs other islands meanwhile. Its bound is Main's own tick, as in vanilla (where nothing runs
 * while Main's tick runs long); Main's tick has vanilla's watchdog as its fail-stop. Counted:
 * {@code mainClockGated}, {@code mainClockWaitUs}, {@code mainClockWaitMaxUs} and waits over one
 * second ({@code mainClockLongWaits}). There is no run-ahead fallback: running ahead is exactly the
 * deviation this removes.
 *
 * <p>The other direction, Main's catch-up ({@link #awaitsIslands}): vanilla catches up a stall
 * below its two-second skip by running the missed ticks back to back, every level in each. Main's
 * own tick is light here, so its catch-up ran a dozen ticks ahead of the islands within
 * milliseconds; a Nether loader cart then crossed that many Main ticks late, and the PORTAL ticket
 * it renews ran out on Main's clock (world eater report, 2026-12-18). Main therefore starts no tick
 * before the islands it paces finished the previous one, for at most one tick period from that
 * tick's start: on schedule the period ends when the next tick is due, so Main never waits past
 * its schedule, and an island slower than a period lags as before.
 *
 * <p>Switch: {@code -Dfabrolia.islandClock.main=false} (the c2 wall-clock pacing with catch-up).
 */
public final class MainClock {
    public static final boolean ENABLED = LandingGate.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.islandClock.main", "true"));
    /** Re-check cadence of an island that waits for Main's tick, if no publish wakes it first. */
    static final long RETRY_NANOS = 25_000_000L;
    static final long LONG_WAIT_NANOS = 1_000_000_000L;
    /** Spacing of the post-tick boundary service while Main waits for the islands. */
    private static final long LEAD_SERVICE_NANOS = 1_000_000L;

    /** Main's tick {@code tick}, the due time of tick+1 and the tick period at the publish. */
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
    /** Ticks Main started late for the islands, the time it waited, and waits ended by the period. */
    static final LongAdder LEAD_WAITS = new LongAdder();
    static final LongAdder LEAD_WAIT_NANOS = new LongAdder();
    static final AtomicLong LEAD_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder LEAD_WAIT_BOUNDS = new LongAdder();

    // Physical Main only: the start of its current tick, and its wait for the islands (0 = none).
    private static long tickStartNanos;
    private static long leadWaitSince;
    private static long leadServedAt;

    private MainClock() {}

    /**
     * Physical Main, at the {@code tickPending} phase of a level (game time {@code gameTime} already
     * advanced): publishes Main's tick. The first level of a tick publishes; later levels of the
     * same tick find it published.
     */
    static void publish(MinecraftServer server, long gameTime) {
        if (!ENABLED || server == null) return;
        ServerTickRateManager rate = server.tickRateManager();
        long period = rate.nanosecondsPerTick();
        Published p = published;
        if (p != null && p.tick >= gameTime && p.period == period) return;
        // Before any island may start the tick: the island block events and block-entity
        // registrations Main's writes queued so far.
        IslandBlockEvents.handOffAtPublish(server, gameTime);
        IslandBlockEntityTicks.foldAtPublish(server);
        // FIX11 c4 (C): the online names the islands' commands of this tick are checked against.
        PlayerObservation.publishOnline(server);
        published = new Published(gameTime, server.getNextTickTime(), period);
        PUBLISHES.increment();
        TemporalControl.PACER.mainTickPublished();
        if (ClockTrace.ENABLED) ClockTrace.mainEdge("publish");
    }

    /** Tests: install a published tick without a server. */
    static void publishForTest(long tick, long dueNext, long period) {
        published = new Published(tick, dueNext, period);
    }

    static void resetForTest() {
        reset();
    }

    /** A new server: nothing published yet. */
    static void reset() {
        published = null;
        leadWaitSince = 0L;
    }

    /** Main's published tick, or {@code Long.MIN_VALUE} before the first publish. */
    static long tick() {
        Published p = published;
        return p == null ? Long.MIN_VALUE : p.tick;
    }

    /**
     * Whether {@code island} keeps Main's pace: its last unit took less than a tick period. A slower
     * island lags as before; neither Main ({@link #awaitsIslands}) nor a Nether body
     * ({@code NetherPortalTransfers.destinationRunsThrough}) waits for it.
     */
    static boolean keepsPace(IslandRegistry.PIsland island) {
        Published p = published;
        return p != null && island.costNanos < p.period;
    }

    /** True when the island may start its next unit (tick {@code logicalTick + 1}). Pure. */
    static boolean open(IslandRegistry.PIsland island) {
        Published p = published;
        return p == null || island.logicalTick + 1 <= p.tick;
    }

    /**
     * Pacer, before admission: 0 when {@code island} may start its next unit, else the delay after
     * which the pacer re-checks it (a publish wakes it earlier). Counts and times the wait.
     */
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

    /**
     * Completion of the unit of tick {@code completed}: the island's next deadline, Main's due time
     * of tick {@code completed + 1} on Main's grid (in the past, so due at once, while the island is
     * behind Main's tick), or {@code fallback} before the first publish.
     */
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

    /**
     * The deadline an island's unit of {@code tick} carries on Main's grid, which is the landing
     * boundary of a write of that tick (every unit before it complete, it not started), or 0 before
     * the first publish. {@link #deadlineAfter} of {@code tick - 1} is this value.
     */
    static long boundaryOf(long tick) {
        Published p = published;
        if (!ENABLED || p == null) return 0L;
        long d = p.dueNext + (tick - 1 - p.tick) * p.period;
        return d == 0L ? 1L : d;
    }

    /**
     * Landing scan: an idle island whose next unit waits for Main's tick is complete against any
     * boundary Main lands at (it cannot start before Main publishes, and Main lands before that).
     */
    static boolean holds(IslandRegistry.PIsland island) {
        return ENABLED && !open(island);
    }

    static void noteWake(int n) {
        if (n > 0) WAKES.add(n);
    }

    /** Physical Main, as its {@code tickServer} starts: the start {@link #awaitsIslands} bounds by. */
    public static void noteTickStart() {
        tickStartNanos = System.nanoTime();
    }

    /**
     * Physical Main, in vanilla's wait for its next tick once that tick is due, before a held tick
     * ({@code NetherPortalTransfers.holdsNextTick}): true while an island Main's clock paces has not
     * finished Main's published tick, at most until one tick period after that tick started. Meanwhile
     * Main serves the post-tick boundary as a held tick does (a parked island can need a routed
     * drain). Off while the tick manager drives the islands itself (freeze, step, sprint lockstep).
     */
    public static boolean awaitsIslands(MinecraftServer server) {
        long now = System.nanoTime();
        Published p = published;
        if (!ENABLED || p == null || TemporalControl.manuallyDriven(server)) return endLeadWait(now);
        if (now - (tickStartNanos + p.period) >= 0L) {
            if (leadWaitSince != 0L) LEAD_WAIT_BOUNDS.increment();
            return endLeadWait(now);
        }
        if (!islandTrails(server, p.tick, p.period)) return endLeadWait(now);
        if (leadWaitSince == 0L) {
            leadWaitSince = now;
            leadServedAt = now;
            LEAD_WAITS.increment();
        } else if (now - leadServedAt >= LEAD_SERVICE_NANOS) {
            RegionScheduler.repeatPostTickBoundary(server);
            leadServedAt = System.nanoTime();
        }
        return true;
    }

    /** Physical Main: whether it waits for the islands right now ({@link #awaitsIslands}). */
    public static boolean awaitingIslands() {
        return leadWaitSince != 0L;
    }

    private static boolean endLeadWait(long now) {
        if (leadWaitSince != 0L) {
            long waited = now - leadWaitSince;
            leadWaitSince = 0L;
            LEAD_WAIT_NANOS.add(waited);
            LEAD_WAIT_MAX_NANOS.accumulateAndGet(waited, Math::max);
        }
        return false;
    }

    private static boolean islandTrails(MinecraftServer server, long tick, long period) {
        for (ServerLevel level : server.getAllLevels()) {
            RegionizedServer rs = RegionScheduler.forLevel(level);
            if (rs == null || !rs.asyncActive) continue;
            for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
                if (trails(island.logicalTick, island.costNanos, tick, period)
                        && TemporalControl.pacedNormally(rs, island)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Pure: Main waits for an island at {@code logicalTick} whose last unit took {@code cost} before
     * it starts tick {@code tick + 1}. An island whose unit takes a full period cannot keep Main's pace
     * on schedule either and lags as before; one behind for any other reason runs its late units back
     * to back, which Main waits for.
     */
    static boolean trails(long logicalTick, long cost, long tick, long period) {
        return logicalTick < tick && cost < period;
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
                + " mainClockLeadWaits=" + LEAD_WAITS.sum()
                + " mainClockLeadWaitUs=" + LEAD_WAIT_NANOS.sum() / 1_000
                + " mainClockLeadWaitMaxUs=" + LEAD_WAIT_MAX_NANOS.get() / 1_000
                + " mainClockLeadWaitBounds=" + LEAD_WAIT_BOUNDS.sum()
                + " mainClockEventHandoffs=" + IslandBlockEvents.PUBLISH_HANDOFFS.sum()
                + " mainClockEventsLeft=" + IslandBlockEvents.PUBLISH_LEFT.sum()
                + " mainClockBeFolds=" + IslandBlockEntityTicks.PUBLISH_FOLDS.sum();
    }
}
