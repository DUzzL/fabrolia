package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.level.Level;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Design 12 (P3): the clock label of a newborn island.
 *
 * <p>An island is born at Main's level-tick head with label {@code L0} (its first unit completes
 * {@code L0 + 1}) and from then on ticks on its own wall-time grid, one tick per period, starting at
 * its birth. Main ticks on the same grid but catches up a backlog (vanilla runs late ticks back to
 * back). So the label must be the Main tick whose slot the birth time falls in, once Main has caught
 * up, minus one: {@code L0 = T + floor((now - nextTickTime) / period)}, where {@code T} is the game
 * time of the Main tick being run (after the overworld advanced it) and {@code nextTickTime} is the
 * due time of tick {@code T + 1}. On schedule ({@code now < nextTickTime}) that is {@code T - 1}: the
 * first unit runs in tick {@code T}'s slot. While Main is behind, it adds the backlog Main runs back
 * to back (H2H: site A placed at W 46 landed at L 43 without it).
 *
 * <p>FIX11 c2 (A): the level's head reads {@code gameTime = T - 1} only in the overworld, which
 * advances the game time in its own tick ({@code ServerLevel.tickTime}); every later level of the
 * same Main tick reads {@code T}. c1 used {@code gameTime + floor(behind / period) + 1} for every
 * level, so each island born outside the overworld started one tick ahead of W and kept it (seen:
 * the nether command island at L = W + 1 for its whole life, per-tick trace in FIX11-IMPL.md).
 * {@link #leadTicks} returns the lead relative to the level's head game time, so it is one lower
 * outside the overworld (and -1 there when Main is on schedule).
 *
 * <p>FIX11 c3 (A): with Main's clock on ({@link MainClock}, default) an island never runs ahead of
 * Main's game time and catches up toward Main's tick, not the wall clock, so the backlog term is
 * not used: every birth gets the on-schedule label (the lead stays relative to the level's head
 * game time as above).
 *
 * <p>No backlog term while the tick rate is frozen, stepping or sprinting, and none beyond
 * {@link #MAX_LEAD} ticks (vanilla skips such a backlog instead of catching it up); those births get
 * the on-schedule label and are counted.
 *
 * <p>Between two Main ticks (a rebuild while Main holds its next tick for a queued Nether cohort,
 * {@link #betweenTicks}) Main has run tick {@code T}, every level reads {@code T}, and a newborn
 * island's first unit is {@code T + 1}, due at {@code nextTickTime}: label {@code T}, as at an
 * overworld head, and first deadline {@code nextTickTime}, as after the overworld advanced the time.
 *
 * <p>Feature off ({@code -Dfabrolia.orderIds=false} or {@code -Dfabrolia.d12.birthLead=false}): lead 0.
 */
final class BirthClock {
    static final boolean ENABLED = OrderIds.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.d12.birthLead", "true"));
    static final long MAX_LEAD = 40L;

    private static final AtomicLong LED_BIRTHS = new AtomicLong();
    private static final AtomicLong LEAD_TICKS = new AtomicLong();
    private static final AtomicLong OVER_CAP = new AtomicLong();
    /** Physical Main only: a rebuild runs between two Main ticks ({@link #betweenTicks}). */
    private static boolean betweenTicks;

    private BirthClock() {}

    /**
     * Runs {@code rebuild} between two Main ticks (see the class comment). With the head formulas a
     * newborn's first deadline was one period early in every level, and its label one tick early
     * after the overworld; a portal link then anchored its coupled islands to that deadline, and a
     * loader's crossings ran one tick early from then on (hold check, 2026-12-18).
     */
    static void betweenTicks(Runnable rebuild) {
        if (betweenTicks) throw new IllegalStateException("nested between-ticks rebuild");
        betweenTicks = true;
        try {
            rebuild.run();
        } finally {
            betweenTicks = false;
        }
    }

    /**
     * Main, at the level-tick head of {@code level} before an island rebuild: ticks to add to the
     * level's head game time for a newborn island's label (see the class comment).
     */
    static long leadTicks(ServerLevel level) {
        if (!ENABLED || level == null) return 0L;
        return leadTicks(level.getServer(), betweenTicks || !timeAdvancedAtHead(level));
    }

    /**
     * True when {@code level}'s head already reads this Main tick's game time: every level after
     * the overworld, which alone advances it in its tick ({@code ServerLevel.tickTime}).
     */
    static boolean timeAdvancedAtHead(ServerLevel level) {
        return level.dimension() != Level.OVERWORLD;
    }

    static long leadTicks(MinecraftServer server, boolean timeTickingLevel) {
        if (!ENABLED || server == null) return 0L;
        // On schedule: label T - 1. The head reads T - 1 in the overworld, T elsewhere.
        long onSchedule = timeTickingLevel ? 0L : -1L;
        // FIX11 c3 (A): with the Main clock an island follows Main's game time, not its schedule: a
        // newborn island's first unit is Main's current tick T (label T - 1), also while Main is behind.
        if (MainClock.ENABLED) return onSchedule;
        ServerTickRateManager rate = server.tickRateManager();
        if (!rate.runsNormally() || rate.isSprinting() || rate.isSteppingForward()) return onSchedule;
        long period = rate.nanosecondsPerTick();
        if (period <= 0L) return onSchedule;
        return lead(Util.getNanos() - server.getNextTickTime(), period, onSchedule);
    }

    /**
     * FIX11 c2 (A): the deadline of the first unit ({@code L0 + 1}) of an island born now at the head
     * of {@code level} with {@code lead}: Main's due time of tick {@code L0 + 1}, so the island's grid
     * is Main's tick grid and units L of all islands (all levels) share Main tick L's slot. The
     * level-order token of command islands waits for the earlier level's unit of the same slot; on
     * grids of different phases it waited up to a tick and timed out (trace in FIX11-IMPL.md).
     * 0 (the first unit anchors the grid, the c1 rule) when the rate is not normal or the feature is off.
     */
    static long firstDeadline(ServerLevel level, long lead) {
        if (!ENABLED || level == null) return 0L;
        MinecraftServer server = level.getServer();
        if (server == null) return 0L;
        ServerTickRateManager rate = server.tickRateManager();
        if (!rate.runsNormally() || rate.isSprinting() || rate.isSteppingForward()) return 0L;
        long period = rate.nanosecondsPerTick();
        if (period <= 0L) return 0L;
        long deadline = firstDeadline(server.getNextTickTime(), period, lead,
                betweenTicks || timeAdvancedAtHead(level));
        // A backlog Main will skip (beyond the lead cap) has no grid to join: the first unit anchors it.
        if (Util.getNanos() - deadline > 1_000_000_000L + 20L * period) return 0L;
        return deadline;
    }

    /**
     * Due time of tick {@code L0 + 1} = {@code nextTickTime + (L0 - T) * period}: {@code nextTickTime}
     * is the due time of {@code T + 1}, {@code L0 = head + lead}, {@code T = head (+1 in the overworld)}.
     */
    static long firstDeadline(long nextTickTime, long period, long lead, boolean timeAdvancedAtHead) {
        long l0MinusT = lead - (timeAdvancedAtHead ? 0L : 1L);
        long deadline = nextTickTime + l0MinusT * period;
        return deadline == 0L ? 1L : deadline;
    }

    /** {@code onSchedule + floor(behind / period) + 1} while Main is behind, else {@code onSchedule}. */
    static long lead(long behind, long period, long onSchedule) {
        if (behind < 0L) return onSchedule;
        long backlog = behind / period + 1L;
        if (backlog > MAX_LEAD) {
            OVER_CAP.incrementAndGet();
            return onSchedule;
        }
        return onSchedule + backlog;
    }

    /** A newborn island received {@code lead} ticks. */
    static void noteBirth(long lead) {
        if (lead == 0L) return;
        LED_BIRTHS.incrementAndGet();
        LEAD_TICKS.addAndGet(lead);
    }

    static String diagnostics() {
        if (!ENABLED) return " birthLead=false";
        return " birthLead=true birthsLed=" + LED_BIRTHS.get() + " birthLeadTicks=" + LEAD_TICKS.get()
                + " birthLeadOverCap=" + OVER_CAP.get();
    }
}
