package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;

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
 * back to back toward Main's tick, never toward the wall clock. The landing gate compares the
 * ticks themselves: a schedule that Main moved (skipped ticks, a pause) moves the deadlines. When Main is
 * slow, the islands are slow with it, as in vanilla. An island slower than Main lags (the accepted
 * limit "an overloaded island lags"); an island that is not overloaded returns to L = W at the rate
 * at which its back-to-back units outrun Main's ticks (for a unit of u ms and Main at 20 TPS, about
 * (50 - u) / u ticks gained per Main tick).
 *
 * <p>Two gaps are never closed that way ({@link #restarts}); the island's cells get a new identity on
 * Main's clock at the next topology rebuild instead, and every timer of the area moves over with its
 * remaining delay, as an absorbed island's do. An island that ran ahead (a finished
 * {@code /fabrolia regions sprint}) would otherwise stand still until Main reached its tick. An island
 * that is light again after an overload skips a backlog beyond vanilla's own bound (one second and 20
 * ticks); it ran every tick it missed in one go before, minutes of hunger, effects and mob movement
 * within a second.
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
 * it renews ran out on Main's clock (world eater report, 2026-12-18). In a catch-up Main therefore
 * starts no tick before the islands that keep its pace ({@link #keepsPace}) finished the previous
 * one, for at most one tick period ({@link #leadBound}). On schedule, and after a tick that started
 * less than a period late, the bound is the next tick's due time, which the wait never passes.
 * After a tick that published nothing (the empty-server pause runs no level tick) Main does not
 * wait. Nor for an island it holds itself while no unit of that island is in flight
 * ({@link #skipsHeldByMain}): one whose unit held for Main's pending topology rebuild
 * ({@link #heldForRebuild}), which only Main runs (at a level head, at the entity-phase arm, in a
 * held tick; the rebuild's commit then pulls the island's retry forward,
 * {@code TemporalControl.Pacer.rebuildCommitted}), or one whose next unit yields to Main's
 * entity-status claim, which only the entity-status drain of Main's next level tick drops. A unit
 * already in flight is waited for: it runs to its end and can still finish the tick, and a wrong
 * skip lets Main run ahead without bound where a wrong wait costs at most the bound.
 * After a tick, or a task between ticks, of a period or more, the bound has passed when the wait
 * would begin: Main can then lead an island by two ticks until the island's back-to-back units
 * catch up. So can the last tick of a catch-up: it started less than a period late, so its bound
 * is the due time and the islands get less than a period for it. Calls nested in the wait (a
 * post-tick boundary pass, a task vanilla's loop runs between two checks) are booked apart from the
 * wait ({@code mainClockLeadNestedUs}, the longest single pass and gap), and so is a wait whose
 * bound passed inside such a call ({@code mainClockLeadNestedBounds}).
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
    /**
     * A gap between two checks of the wait at least this long is a call nested in vanilla's wait
     * loop (a server or chunk task), not the 100 µs park Fabrolia substitutes there while Main waits
     * for the islands ({@code MinecraftServerMixin}): it is booked apart from the wait.
     */
    private static final long LEAD_NESTED_GAP_NANOS = 2_000_000L;
    /** An island this many ticks past Main's was driven apart from Main's clock (a local sprint). */
    private static final long AHEAD_TICKS = 2L;
    // Vanilla's rule for a server that is late (MinecraftServer.runServer, OVERLOADED_*): the backlog it
    // skips instead of running it, and the least time between two skips.
    private static final long SKIP_NANOS = 1_000_000_000L;
    private static final long SKIP_TICKS = 20L;
    private static final long SKIP_INTERVAL_NANOS = 10_000_000_000L;
    private static final long SKIP_INTERVAL_TICKS = 100L;
    /**
     * From this many ticks behind on an island is overloaded. A player or an entity that comes to it from a clock
     * that is ahead then no longer leaves out the ticks it has had: it would stand still for that long.
     */
    static final int OVERLOAD_LAG = 5;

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
    /** Islands whose clock restarted ({@link #restarts}), and the ticks those behind Main skipped. */
    static final LongAdder RESTARTS = new LongAdder();
    static final LongAdder SKIPPED_TICKS = new LongAdder();
    /** Ticks Main started late for the islands, the time it waited, and waits ended by the period. */
    static final LongAdder LEAD_WAITS = new LongAdder();
    static final LongAdder LEAD_WAIT_NANOS = new LongAdder();
    static final AtomicLong LEAD_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder LEAD_WAIT_BOUNDS = new LongAdder();
    /**
     * Time inside lead waits spent in nested calls, not in the wait: post-tick boundary passes and
     * gaps between two checks of at least {@link #LEAD_NESTED_GAP_NANOS}; and the longest single
     * pass and gap (any length). They name the path, not the work: a routed drain also reaches Main
     * as a server task, so a gap can be Fabrolia's own fenced drain as well as a vanilla task (the
     * trace's {@code CT fence} lines tell them apart); a shorter gap (a short task) counts as waiting;
     * both maxima run since the server started.
     */
    static final LongAdder LEAD_NESTED_NANOS = new LongAdder();
    static final AtomicLong LEAD_SERVICE_MAX_NANOS = new AtomicLong();
    static final AtomicLong LEAD_GAP_MAX_NANOS = new AtomicLong();
    /**
     * Waits that ended at the bound because it passed inside a nested call ({@link
     * #crossedInNestedCall}), booked apart from {@link #LEAD_WAIT_BOUNDS}: a fenced call keeps the
     * islands from running, so an island still trails after it without being slow.
     */
    static final LongAdder LEAD_NESTED_BOUNDS = new LongAdder();
    /**
     * HOLD-retry registrations a topology commit handed to the pacer ({@link #noteRebuildPulls}); a
     * retry that fired or was replaced meanwhile makes its pull a no-op.
     */
    static final LongAdder REBUILD_PULLS = new LongAdder();

    // Physical Main only, on Util.getNanos (vanilla's schedule): the publish the current tick started
    // with, the bound of the wait after it, whether the last wait ran to its bound, the wait itself
    // (0 = none), its last boundary pass and the end of its last check, and its nested time so far.
    private static Published leadTickPublished;
    /** Physical Main is in a tick ({@link #notePackets}), not in its wait for the next one. */
    private static boolean inTick;
    private static long leadBound;
    private static boolean leadBoundReached;
    private static long leadWaitSince;
    private static long leadServedAt;
    private static long leadCheckedAt;
    private static long leadNestedNanos;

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
        leadTickPublished = null;
        inTick = false;
        leadBound = 0L;
        leadBoundReached = false;
        leadWaitSince = 0L;
        leadServedAt = 0L;
        leadCheckedAt = 0L;
        leadNestedNanos = 0L;
    }

    /** Main's published tick, or {@code Long.MIN_VALUE} before the first publish. */
    static long tick() {
        Published p = published;
        return p == null ? Long.MIN_VALUE : p.tick;
    }

    /** Physical Main: the tick it is in, also ahead of its publish, and between two ticks the last one. */
    static long currentTick() {
        Published p = published;
        return p == null ? Long.MIN_VALUE : inTick && p == leadTickPublished ? p.tick + 1 : p.tick;
    }

    /** Main's tick period at the last publish, or {@code fallback} before the first one. */
    static long period(long fallback) {
        Published p = published;
        return p == null ? fallback : p.period;
    }

    /**
     * Whether {@code island} keeps Main's pace, so Main's catch-up ({@link #awaitsIslands}) and a
     * Nether body ({@code NetherPortalTransfers.destinationRunsThrough}) wait for it: the pacer
     * drives it at its own deadlines (not coherent, not sprinting), it is not paced slower than Main
     * (a rate session, or a coupling partner's lower rate, keeps it on a slower grid for good), and
     * one of its last two units took less than a tick period ({@code paceCostNanos}: one unit
     * stretched by a stall does not exempt it). A slower island lags as before. An island without
     * a completed unit (cost 0: newborn, or a split fragment) counts as keeping pace: it is waited
     * for, at most to the bound, rather than exempted on a guess. The cheap fields come first: the
     * pacer check takes the scheduler's lifecycle lock.
     */
    static boolean keepsPace(RegionizedServer rs, IslandRegistry.PIsland island) {
        Published p = published;
        return p != null && rs != null
                && keepsPace(island.paceCostNanos, IslandMetrics.targetNanos(rs, island), p.period)
                && TemporalControl.pacedNormally(rs, island);
    }

    /**
     * Whether the units of {@code island} are Main's ticks, however late it is. One paced slower than Main
     * (a rate session, a coupling partner's lower rate) is behind on purpose: only its own deadline says
     * which units it still owes.
     */
    static boolean paces(RegionizedServer rs, IslandRegistry.PIsland island) {
        Published p = published;
        return ENABLED && p != null && IslandMetrics.targetNanos(rs, island) <= p.period;
    }

    /** Pure: an island whose recent unit cost is below Main's period and whose target is not longer. */
    static boolean keepsPace(long paceCost, long target, long period) {
        return paceCost < period && target <= period;
    }

    /**
     * Whether {@code island}'s next unit held at its current L for Main's pending topology rebuild
     * (an open halo frontier, {@code IslandTickUnit.runHead}) and no rebuild of its level ran since.
     * Only Main lifts that hold (its rebuilds run at a level head, at the entity-phase arm and in a
     * held tick), so Main's lead wait and its landing sync do not wait for such an island while no
     * unit of it is in flight: it cannot finish before Main moves. The same holds for an island whose
     * clock restarts at that rebuild ({@link #restarts}).
     */
    static boolean heldForRebuild(RegionizedServer rs, IslandRegistry.PIsland island) {
        return island.clockRestartWanted || island.frontierHeldTick == island.logicalTick
                && island.frontierHeldRebuild == rs.topologyRebuilds;
    }

    /** An island that completed {@code completed} is past Main's tick: only a restart ends that at once. */
    static boolean ranAhead(long completed) {
        Published p = published;
        return p != null && completed - p.tick >= AHEAD_TICKS;
    }

    /**
     * Pure: whether an island {@code behind} ticks behind Main skips them instead of running them back
     * to back, by vanilla's rule for a late server: more than one second and 20 ticks behind, and 10
     * seconds and 100 ticks after the last skip. Only an island whose units are shorter than Main's
     * ticks again: one still overloaded lags anyway, and a skip would change nothing for its players.
     */
    static boolean skipsBacklog(long behind, long paceCost, long period, long sinceSkip) {
        return behind * period > SKIP_NANOS + SKIP_TICKS * period && paceCost < period
                && sinceSkip >= SKIP_INTERVAL_NANOS + SKIP_INTERVAL_TICKS * period;
    }

    /**
     * Pacer, before the gate, for an island it drives at its own deadlines: true when the island runs no
     * further unit because its clock left Main's tick for good, ahead ({@link #ranAhead}) or behind
     * ({@link #skipsBacklog}). Main's next topology rebuild then replaces its identity by one on Main's
     * clock ({@code IslandRegistry.applyRebuildCells}). An island paced slower than Main (a rate session,
     * a slower coupling partner) is behind on purpose.
     */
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

    /**
     * Pure: whether Main's lead wait skips an island that only Main can release (held for its
     * pending rebuild, or its next unit yields to Main's entity-status claim): only while no unit of
     * it is in flight. The flags stop the next admission only; a unit that already holds the claim
     * runs to its end and can still finish Main's tick, so Main waits for it.
     */
    static boolean skipsHeldByMain(boolean heldByMain, boolean unitInFlight) {
        return heldByMain && !unitInFlight;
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

    static void noteRebuildPulls(int n) {
        if (n > 0) REBUILD_PULLS.add(n);
    }

    /**
     * Physical Main, ahead of the packets that came since its last tick, and with them of the tick itself: nothing
     * happens between the two. Notes the publish the tick starts with (a tick that publishes nothing is waited after
     * by nobody).
     */
    public static void notePackets() {
        leadTickPublished = published;
        inTick = true;
    }

    /** Physical Main, as its {@code tickServer} starts: the bound of the wait after this tick. */
    public static void noteTickStart(MinecraftServer server) {
        leadBound = leadBound(Util.getNanos(), server.getNextTickTime(),
                server.tickRateManager().nanosecondsPerTick(), leadBound, leadBoundReached);
        leadBoundReached = false;
    }

    /** Physical Main, once its {@code tickServer} is over. */
    public static void noteTickEnd() {
        inTick = false;
        OwedLight.sweep(published == leadTickPublished);
    }

    /**
     * Pure: the bound of Main's wait for the islands after a tick that started at {@code tickStart},
     * with the next tick due at {@code nextDue}. A tick that started less than a period late is on
     * schedule: the bound is the due time, so Main never waits past its schedule. In a catch-up the
     * bound is one period after the previous bound when the previous wait ran to it and this tick
     * started within a period of it (the park overshoot and the loop head then do not add up from
     * tick to tick, and Main keeps its lateness instead of growing it), else one period after the
     * tick's start.
     */
    static long leadBound(long tickStart, long nextDue, long period, long previousBound,
                          boolean previousReached) {
        if (tickStart - nextDue < 0L) return nextDue;
        if (previousReached && tickStart - previousBound < period) return previousBound + period;
        return tickStart + period;
    }

    /**
     * Physical Main, in vanilla's wait for its next tick once that tick is due, before a held tick
     * ({@code NetherPortalTransfers.holdsNextTick}): true while an island that keeps Main's pace has
     * not finished Main's published tick, at most until {@link #leadBound}. Meanwhile Main serves the
     * post-tick boundary as a held tick does (a parked island can need a routed drain). Off while the
     * tick manager drives the islands itself (freeze, step, sprint lockstep), and after a tick that
     * published nothing (the empty-server pause runs no level tick). A wait that passed its bound
     * inside a nested call counts as ended at the bound only if an island still trails then, and is
     * counted apart ({@link #LEAD_NESTED_BOUNDS}).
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

    /** Physical Main: whether it waits for the islands right now ({@link #awaitsIslands}). */
    public static boolean awaitingIslands() {
        return leadWaitSince != 0L;
    }

    /** The time since the wait's last check: vanilla's loop parked, or ran a task (booked apart). */
    private static void noteLeadGap(long gap) {
        LEAD_GAP_MAX_NANOS.accumulateAndGet(gap, Math::max);
        if (gap < LEAD_NESTED_GAP_NANOS) return;
        leadNestedNanos += gap;
        if (ClockTrace.ENABLED) ClockTrace.mainSpan("lead-gap", gap);
    }

    /** One post-tick boundary pass inside the wait (booked apart). */
    private static void noteLeadService(long pass) {
        LEAD_SERVICE_MAX_NANOS.accumulateAndGet(pass, Math::max);
        leadNestedNanos += pass;
        if (ClockTrace.ENABLED && pass >= LEAD_NESTED_GAP_NANOS) ClockTrace.mainSpan("lead-service", pass);
    }

    /**
     * Pure: whether the bound passed inside a call nested in the wait rather than in its park: the
     * last check ended at or past the bound (a boundary pass ran past it), or the gap since that check
     * is a nested task ({@link #LEAD_NESTED_GAP_NANOS}).
     */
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

    /**
     * Pure, the cheap first test of {@link #islandTrails}: an island at {@code logicalTick} has not
     * finished Main's tick {@code tick}, and its recent unit cost is below a period. An island whose
     * units take a full period cannot keep Main's pace on schedule either and lags as before; one
     * behind for any other reason runs its late units back to back, which Main waits for.
     */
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
