package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.level.Level;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Initial clock label ({@code L0}) and first unit deadline for a newborn island.
 *
 * <p>At Main's level-tick head, the overworld reads {@code T - 1} (it advances game time during its
 * own tick) while later levels read {@code T}; {@link #leadTicks} returns the offset relative to that
 * head value so every on-schedule birth starts at {@code L0 = T - 1} (first unit {@code T}). Under
 * {@link MainClock} (default) no wall-clock backlog term is added; otherwise a backlog up to
 * {@link #MAX_LEAD} is added during normal ticking. Between ticks ({@link #betweenTicks}), every level
 * reads {@code T} and the first unit is {@code T + 1} due at {@code nextTickTime}. A frozen tick
 * advances no level, so the first step also starts at {@code T + 1}.
 * Feature off ({@code -Dfabrolia.orderIds=false} or {@code -Dfabrolia.d12.birthLead=false}): lead 0.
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

    /** Runs a topology rebuild between two Main ticks so newborn labels and deadlines target {@code T + 1}. */
    static void betweenTicks(Runnable rebuild) {
        if (betweenTicks) throw new IllegalStateException("nested between-ticks rebuild");
        betweenTicks = true;
        try {
            rebuild.run();
        } finally {
            betweenTicks = false;
        }
    }

    /** Main, at the level-tick head before a rebuild: ticks to add to the level's head game time. */
    static long leadTicks(ServerLevel level) {
        if (!ENABLED || level == null) return 0L;
        return leadTicks(level.getServer(), betweenTicks || !timeAdvancedAtHead(level));
    }

    /** True for every level after the overworld, which alone advances game time in its tick. */
    static boolean timeAdvancedAtHead(ServerLevel level) {
        return level.dimension() != Level.OVERWORLD;
    }

    static long leadTicks(MinecraftServer server, boolean timeTickingLevel) {
        if (!ENABLED || server == null) return 0L;
        ServerTickRateManager rate = server.tickRateManager();
        if (!rate.runsNormally()) return 0L;
        long onSchedule = timeTickingLevel ? 0L : -1L;
        // MainClock follows Main's game time rather than wall time, so never add a backlog term.
        if (MainClock.ENABLED || rate.isSprinting() || rate.isFrozen()) return onSchedule;
        long period = rate.nanosecondsPerTick();
        if (period <= 0L) return onSchedule;
        return lead(Util.getNanos() - server.getNextTickTime(), period, onSchedule);
    }

    /**
     * Main's due time for the newborn island's first unit ({@code L0 + 1}), aligning all islands across
     * levels onto Main's tick grid; returns 0 (first unit anchors the grid) if rate is abnormal or off.
     */
    static long firstDeadline(ServerLevel level, long lead) {
        if (!ENABLED || level == null) return 0L;
        MinecraftServer server = level.getServer();
        if (server == null) return 0L;
        ServerTickRateManager rate = server.tickRateManager();
        if (!rate.runsNormally() || rate.isSprinting() || rate.isFrozen()) return 0L;
        long period = rate.nanosecondsPerTick();
        if (period <= 0L) return 0L;
        long deadline = firstDeadline(server.getNextTickTime(), period, lead,
                betweenTicks || timeAdvancedAtHead(level));
        // Beyond vanilla's skip threshold there is no grid to join: let the first unit anchor it.
        if (Util.getNanos() - deadline > 1_000_000_000L + 20L * period) return 0L;
        return deadline;
    }

    /** Due time of {@code L0 + 1} = {@code nextTickTime + (L0 - T) * period}. */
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
