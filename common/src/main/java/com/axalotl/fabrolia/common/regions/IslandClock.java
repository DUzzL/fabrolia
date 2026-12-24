package com.axalotl.fabrolia.common.regions;

/**
 * A2 L-clock context resolution — the execution-context side of the island
 * getGameTime redirect (docs/ASYNC-ISLANDS.md timing model).
 *
 * <p>Vanilla already splits the clocks: {@code getGameTime()} is the monotonic
 * L-lane every relative mechanic consumes (LevelTicks trigger comparisons,
 * hopper cooldowns, brain memory expiry), while the day/weather calendar rides
 * the 26.2 clock system ({@code getOverworldClockTime()} etc. — the W lane,
 * untouched). When async islands tick independently, L-lane readers executing
 * FOR an island must see that island's logical time, not the global counter —
 * this class answers "which timeline is the current thread executing in?".
 *
 * <p>Resolution order: a region worker holding a region claim answers with the
 * claimed region's domain (covers entity phases, helper fan-out batches, and
 * queue drains — drains between units read the completed-ticks value, exactly
 * vanilla's between-ticks semantics); a unit-coordinator segment without a
 * claim answers with the published {@code currentDomain}. All other
 * Main/chunk/IO work reads real time. Domains without a dispatched unit also
 * read real time.
 */
public final class IslandClock {

    private static final ThreadLocal<net.minecraft.server.level.ServerLevel> handlingLevel =
            new ThreadLocal<>();

    /** Chunk work may execute after main has left vanilla's handling-tick
     * window. Bind the actual body, including helpers and main-thread steals. */
    public static <T> void runHandlingTick(net.minecraft.server.level.ServerLevel level,
                                         T value, java.util.function.Consumer<T> action) {
        net.minecraft.server.level.ServerLevel previous = handlingLevel.get();
        handlingLevel.set(level);
        try {
            action.accept(value);
        } finally {
            handlingLevel.set(previous);
        }
    }

    /** ServerLevel.isHandlingTick redirect (piston D1): a region worker
     *  executing an island unit of THIS level answers from its own
     *  timeline's phase window — vanilla-deterministic again instead of
     *  racing main's flag. null = caller should use the vanilla field
     *  (main thread, cross-level query, no context). */
    public static Boolean workerHandlingTick(net.minecraft.server.level.ServerLevel level) {
        if (handlingLevel.get() == level) return true;
        if (!(Thread.currentThread() instanceof RegionWorkerThread w)) {
            return null;
        }
        EpochDomain d = w.currentRegion != null && w.currentRegion.domain != null
                ? w.currentRegion.domain : w.currentDomain;
        if (d == null) {
            return null;
        }
        if (d.owner != null) {
            if (d.owner.level != level) {
                return null; // cross-level query: vanilla semantics
            }
            return d.handlingTickPhase;
        }
        // Global work outside an explicit chunk body executes in the native
        // phase. The global domain has no island unit to publish its flag.
        return null;
    }


    private IslandClock() {}

    /** The WALL clock for {@code level}, safe from any thread and any
     *  dimension. Nether/End levels carry {@code DerivedLevelData} (a wrapper
     *  around the overworld's primary data) — casting their getLevelData()
     *  to RawGameTime crashed the End ticket purge (rig r2, 2026-07-18);
     *  and calling getGameTime() from a worker context returns the island
     *  L-clock. This unwraps to the primary data's raw counter. */
    public static long wallTime(net.minecraft.server.level.ServerLevel level) {
        if (level.getLevelData() instanceof RawGameTime r) {
            return r.fabrolia$rawGameTime();
        }
        var server = level.getServer();
        if (server != null
                && server.overworld().getLevelData() instanceof RawGameTime r2) {
            return r2.fabrolia$rawGameTime();
        }
        return level.getGameTime();
    }

    /**
     * The tick of the routed island body Main is executing right now. {@code before}: what the body does belongs
     * ahead of that tick, where vanilla still reads the tick before it ({@link #callBeforeTick}).
     */
    private record RoutedOwnerTime(long tick, boolean before) {
        long time() {
            return before ? tick - 1L : tick;
        }
    }

    private static final ThreadLocal<RoutedOwnerTime> ROUTED_OWNER_TIME = new ThreadLocal<>();

    /** {@link #callWithRoutedOwnerTime(long, boolean, java.util.function.BooleanSupplier)} for a body in the tick. */
    public static boolean callWithRoutedOwnerTime(long ownerTime,
                                                  java.util.function.BooleanSupplier body) {
        return callWithRoutedOwnerTime(ownerTime, false, body);
    }

