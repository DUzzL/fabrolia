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

    /** Island time of the routed island body Main is executing right now. */
    private record RoutedOwnerTime(long time) {}

    private static final ThreadLocal<RoutedOwnerTime> ROUTED_OWNER_TIME = new ThreadLocal<>();

    /**
     * Runs a routed island body (command block or escalated function line) on
     * physical Main with {@code ownerTime} bound as the routing island's clock:
     * the L value ({@link #contextTime()}) the island coordinator read when it
     * routed the body and parked. -1 (the router read W) binds nothing.
     *
     * <p>The binding is NOT a second {@link #contextTime()}: Main keeps W for
     * every world effect of the body (scheduled-tick rebase, entity timer
     * bases, the W-ticked TimerQueue of {@code schedule}, the world border),
     * which all resolve the caller clock from the thread. Only the readers
     * that vanilla evaluates in the block's own tick read the binding through
     * {@link #routedOwnerTime()}: {@code BaseCommandBlock.performCommand}'s
     * once-per-tick guard and {@code time query gametime}. Deliberate
     * boundary: inside a routed island body {@code time query gametime}
     * answers the island clock L while {@code schedule} still queues in W,
     * as on an island head.
     */
    public static boolean callWithRoutedOwnerTime(long ownerTime,
                                                  java.util.function.BooleanSupplier body) {
        if (ownerTime < 0L) {
            return body.getAsBoolean();
        }
        RoutedOwnerTime previous = ROUTED_OWNER_TIME.get();
        ROUTED_OWNER_TIME.set(new RoutedOwnerTime(ownerTime));
        try {
            return body.getAsBoolean();
        } finally {
            if (previous == null) {
                ROUTED_OWNER_TIME.remove();
            } else {
                ROUTED_OWNER_TIME.set(previous);
            }
        }
    }

    /** The routing island's clock bound by {@link #callWithRoutedOwnerTime}
     *  on this thread, or -1 outside a routed island body. */
    public static long routedOwnerTime() {
        RoutedOwnerTime bound = ROUTED_OWNER_TIME.get();
        return bound != null ? bound.time : -1L;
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
     * 1 while this worker handles a packet at the head of its unit, else 0. Vanilla handles packets
     * before the level advances its game time, so they still read the tick before: a tick they
     * schedule with delay 1 is due in the tick that follows at once. A conversion into the clock of
     * another timeline has to count from the unit's own tick, so it adds this.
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
