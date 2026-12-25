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
 * Vanilla's level order ({@code MinecraftServer.getAllLevels()}) for inline command-state units
 * across levels ({@link CommandState#tryIslandInline}). Before its first inline command at tick L,
 * a level-k island waits until every other inline-writing level j has finished L (j < k) or L-1
 * (j > k), skipping islands lagging beyond {@link #ACTIVE_TICKS}, routed waiters, or Main interest.
 * Waits are bounded by {@link #WAIT_NANOS} of running time (gaps &gt; {@link #STALL_NANOS} are
 * GC/OS stalls and shift the deadline up to {@link #WALL_CAP_NANOS}) and degrade for
 * {@link #DEGRADE_TICKS} after a timeout. Orders inline units only (not routed commands or player
 * criteria writes). Switch: {@code -Dfabrolia.d12.levelOrder=false}.
 */
final class CommandLevelOrder {
    static final boolean ENABLED = CommandState.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.d12.levelOrder", "true"));
    static final long WAIT_NANOS = 10_000_000L;
    static final long STALL_NANOS = 1_000_000L;
    static final long WALL_CAP_NANOS = 100_000_000L;
    static final long PARK_NANOS = 10_000L;
    static final long ACTIVE_TICKS = 2L;
    static final long DEGRADE_TICKS = 20L;

    private CommandLevelOrder() {}

    /** Islands that ran an inline command-state command; retired ones are dropped on sight. */
    private static final Set<IslandRegistry.PIsland> PARTICIPANTS = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<ServerLevel, Integer> ORDER = new ConcurrentHashMap<>();

    static final LongAdder WAITS = new LongAdder();
    static final LongAdder WAIT_NANOS_TOTAL = new LongAdder();
    static final AtomicLong WAIT_NANOS_MAX = new AtomicLong();
    static final LongAdder TIMEOUTS = new LongAdder();
    /** Timeouts at the wall cap (subset of {@link #TIMEOUTS}). */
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

    static final class LevelStats {
        final LongAdder inline = new LongAdder();
        final LongAdder ticks = new LongAdder();
        final AtomicLong maxPerTick = new AtomicLong();
    }

    private static final ConcurrentHashMap<String, LevelStats> LEVELS = new ConcurrentHashMap<>();

    static boolean mustWait(int self, long l, int other, long otherCompleted) {
        long need = other < self ? l : l - 1;
        return otherCompleted < need;
    }

    /** True when {@code other} lags the needed tick by more than {@link #ACTIVE_TICKS} (different timeline). */
    static boolean lagging(int self, long l, int other, long otherCompleted) {
        long need = other < self ? l : l - 1;
        return otherCompleted < need - ACTIVE_TICKS;
    }

    /** Worker, before the write lock of an inline command: bounded wait for earlier levels. */
    static void beforeInline(IslandRegistry.PIsland island, long l) {
        if (!ENABLED || island.commandStateLastL == l || PARTICIPANTS.isEmpty()) return;
        ServerLevel level = island.domainLevel();
        if (level == null) return;
        if (l < island.commandStateOrderDegradedUntil) {
            DEGRADED.increment();
            return;
        }
        // Skip while Main holds every island (e.g. a lessee) so we don't spin the bound and degrade.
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

    enum Outcome { DONE, SKIPPED, TIMEOUT, CAP_TIMEOUT }

    /** Clock and park hook for {@link Wait}; tests supply a fake clock. */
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
     * Bounded order wait with one budget and one wall cap across all waited-for islands.
     * Gaps beyond {@code stallThreshold} (GC/OS pauses) shift the budget deadline; the wall cap counts everything.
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

        long elapsed() {
            return clock.nanoTime() - start;
        }
    }

    /** Worker: record an inline command at tick {@code l}. */
    static void noteInline(IslandRegistry.PIsland island, long l) {
        ServerLevel level = island.domainLevel();
        LevelStats stats = level == null ? null : LEVELS.computeIfAbsent(levelKey(level), k -> new LevelStats());
        if (island.commandStateLastL != l) {
            // Publish before reading others so of two concurrent writers at tick l, at least one sees the other.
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

    /** Main: drop a removed level and recompute order lazily. */
    static void forget(ServerLevel level) {
        PARTICIPANTS.removeIf(island -> island.domainLevel() == level);
        ORDER.clear();
        LEVELS.remove(levelKey(level));
    }

    /** Main, scheduler stop: drop all islands and cached order. */
    static void reset() {
        PARTICIPANTS.clear();
        ORDER.clear();
    }

    private static String levelKey(ServerLevel level) {
        var key = level.dimension();
        return key != null ? key.identifier().toString() : "level@" + System.identityHashCode(level);
    }

    /** Position of {@code level} in vanilla's level tick order, or -1 if unavailable. */
    static int order(ServerLevel level) {
        Integer o = ORDER.get(level);
        if (o != null) return o;
        MinecraftServer server = level.getServer();
        if (server == null) return -1;
        try {
            // Dynamic dimension addition can mutate the level map; leave order unknown for this call.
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
