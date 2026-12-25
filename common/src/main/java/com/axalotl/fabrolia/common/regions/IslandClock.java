package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Execution-context resolution for island L-clocks ({@code getGameTime()}).
 *
 * <p>Relative mechanics consume {@code getGameTime()} (L-lane), while calendar/weather use the W-lane.
 * Region workers holding a region claim read that region's domain clock; unit-coordinator segments
 * without a claim read {@code currentDomain}. Main, chunk/IO work, and domains without a dispatched
 * unit fall through to real time.
 */
public final class IslandClock {

    private static final ThreadLocal<ServerLevel> handlingLevel = new ThreadLocal<>();

    /** Binds {@code level} as handling-tick for chunk work that runs after Main leaves vanilla's window. */
    public static <T> void runHandlingTick(ServerLevel level, T value, Consumer<T> action) {
        ServerLevel previous = handlingLevel.get();
        handlingLevel.set(level);
        try {
            action.accept(value);
        } finally {
            handlingLevel.set(previous);
        }
    }

    /**
     * {@code ServerLevel.isHandlingTick} redirect: returns the worker's island phase flag, or {@code null} for vanilla.
     */
    public static Boolean workerHandlingTick(ServerLevel level) {
        if (handlingLevel.get() == level) return true;
        if (!(Thread.currentThread() instanceof RegionWorkerThread w)) return null;
        EpochDomain d = w.currentRegion != null && w.currentRegion.domain != null
                ? w.currentRegion.domain : w.currentDomain;
        if (d == null) return null;
        if (d.owner != null) {
            if (d.owner.level != level) return null;
            return d.handlingTickPhase;
        }
        return null;
    }

    private IslandClock() {}

    /** Wall clock for {@code level}, safe from any thread/dimension (unwraps {@code DerivedLevelData}). */
    public static long wallTime(ServerLevel level) {
        if (level.getLevelData() instanceof RawGameTime r) return r.fabrolia$rawGameTime();
        var server = level.getServer();
        if (server != null && server.overworld().getLevelData() instanceof RawGameTime r2) {
            return r2.fabrolia$rawGameTime();
        }
        return level.getGameTime();
    }

    /** Tick of the routed island body Main is running; {@code before} reads {@code tick - 1} (ahead of level tick). */
    private record RoutedOwnerTime(long tick, boolean before) {
        long time() {
            return before ? tick - 1L : tick;
        }
    }

    private static final ThreadLocal<RoutedOwnerTime> ROUTED_OWNER_TIME = new ThreadLocal<>();

    public static boolean callWithRoutedOwnerTime(long ownerTime, BooleanSupplier body) {
        return callWithRoutedOwnerTime(ownerTime, false, body);
    }

    /**
     * Runs a routed island body on Main with {@code ownerTime} bound as the routing island's L-clock
     * (-1 binds nothing; {@code before} marks head-of-unit bodies). Main's {@code getGameTime()} stays W;
     * only {@code BaseCommandBlock}, {@code time query gametime}, and {@code schedule} read this binding.
     */
    public static boolean callWithRoutedOwnerTime(long ownerTime, boolean before, BooleanSupplier body) {
        if (ownerTime < 0L) return body.getAsBoolean();
        RoutedOwnerTime previous = ROUTED_OWNER_TIME.get();
        ROUTED_OWNER_TIME.set(new RoutedOwnerTime(ownerTime, before));
        try {
            return body.getAsBoolean();
        } finally {
            restoreRouted(previous);
        }
    }

    private static void restoreRouted(RoutedOwnerTime previous) {
        if (previous == null) ROUTED_OWNER_TIME.remove();
        else ROUTED_OWNER_TIME.set(previous);
    }

    public static long routedOwnerTime() {
        RoutedOwnerTime bound = ROUTED_OWNER_TIME.get();
        return bound != null ? bound.time() : -1L;
    }

    static long routedOwnerTick() {
        RoutedOwnerTime bound = ROUTED_OWNER_TIME.get();
        return bound != null ? bound.tick : -1L;
    }

    /**
     * Runs pre-level-tick work ({@code #minecraft:tick} functions) after the tick has started, so
     * {@code getGameTime()} and started delays read {@code tick - 1} as in vanilla.
     */
    static <R> R callBeforeTick(MinecraftServer server, Supplier<R> body) {
        if (Thread.currentThread() instanceof RegionWorkerThread w) {
            boolean outer = w.beforeLevelTick;
            w.beforeLevelTick = true;
            try {
                return body.get();
            } finally {
                w.beforeLevelTick = outer;
            }
        }
        RoutedOwnerTime outer = ROUTED_OWNER_TIME.get();
        ROUTED_OWNER_TIME.set(new RoutedOwnerTime(outer != null ? outer.tick : wallTime(server.overworld()), true));
        try {
            return body.get();
        } finally {
            restoreRouted(outer);
        }
    }

    static boolean mainBeforeTick() {
        RoutedOwnerTime bound = ROUTED_OWNER_TIME.get();
        return bound != null && bound.before;
    }

    /** Delay base for a Main write into a timeline at {@code now}: {@code tick - 1} during {@link #callBeforeTick}. */
    static long delayBase(long now) {
        RoutedOwnerTime bound = ROUTED_OWNER_TIME.get();
        if (bound == null || !bound.before) return now;
        long past = now - bound.time();
        return past > 0L && past < MainClock.OVERLOAD_LAG ? bound.time() : now;
    }

    /**
     * Game time from which {@code schedule} counts {@code delay} on Main at {@code wall}.
     * Uses the routed island's tick unless overloaded or ahead of Main, clamped to the next queue run.
     */
    public static long scheduleBase(long wall, int delay) {
        RoutedOwnerTime bound = ROUTED_OWNER_TIME.get();
        if (bound == null) return wall;
        long behind = wall - bound.tick;
        if (behind < 0L || behind >= MainClock.OVERLOAD_LAG) return wall;
        return Math.max(bound.time(), wall + 1L - delay);
    }

    /** Island-local game time for this context, or -1 for global (hot path: no allocation). */
    public static long contextTime() {
        return Thread.currentThread() instanceof RegionWorkerThread w ? unitTime(w) : -1L;
    }

    /** {@link #contextTime()}, minus 1 while {@link #beforeTick()}. */
    public static long gameTime() {
        if (!(Thread.currentThread() instanceof RegionWorkerThread w)) return -1L;
        long now = unitTime(w);
        return w.beforeLevelTick && now > 0L ? now - 1L : now;
    }

    /**
     * 1 while a worker runs head-of-unit packets or {@code #minecraft:tick} functions (vanilla reads tick - 1), else 0.
     */
    static long beforeTick() {
        return Thread.currentThread() instanceof RegionWorkerThread w && w.beforeLevelTick ? 1L : 0L;
    }

    private static long unitTime(RegionWorkerThread w) {
        Region r = w.currentRegion;
        EpochDomain d = r != null ? r.domain : w.currentDomain;
        if (d != null) {
            long t = d.unitGameTime;
            if (t != 0L) return t;
        }
        return -1L;
    }
}
