package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.ConcurrentModificationException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * FIX11 step 7: vanilla's level order for inline command-state commands of different levels.
 *
 * <p>Vanilla ticks the levels one after the other in {@code MinecraftServer.getAllLevels()} order
 * ({@code tickChildren}), so in one tick every overworld command block runs before every nether
 * command block, and those before the end's. With coupling groups each level's command blocks are
 * one island, and each such island runs its command-state commands inline under the write lock
 * ({@link CommandState#tryIslandInline}). Two command islands of two levels run on two workers at
 * the same time, so without an order their writes of the same score interleave in arrival order:
 * an overworld block that reads {@code #x} in tick T can see a nether block's write of tick T,
 * which vanilla never shows it before tick T+1.
 *
 * <p>The token: the writes are ordered by (unit tick L, level order). Before the first inline
 * command of its unit L, the command island of level k waits until every command island of another
 * level j that has ever written inline has completed unit L (j before k) or unit L-1 (j after k).
 * Every island waits only for islands before it in that total order, so the waits have no cycle.
 * An island whose clock lags the needed tick by more than {@link #ACTIVE_TICKS} runs on another
 * timeline (an offset clock, a held or paused island) and is not waited for (counted as lagging).
 *
 * <p>The wait is bounded ({@link #WAIT_NANOS}, 10 ms), counted, and
 * falls back to the p3 behaviour (the command runs in arrival order). FIX11 c2 (A): the bound was
 * 2000; with both islands at L = W it timed out on a 4 ms overworld unit (cold code after the site
 * build) and on an overworld unit admitted 2.8 ms after the nether's, so the nether island ran its
 * writes first and tore the order for the {@link #DEGRADE_TICKS} that followed. Vanilla runs the
 * whole overworld tick before the nether's, so the wait covers the other island's unit; a fifth of a
 * tick covers a normal unit, and an overloaded one degrades after one bound. It is skipped at once when
 * the other island waits for a routed command (it waits for Main), Main wants either island's
 * claim, or Main holds every island (a held frame or a lease). After a timeout the island does not wait again for {@link #DEGRADE_TICKS} of its unit
 * ticks (an island that lags would otherwise cost the bound in every unit).
 *
 * <p>Review M1 (documented limit): the token orders inline command-state units only. It is called
 * from {@link CommandState#tryIslandInline}, its participants are islands that ran an inline
 * command, and an island that waits for a routed command is skipped. A routed command (one that
 * parks its island for Main, e.g. {@code execute if score #x o matches 1 run setblock ...}) is
 * therefore not ordered against another level's inline write of the same score in that tick: the
 * routed read can see the other level's write of the tick. FIX10 had no cross-level order at all.
 * Player criteria writes are not ordered either (FIX11-IMPL section 15, C).
 *
 * <p>FIX11 26.4 (owner question 9, option A): a pause of the waiting thread itself does not count
 * against the bound. A G1 young pause of 28 to 35 ms that fell inside an order wait used up the 10 ms
 * at once on 26.4 (FIX11-264 1.12), although the other island stood still for the same pause. The wait
 * reads the clock between short parks; a gap between two reads longer than
 * {@link #STALL_NANOS} (1 ms) is a stall of the waiter (a GC or
 * safepoint pause, or the OS did not run the thread), and the budget deadline moves by that gap
 * (counted: {@code d12OrderStalls}, {@code d12OrderStallUs}, {@code d12OrderStallMaxUs}). A hard
 * wall cap ({@link #WALL_CAP_NANOS}, 100 ms) still ends every wait,
 * stalls included (counted in {@code d12OrderTimeouts} and {@code d12OrderCapTimeouts}), so a wait
 * that meets the full 10 ms of running time tolerates stalls of up to 90 ms.
 *
 * <p>Switch: {@code -Dfabrolia.d12.levelOrder=false} keeps the counters and skips the waits.
 */
final class CommandLevelOrder {
    static final boolean ENABLED = CommandState.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.d12.levelOrder", "true"));
    static final long WAIT_NANOS = 10_000_000L;
    /** A gap between two clock reads of a wait longer than this is a stall of the waiter, not waiting. */
    static final long STALL_NANOS = 1_000_000L;
    /** Hard bound of one wait in wall time, stalls included. */
    static final long WALL_CAP_NANOS = 100_000_000L;
    /** The park between two checks of a wait. */
    static final long PARK_NANOS = 10_000L;
    /** An island whose clock lags the needed tick by more than this is not waited for. */
    static final long ACTIVE_TICKS = 2L;
    /** Unit ticks without order waits after a timeout. */
    static final long DEGRADE_TICKS = 20L;

    private CommandLevelOrder() {}

    /** Islands that ran an inline command-state command; retired ones are dropped on sight. */
    private static final Set<IslandRegistry.PIsland> PARTICIPANTS = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<ServerLevel, Integer> ORDER = new ConcurrentHashMap<>();

    static final LongAdder WAITS = new LongAdder();
    static final LongAdder WAIT_NANOS_TOTAL = new LongAdder();
    static final AtomicLong WAIT_NANOS_MAX = new AtomicLong();
    static final LongAdder TIMEOUTS = new LongAdder();
    /** Timeouts at the wall cap (a subset of {@link #TIMEOUTS}). */
    static final LongAdder CAP_TIMEOUTS = new LongAdder();
    static final LongAdder STALLS = new LongAdder();
    static final LongAdder STALL_NANOS_TOTAL = new LongAdder();
    static final AtomicLong STALL_NANOS_MAX = new AtomicLong();
    static final LongAdder SKIPS = new LongAdder();
    static final LongAdder DEGRADED = new LongAdder();
    static final LongAdder UNKNOWN_ORDER = new LongAdder();
    static final LongAdder LAGGING = new LongAdder();
    static final LongAdder AHEAD = new LongAdder();
    static final LongAdder BOTH_WROTE = new LongAdder();
    private static final AtomicLong LAST_BOTH_L = new AtomicLong(Long.MIN_VALUE);

    /** Per level: inline commands, unit ticks with at least one, most in one unit tick. */
    static final class LevelStats {
        final LongAdder inline = new LongAdder();
        final LongAdder ticks = new LongAdder();
        final AtomicLong maxPerTick = new AtomicLong();
    }

    private static final ConcurrentHashMap<String, LevelStats> LEVELS = new ConcurrentHashMap<>();

    /**
     * True when the island of level order {@code self} at unit tick {@code l} must wait for an
     * island of level order {@code other} that has completed unit {@code otherCompleted}.
     */
    static boolean mustWait(int self, long l, int other, long otherCompleted) {
        long need = other < self ? l : l - 1;
        return otherCompleted < need;
    }

    /**
     * True when an island of level order {@code other} with completed unit {@code otherCompleted}
     * lags the tick the island of order {@code self} at tick {@code l} needs by more than
     * {@link #ACTIVE_TICKS}: it runs on another timeline and is not waited for.
     */
    static boolean lagging(int self, long l, int other, long otherCompleted) {
        long need = other < self ? l : l - 1;
        return otherCompleted < need - ACTIVE_TICKS;
    }

    /**
     * Region worker, inside the unit of {@code island} at tick {@code l}, before the write lock of
     * an inline command-state command. Waits (bounded) for the islands before it in the order.
     */
    static void beforeInline(IslandRegistry.PIsland island, long l) {
        if (!ENABLED || island.commandStateLastL == l || PARTICIPANTS.isEmpty()) return;
        ServerLevel level = island.domainLevel();
        if (level == null) return;
        if (l < island.commandStateOrderDegradedUntil) {
            DEGRADED.increment();
            return;
        }
        // Review M2: a lessee (or anything running while Main holds every island) would wait for
        // islands Main holds, spin the whole bound and degrade the token for DEGRADE_TICKS.
        if (IslandCommands.mainHoldsIslands()) {
            SKIPS.increment();
            return;
        }
        int self = order(level);
        if (self < 0) {
            UNKNOWN_ORDER.increment();
            return;
        }
        Wait wait = null;
        for (IslandRegistry.PIsland other : PARTICIPANTS) {
            if (other == island) continue;
            if (other.retired) {
                PARTICIPANTS.remove(other);
                continue;
            }
            ServerLevel otherLevel = other.domainLevel();
            if (otherLevel == null || otherLevel == level) continue;
            int o = order(otherLevel);
            if (o < 0) {
                UNKNOWN_ORDER.increment();
                continue;
            }
            long completed = other.logicalTick;
            if (!mustWait(self, l, o, completed)) continue;
            if (lagging(self, l, o, completed)) {
                LAGGING.increment();
                continue;
            }
            if (other.hasRoutedWaiter() || other.mainInterest() || island.mainInterest()) {
                SKIPS.increment();
                continue;
            }
            if (wait == null) {
                wait = new Wait(SYSTEM_CLOCK, WAIT_NANOS, WALL_CAP_NANOS, STALL_NANOS);
                WAITS.increment();
            }
            final int otherOrder = o;
            int stallsBefore = wait.stalls;
            Outcome outcome = wait.await(
                    () -> mustWait(self, l, otherOrder, other.logicalTick),
                    () -> other.retired || other.hasRoutedWaiter() || other.mainInterest()
                            || island.mainInterest());
            if (outcome == Outcome.SKIPPED) {
                SKIPS.increment();
            } else if (outcome != Outcome.DONE) {
                TIMEOUTS.increment();
                if (outcome == Outcome.CAP_TIMEOUT) CAP_TIMEOUTS.increment();
                island.commandStateOrderDegradedUntil = l + DEGRADE_TICKS;
                if (ClockTrace.ENABLED) {
                    ClockTrace.orderTimeout(island, l, other, wait.elapsed(), wait.stallNanos, outcome.name());
                }
                note(wait);
                return;
            }
            if (ClockTrace.ENABLED && wait.stalls > stallsBefore) {
                ClockTrace.orderStall(island, l, other, wait.stallNanos, wait.stallMaxNanos);
            }
        }
        if (wait != null) note(wait);
    }

    private static void note(Wait wait) {
        long nanos = wait.elapsed();
        WAIT_NANOS_TOTAL.add(nanos);
        WAIT_NANOS_MAX.accumulateAndGet(nanos, Math::max);
        if (wait.stalls > 0) {
            STALLS.add(wait.stalls);
            STALL_NANOS_TOTAL.add(wait.stallNanos);
            STALL_NANOS_MAX.accumulateAndGet(wait.stallMaxNanos, Math::max);
        }
    }

    /** How a wait for one other island ended. */
    enum Outcome { DONE, SKIPPED, TIMEOUT, CAP_TIMEOUT }

    /** Time source and park of the order wait; tests drive {@link Wait} with their own. */
    interface WaitClock {
        long nanoTime();

        void park(long nanos);
    }

    static final WaitClock SYSTEM_CLOCK = new WaitClock() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public void park(long nanos) {
            LockSupport.parkNanos(nanos);
        }
    };

    /**
     * One island's order wait in one unit: one budget and one wall cap for all the islands it waits
     * for in turn. A gap between two clock reads longer than the stall threshold means the waiter did
     * not run (a GC or safepoint pause stops every thread, the other island included; or the OS did not
     * schedule the waiter): the gap beyond the park moves the budget deadline and is counted, so only
     * the time the waiter ran and found the other island still behind counts against the budget. The
     * wall cap counts everything.
     */
    static final class Wait {
        private final WaitClock clock;
        private final long stallThreshold;
        final long start;
        private final long capDeadline;
        private long deadline;
        private long last;
        int stalls;
        long stallNanos;
        long stallMaxNanos;

        Wait(WaitClock clock, long budgetNanos, long wallCapNanos, long stallThresholdNanos) {
            this.clock = clock;
            this.stallThreshold = stallThresholdNanos;
            this.start = clock.nanoTime();
            this.deadline = start + budgetNanos;
            this.capDeadline = start + Math.max(budgetNanos, wallCapNanos);
            this.last = start;
        }

        /** Waits while {@code pending} holds; {@code skip} ends the wait early (Main wants an island). */
        Outcome await(BooleanSupplier pending, BooleanSupplier skip) {
            while (pending.getAsBoolean()) {
                if (skip.getAsBoolean()) return Outcome.SKIPPED;
                long now = clock.nanoTime();
                long gap = now - last;
                last = now;
                if (gap > stallThreshold) {
                    long excluded = gap - PARK_NANOS;
                    deadline += excluded;
                    stalls++;
                    stallNanos += excluded;
                    if (excluded > stallMaxNanos) stallMaxNanos = excluded;
                }
                if (now - capDeadline > 0) return Outcome.CAP_TIMEOUT;
                if (now - deadline > 0) return Outcome.TIMEOUT;
                clock.park(PARK_NANOS);
            }
            return Outcome.DONE;
        }

        /** Wall time since the wait began. */
        long elapsed() {
            return clock.nanoTime() - start;
        }
    }

    /** Region worker, inside the unit of {@code island} at tick {@code l}: an inline command ran. */
    static void noteInline(IslandRegistry.PIsland island, long l) {
        ServerLevel level = island.domainLevel();
        LevelStats stats = level == null ? null : LEVELS.computeIfAbsent(levelKey(level), k -> new LevelStats());
        if (island.commandStateLastL != l) {
            // Published before the others are read: of two islands that both write in tick l at
            // least one sees the other (the CAS below counts the tick once).
            island.commandStateLastL = l;
            island.commandStateUnitCount = 0;
            PARTICIPANTS.add(island);
            if (stats != null) stats.ticks.increment();
            for (IslandRegistry.PIsland other : PARTICIPANTS) {
                if (other == island || other.retired) continue;
                ServerLevel otherLevel = other.domainLevel();
                if (otherLevel == null || otherLevel == level) continue;
                long last = other.commandStateLastL;
                if (last == l) {
                    if (LAST_BOTH_L.getAndAccumulate(l, Math::max) < l) BOTH_WROTE.increment();
                } else if (last > l) {
                    AHEAD.increment();
                }
            }
        }
        int n = ++island.commandStateUnitCount;
        if (stats != null) {
            stats.inline.increment();
            stats.maxPerTick.accumulateAndGet(n, Math::max);
        }
    }

    /** Main: a level is gone. The others get their order anew: a later level may take a place in the map. */
    static void forget(ServerLevel level) {
        PARTICIPANTS.removeIf(island -> island.domainLevel() == level);
        ORDER.clear();
        LEVELS.remove(levelKey(level));
    }

    /** Main, scheduler stop: every island is gone. */
    static void reset() {
        PARTICIPANTS.clear();
        ORDER.clear();
    }

    private static String levelKey(ServerLevel level) {
        var key = level.dimension();
        return key != null ? key.identifier().toString() : "level@" + System.identityHashCode(level);
    }

    /** Position of {@code level} in vanilla's level tick order, or -1 when it cannot be read. */
    static int order(ServerLevel level) {
        Integer o = ORDER.get(level);
        if (o != null) return o;
        MinecraftServer server = level.getServer();
        if (server == null) return -1;
        try {
            // The level map changes only when a dimension is created at run time (rare); a
            // concurrent change leaves the order unknown for this call (counted, no wait).
            int i = 0;
            for (ServerLevel l : server.getAllLevels()) {
                ORDER.putIfAbsent(l, i++);
            }
        } catch (ConcurrentModificationException e) {
            return -1;
        }
        o = ORDER.get(level);
        return o == null ? -1 : o;
    }

    static String diagnostics() {
        StringBuilder b = new StringBuilder(" d12LevelOrder=").append(ENABLED)
                .append(" d12OrderWaits=").append(WAITS.sum())
                .append(" d12OrderWaitUs=").append(WAIT_NANOS_TOTAL.sum() / 1_000)
                .append(" d12OrderWaitMaxUs=").append(WAIT_NANOS_MAX.get() / 1_000)
                .append(" d12OrderTimeouts=").append(TIMEOUTS.sum())
                .append(" d12OrderCapTimeouts=").append(CAP_TIMEOUTS.sum())
                .append(" d12OrderStalls=").append(STALLS.sum())
                .append(" d12OrderStallUs=").append(STALL_NANOS_TOTAL.sum() / 1_000)
                .append(" d12OrderStallMaxUs=").append(STALL_NANOS_MAX.get() / 1_000)
                .append(" d12OrderSkips=").append(SKIPS.sum())
                .append(" d12OrderDegraded=").append(DEGRADED.sum())
                .append(" d12OrderUnknown=").append(UNKNOWN_ORDER.sum())
                .append(" d12OrderLagging=").append(LAGGING.sum())
                .append(" d12OrderAhead=").append(AHEAD.sum())
                .append(" d12BothWroteTicks=").append(BOTH_WROTE.sum());
        if (!LEVELS.isEmpty()) {
            b.append(" d12LevelInline=");
            // level:inline/ticks/maxPerTick
            LEVELS.forEach((k, v) -> b.append(k).append(':').append(v.inline.sum()).append('/')
                    .append(v.ticks.sum()).append('/').append(v.maxPerTick.get()).append(','));
        }
        return b.toString();
    }
}