    /**
     * Runs a routed island body (command block or escalated function line) on
     * physical Main with {@code ownerTime} bound as the routing island's clock:
     * the L value ({@link #contextTime()}) the island coordinator read when it
     * routed the body and parked. -1 (the router read W) binds nothing.
     * {@code before}: it routed it from the head of its unit ({@link #beforeTick()}).
     *
     * <p>The binding is NOT a second {@link #contextTime()}: Main's
     * {@code getGameTime()} stays W, and what the body writes into a clock is
     * converted from there (scheduled-tick rebase, vibrations, entity timer
     * bases, the world border). Only the readers that vanilla evaluates in the
     * block's own tick read the binding: {@code BaseCommandBlock.performCommand}'s
     * once-per-tick guard, {@code time query gametime} and {@code schedule}
     * ({@link #scheduleBase}).
     */
    public static boolean callWithRoutedOwnerTime(long ownerTime, boolean before,
                                                  java.util.function.BooleanSupplier body) {
        if (ownerTime < 0L) {
            return body.getAsBoolean();
        }
        RoutedOwnerTime previous = ROUTED_OWNER_TIME.get();
        ROUTED_OWNER_TIME.set(new RoutedOwnerTime(ownerTime, before));
        try {
            return body.getAsBoolean();
        } finally {
            restoreRouted(previous);
        }
    }

    private static void restoreRouted(RoutedOwnerTime previous) {
        if (previous == null) {
            ROUTED_OWNER_TIME.remove();
        } else {
            ROUTED_OWNER_TIME.set(previous);
        }
    }

    /** What {@code getGameTime()} answered the routing island where it routed the body of
     *  {@link #callWithRoutedOwnerTime}, or -1 outside a routed island body. */
    public static long routedOwnerTime() {
        RoutedOwnerTime bound = ROUTED_OWNER_TIME.get();
        return bound != null ? bound.time() : -1L;
    }

    /** The tick of that island's unit, or -1: one more than {@link #routedOwnerTime()} for a body ahead of the tick. */
    static long routedOwnerTick() {
        RoutedOwnerTime bound = ROUTED_OWNER_TIME.get();
        return bound != null ? bound.tick : -1L;
    }

    /**
     * Runs what vanilla does before the level ticks although this thread is in that tick already: the
     * {@code #minecraft:tick} functions that an island runs at the head of its unit, and Main for the entities it
     * ticks itself. Vanilla has not advanced its game time there yet, so {@code getGameTime()} answers the tick
     * before, and the delays that the body starts count from it. On Main, whose {@code getGameTime()} stays W, that
     * holds for what {@link #callWithRoutedOwnerTime} names: for the tick of the island that routed the body in
     * progress, else for Main's.
     */
    static <R> R callBeforeTick(net.minecraft.server.MinecraftServer server,
                                java.util.function.Supplier<R> body) {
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

    /** Whether Main runs something that belongs ahead of the tick it is in ({@link #callBeforeTick}). */
    static boolean mainBeforeTick() {
        RoutedOwnerTime bound = ROUTED_OWNER_TIME.get();
        return bound != null && bound.before;
    }

    /**
     * The tick from which a delay counts that Main writes into a timeline which is at {@code now}: that one, or for
     * a body that belongs ahead of its tick the tick before it. A timeline that is not there yet counts from its own
     * tick, and so does one that runs on another clock.
     */
    static long delayBase(long now) {
        RoutedOwnerTime bound = ROUTED_OWNER_TIME.get();
        if (bound == null || !bound.before) return now;
        long past = now - bound.time();
        return past > 0L && past < MainClock.OVERLOAD_LAG ? bound.time() : now;
    }

    /**
     * The game time from which {@code schedule} counts {@code delay} on Main, which is at {@code wall}. The timer
     * queue runs on Main's clock, but a command of an island counts from the tick that the island runs it in, as
     * vanilla does: an island that is a tick behind has caught up when the function is due. The next run of the
     * queue is the earliest there is (vanilla's queue does not forget the id of an event it runs late). An
     * overloaded island stays behind, and one that is ahead of Main has a clock of its own: both count from Main's
     * time.
     */
    public static long scheduleBase(long wall, int delay) {
        RoutedOwnerTime bound = ROUTED_OWNER_TIME.get();
        if (bound == null) return wall;
        long behind = wall - bound.tick;
        if (behind < 0L || behind >= MainClock.OVERLOAD_LAG) return wall;
        return Math.max(bound.time(), wall + 1L - delay);
    }

    /** Island-local game time for the current execution context, or -1 when
     *  the context is global (caller falls through to the real counter).
     *  Hot path: two reference loads on worker threads, one type check on
     *  everything else; no allocation. */
    public static long contextTime() {
        return Thread.currentThread() instanceof RegionWorkerThread w ? unitTime(w) : -1L;
    }

    /** What {@code getGameTime()} answers here: {@link #contextTime()}, or the tick before it
     *  while {@link #beforeTick()}. */
    public static long gameTime() {
        if (!(Thread.currentThread() instanceof RegionWorkerThread w)) return -1L;
        long now = unitTime(w);
        return w.beforeLevelTick && now > 0L ? now - 1L : now;
    }

    /**
     * 1 while this worker handles a packet or runs a {@code #minecraft:tick} function at the head of its
     * unit, else 0. Vanilla does both before the level advances its game time, so they still read the tick
     * before: a tick they schedule with delay 1 is due in the tick that follows at once. A conversion into
     * the clock of another timeline has to count from the unit's own tick, so it adds this.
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
