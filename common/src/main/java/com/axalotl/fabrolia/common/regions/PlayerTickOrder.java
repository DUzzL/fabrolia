package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CommandBlock;
import net.minecraft.world.level.block.entity.CommandBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * The players of an island tick L after the commands of tick L that can observe them, and the commands
 * of L+1 that can observe them run after their tick L.
 *
 * <p>Vanilla ({@code MinecraftServer.tickChildren}) runs the {@code #tick} functions, then each level
 * whole (command blocks, then the entities with {@code ServerPlayer.tick}), then in the connection tick
 * every player's {@code doTick} (air, damage, death and their criteria). So a command of T sees each
 * player as of its {@code doTick} of T-1, and a {@code tp} or {@code kill} of T precedes the
 * {@code doTick} of T. In Fabrolia both player halves run in the unit of the player's island, and Main
 * runs a command of another island under the all-island fence, bound to that island's tick. Only
 * commands that can observe a player ({@link PlayerObservation}) are ordered:
 * <ul>
 * <li>Observers are the islands that ran such a command block run (or the chain behind it), escalated a
 * function pass or routed such a body in the last {@link #OBSERVER_KEEP_NANOS}. Every island publishes
 * {@code commandsDoneL} right before its entity phase; its routed commands have completed by then.
 * <li>{@link #beforeEntityPhase}: an island with players parks until the observers published L (an
 * observer only for those of the same or an earlier level; {@link CommandLevelOrder} orders later ones).
 * Parked, it acknowledges Main's fence frames. At most {@code workers - 1} islands park at once.
 * <li>{@link #deferRouted}: Main defers a routed observing body of L+1 while an island with players has
 * not run its {@code doTick} of L. Such a body takes no fence lease either ({@link #mustWaitForPlayers}).
 * <li>{@link #beforeMainHead}: Main's {@code #tick} head of T+1 waits for the {@code doTick} of T when a
 * Main-resident root can observe a player.
 * <li>{@link #beforeConnections}: Main's connection tick waits for the observers before it ticks players
 * itself, and for those whose commands can move or kill a player while any player is online.
 * <li>{@link #markArrivals}: the unit in whose chunks a player between island owners stands is ordered
 * like one with players.
 * </ul>
 *
 * <p>Deviations from vanilla: for an observer on a later level, vanilla runs the commands between the
 * player's {@code ServerPlayer.tick} and its {@code doTick}. Here an island that is no observer runs both
 * after them ({@code ServerPlayer.tick} and the island's entities are seen one tick early), and an observer
 * island runs both before them. The exact order would need that command to run while the player is in phase
 * {@code EARLY_DONE}, which Main's disconnect path does not allow. Not covered: commands run in the entity
 * phase (command-block minecarts), and the first observing run of an island after
 * {@link #OBSERVER_KEEP_NANOS} without one.
 *
 * <p>Every wait is bounded by {@link #WAIT_NANOS}, then the waiter goes on (counted). Fence frames and
 * stalls of the parked thread (GC, not scheduled: gaps over {@link #PARK_STALL_NANOS}) do not count against
 * a park's bound, up to {@link #PARK_WALL_CAP_NANOS} outside frames. An island lagging by more than
 * {@link #ACTIVE_TICKS} runs on another timeline and is not waited for.
 *
 * <p>Switch: {@code -Dfabrolia.d12.playerOrder=false}.
 */
public final class PlayerTickOrder {
    static final boolean ENABLED = CommandState.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.d12.playerOrder", "true"));
    static final long WAIT_NANOS = 50_000_000L;
    /** A longer gap between two clock reads of a park is a stall (as {@code CommandLevelOrder.STALL_NANOS}). */
    static final long PARK_STALL_NANOS = 1_000_000L;
    /** Hard bound of one park outside frames, stalls included. */
    static final long PARK_WALL_CAP_NANOS = 140_000_000L;
    /** An island that ran a command this recently observes players. */
    static final long OBSERVER_KEEP_NANOS = 60_000_000_000L;
    /** An observer whose clock lags the needed tick by more than this is not waited for. */
    static final long ACTIVE_TICKS = 2L;

    private static final Set<IslandRegistry.PIsland> OBSERVERS = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger PARKED = new AtomicInteger();

    static final LongAdder PARK_CHECKS = new LongAdder();
    static final LongAdder PARKS = new LongAdder();
    static final LongAdder PARK_NANOS = new LongAdder();
    static final AtomicLong PARK_MAX_NANOS = new AtomicLong();
    static final LongAdder PARK_TIMEOUTS = new LongAdder();
    static final LongAdder PARK_MAIN_CLAIMS = new LongAdder();
    static final LongAdder PARK_CAPPED = new LongAdder();
    static final LongAdder LAGGING = new LongAdder();
    static final LongAdder FRAMES = new LongAdder();
    static final LongAdder ARRIVALS = new LongAdder();
    static final LongAdder OVERTAKEN = new LongAdder();
    static final LongAdder MAIN_TICKED_BEFORE = new LongAdder();
    /** Park time without fence frames and stalls: what the bound applies to. */
    static final LongAdder PARK_CHARGED_NANOS = new LongAdder();
    static final AtomicLong PARK_CHARGED_MAX_NANOS = new AtomicLong();
    static final LongAdder PARK_FRAME_NANOS = new LongAdder();
    /** Stalls of the parked thread, excluded from the park's bound. */
    static final LongAdder PARK_STALLS = new LongAdder();
    static final LongAdder PARK_STALL_NANOS_TOTAL = new LongAdder();
    static final AtomicLong PARK_STALL_MAX_NANOS = new AtomicLong();
    /** Parks that ended on the hard cap (also in {@link #PARK_TIMEOUTS}). */
    static final LongAdder PARK_CAP_TIMEOUTS = new LongAdder();
    /** Parks that ended because their island had no player left. */
    static final LongAdder PARK_NO_PLAYERS = new LongAdder();
    /** Main's waits for several islands' claims that gave way to a park ({@link #awaitParkForMain}). */
    static final LongAdder MAIN_PARK_YIELDS = new LongAdder();
    /** The part of {@link #MAIN_PARK_YIELDS} from the per-level quiesce. */
    static final LongAdder MAIN_PARK_YIELDS_LEVEL_QUIESCE = new LongAdder();
    static final LongAdder MAIN_PARK_YIELD_NANOS = new LongAdder();
    static final AtomicLong MAIN_PARK_YIELD_MAX_NANOS = new AtomicLong();
    static final LongAdder MAIN_PARK_YIELD_TIMEOUTS = new LongAdder();
    /** Diagnostic: the state of the last park that ended on its bound. */
    static volatile String lastParkTimeout = "-";
    /** Routed bodies deferred for the players' doTick. */
    static final LongAdder DEFERS = new LongAdder();
    static final LongAdder DEFER_NANOS = new LongAdder();
    static final AtomicLong DEFER_MAX_NANOS = new AtomicLong();
    static final LongAdder DEFER_TIMEOUTS = new LongAdder();
    static final AtomicInteger DEFERRED = new AtomicInteger();
    static final LongAdder DEFER_NUDGES = new LongAdder();
    /**
     * The earliest bound of a deferred body (nanoTime, just past it), or {@code Long.MAX_VALUE}: Main's
     * park between ticks ends there ({@link #clampTaskWait}, {@link #afterTaskWait}).
     */
    static final AtomicLong DEFER_WAKE_AT = new AtomicLong(Long.MAX_VALUE);
    /** Main woke at a deferral's bound and queued the routed drain. */
    static final LongAdder DEFER_BOUND_WAKES = new LongAdder();
    /** How far past its bound a deferral ended, at most. */
    static final AtomicLong DEFER_OVER_MAX_NANOS = new AtomicLong();
    /** Main's connection tick waits for the observers before the players it ticks. */
    static final LongAdder MAIN_PLAYER_WAITS = new LongAdder();
    static final LongAdder MAIN_PLAYER_WAIT_NANOS = new LongAdder();
    static final AtomicLong MAIN_PLAYER_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder MAIN_PLAYER_TIMEOUTS = new LongAdder();
    /** Main's connection tick waits for the observers that can move a player. */
    static final LongAdder MOVER_WAITS = new LongAdder();
    static final LongAdder MOVER_WAIT_NANOS = new LongAdder();
    static final AtomicLong MOVER_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder MOVER_TIMEOUTS = new LongAdder();
    /** Mover waits skipped: inside a success body, a fence window or a held claim. */
    static final LongAdder MOVER_SKIPS = new LongAdder();
    /** Main's #tick head waits for the players' doTick of the previous tick. */
    static final LongAdder HEAD_CHECKS = new LongAdder();
    /** Head waits skipped: inside a success body, a fence window or a held claim. */
    static final LongAdder HEAD_SKIPS = new LongAdder();
    static final LongAdder HEAD_WAITS = new LongAdder();
    static final LongAdder HEAD_WAIT_NANOS = new LongAdder();
    static final AtomicLong HEAD_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder HEAD_TIMEOUTS = new LongAdder();
    /**
     * Detectors as Main runs an observing routed body of tick L: an island with players had not run its
     * doTick of L-1 yet (seen one tick early), or had already run that of L (seen one tick late).
     */
    static final LongAdder OBSERVING_RUNS = new LongAdder();
    static final LongAdder OBSERVED_BEFORE_PLAYER = new LongAdder();
    static final LongAdder OBSERVED_AFTER_PLAYER = new LongAdder();

    /** Main's last tick whose arrivals {@link #markArrivals} marked. */
    private static volatile long markedTick = Long.MIN_VALUE;

    private PlayerTickOrder() {}

    /** Region worker, before {@code island} routes {@code inv}: an observer if that body can observe a player. */
    static void noteRouted(IslandRegistry.PIsland island, IslandCommands.Invocation inv) {
        if (!ENABLED || island == null || inv == null) return;
        if (observes(inv)) noteObserver(island, moves(inv));
    }

    /** Whether the routed body {@code inv}, which can observe a player, can move or kill one. */
    static boolean moves(IslandCommands.Invocation inv) {
        byte known = inv.movesPlayers;
        if (known == 1) return true;
        if (known == 2) return false;
        boolean moves = !"command_block".equals(inv.sourceKind) || PlayerObservation.movesPlayer(inv.command);
        inv.movesPlayers = moves ? (byte) 1 : (byte) 2;
        return moves;
    }

    /** Whether the routed body {@code inv} can observe a player now. */
    static boolean observes(IslandCommands.Invocation inv) {
        byte known = inv.observesPlayers;
        if (known == 1) return true;
        if (known == 2) return false;
        boolean observes = !"command_block".equals(inv.sourceKind)
                || PlayerObservation.observes(inv.command, false);
        // A bare word can name a player who logs in later; only a fixed verdict is kept.
        if (observes || PlayerObservation.scan(inv.command, false).names().length == 0) {
            inv.observesPlayers = observes ? (byte) 1 : (byte) 2;
        }
        return observes;
    }

    /** An island with players whose doTick of tick {@code l} has not run, and that is not lagging. */
    private static boolean playersBehind(long l, boolean countLagging) {
        for (RegionizedServer rs : RegionScheduler.publishedLevels()) {
            for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
                if (island.retired || !hasPlayers(island)) continue;
                long done = Math.max(island.logicalTick, island.playersDoneL);
                if (done >= l) continue;
                if (done < l - ACTIVE_TICKS) {
                    if (countLagging) LAGGING.increment();
                    continue;
                }
                return true;
            }
        }
        return false;
    }

    /**
     * Region worker, before a routed body may run in its island's fence lease: the lease would hold the
     * island of a player whose doTick is still due; the queued path defers the body instead.
     */
    static boolean mustWaitForPlayers(IslandCommands.Invocation inv, long ownerTime) {
        return ENABLED && ownerTime != Long.MIN_VALUE && observes(inv) && playersBehind(ownerTime - 1, false);
    }

    /** {@link #deferRouted} without side effects, for a check before a bounded drain takes its fence. */
    static boolean deferredNow(IslandCommands.Invocation inv, long ownerTime, long now) {
        if (!ENABLED || ownerTime == Long.MIN_VALUE) return false;
        if (!(observes(inv) && playersBehind(ownerTime - 1, false))) return false;
        long since = inv.deferSince;
        return since == 0L || since != -1L && now - since <= WAIT_NANOS;
    }

    /**
     * Physical Main, draining the routed batch: true when {@code inv}, bound to its island's tick
     * {@code ownerTime}, must wait for a player's doTick of {@code ownerTime - 1}. It stays queued (its
     * island parked) while the others run. After {@link #WAIT_NANOS} it runs, at the latest at Main's next drain.
     */
    static boolean deferRouted(IslandCommands.Invocation inv, long ownerTime, long now) {
        if (!ENABLED || ownerTime == Long.MIN_VALUE) return false;
        boolean wait = observes(inv) && playersBehind(ownerTime - 1, false);
        long since = inv.deferSince;
        if (wait) {
            if (since == 0L) {
                inv.deferSince = now;
                DEFERS.increment();
                DEFERRED.incrementAndGet();
                if (ClockTrace.ENABLED) ClockTrace.routedDeferred(ownerTime, inv.sourceIslandId, inv.command);
                armDeferralBound(now + WAIT_NANOS);
                return true;
            }
            if (now - since <= WAIT_NANOS) {
                // A wake that fired for an earlier bound cleared the mark: keep this one's.
                armDeferralBound(since + WAIT_NANOS);
                return true;
            }
            DEFER_TIMEOUTS.increment();
            DEFER_OVER_MAX_NANOS.accumulateAndGet(now - since - WAIT_NANOS, Math::max);
        }
        if (since != 0L && since != -1L) {
            long waited = now - since;
            DEFER_NANOS.add(waited);
            DEFER_MAX_NANOS.accumulateAndGet(waited, Math::max);
            DEFERRED.decrementAndGet();
            inv.deferSince = -1L;
        }
        return false;
    }

    private static void armDeferralBound(long bound) {
        DEFER_WAKE_AT.accumulateAndGet(bound + 1L, Math::min);
    }

    /** Physical Main, in {@code MinecraftServer.waitForTasks}: the park, cut to the earliest deferral bound. */
    public static long clampTaskWait(long parkNanos) {
        long at = DEFER_WAKE_AT.get();
        if (at == Long.MAX_VALUE) return parkNanos;
        long left = at - System.nanoTime();
        return left < parkNanos ? Math.max(0L, left) : parkNanos;
    }

    /** Physical Main, right after that park: at a deferral bound, queues the routed drain. */
    public static void afterTaskWait(MinecraftServer server) {
        long at = DEFER_WAKE_AT.get();
        if (at == Long.MAX_VALUE || System.nanoTime() - at < 0) return;
        if (!DEFER_WAKE_AT.compareAndSet(at, Long.MAX_VALUE)) return;
        if (DEFERRED.get() <= 0 || !IslandCommands.hasRoutedPending()) return;
        DEFER_BOUND_WAKES.increment();
        queueRoutedDrain(server);
    }

    /**
     * Region worker, right after the late turns of {@code island}'s players: publishes their doTick and
     * asks Main to drain the routed bodies deferred for it.
     */
    static void afterPlayersLate(IslandRegistry.PIsland island) {
        if (!ENABLED || island == null || island.playerStates.isEmpty()) return;
        island.playersDoneL = island.logicalTick + 1;
        if (DEFERRED.get() <= 0) return;
        var server = RegionScheduler.getServer();
        if (server == null) return;
        DEFER_NUDGES.increment();
        queueRoutedDrain(server);
    }

    private static void queueRoutedDrain(MinecraftServer server) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> server.schedule(new TickTask(server.getTickCount(), () -> {
            if (IslandCommands.hasRoutedPending()) IslandCommands.drainRoutedBatch(true);
        })));
    }

    /** Physical Main, under the routed batch's fence, as it enters {@code inv}: the detectors of the order. */
    static void observedAt(IslandCommands.Invocation inv, long ownerTime) {
        if (!ENABLED || ownerTime == Long.MIN_VALUE || !observes(inv)) return;
        OBSERVING_RUNS.increment();
        boolean before = false;
        boolean after = false;
        for (RegionizedServer rs : RegionScheduler.publishedLevels()) {
            for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
                if (island.retired || !hasPlayers(island) || island.id == inv.sourceIslandId) continue;
                long done = Math.max(island.logicalTick, island.playersDoneL);
                // A lagging island is on another timeline and not waited for.
                if (done < ownerTime - 1 && done >= ownerTime - 1 - ACTIVE_TICKS) before = true;
                if (done >= ownerTime && !island.playerStates.isEmpty()) after = true;
            }
        }
        if (before) OBSERVED_BEFORE_PLAYER.increment();
        if (after) OBSERVED_AFTER_PLAYER.increment();
    }

    /**
     * Physical Main, at its {@code #tick} head of T+1 ({@code T = MainClock.tick()}), when Main-resident
     * roots that can observe players run: waits until each island with players ran its doTick of T,
     * pumping the routed batch those islands wait for.
     */
    public static void beforeMainHead(MinecraftServer server, boolean mainResidentRoots) {
        if (!ENABLED || !mainResidentRoots || server == null) return;
        HEAD_CHECKS.increment();
        long t = MainClock.tick();
        if (t == Long.MIN_VALUE || !playersBehind(t, true)) return;
        if (RegionWorkerPool.currentThreadCausalOwnerOrNull() != null
                || IslandCommands.fenceWindowHeld() || IslandCommands.mainHoldsAnyClaim()) {
            HEAD_SKIPS.increment();
            return;
        }
        if (ClockTrace.ENABLED) ClockTrace.mainEdge("headWait");
        long start = System.nanoTime();
        HEAD_WAITS.increment();
        while (playersBehind(t, false)) {
            if (System.nanoTime() - start > WAIT_NANOS || !RegionScheduler.poolRunning()) {
                HEAD_TIMEOUTS.increment();
                break;
            }
            pumpMain(start + WAIT_NANOS);
        }
        long waited = System.nanoTime() - start;
        HEAD_WAIT_NANOS.add(waited);
        HEAD_WAIT_MAX_NANOS.accumulateAndGet(waited, Math::max);
    }

    /** One round of a Main wait: what the islands it waits for need from Main. Takes no fence lease. */
    private static void pumpMain(long deadline) {
        RegionScheduler.throwWorkerFailureIfAny();
        IslandCommands.drainMainChunkServices();
        IslandCommands.drainRoutedBatchUntil(deadline);
        RegionScheduler.drainMainSyncOutOfPhase();
        LockSupport.parkNanos(20_000L);
    }

    /** Cache of {@link #rootObservesPlayers}: per plan generation, per root function. */
    private static FunctionPlan observedPlan;
    private static final IdentityHashMap<Object, PlayerObservation.Scan> ROOT_SCANS = new IdentityHashMap<>();

    /**
     * Physical Main, at the {@code #tick} head: whether the Main-resident root {@code function} of
     * {@code plan} can observe a player. A root without analysed lines, a macro or a call can.
     */
    public static boolean rootObservesPlayers(FunctionPlan plan, Object function) {
        if (plan != observedPlan) {
            ROOT_SCANS.clear();
            observedPlan = plan;
        }
        PlayerObservation.Scan scan = ROOT_SCANS.get(function);
        if (scan == null) {
            scan = PlayerObservation.Scan.OBSERVES;
            for (FunctionPlan.RootPlan root : plan.tickRoots) {
                if (root.function() != function) continue;
                if (root.lines().isEmpty()) break;
                ArrayList<String> names = new ArrayList<>();
                boolean always = false;
                for (FunctionPlan.LinePlan line : root.lines()) {
                    PlayerObservation.Scan s = PlayerObservation.scan(line.text(), true);
                    if (s.always()) {
                        always = true;
                        break;
                    }
                    Collections.addAll(names, s.names());
                }
                scan = always ? PlayerObservation.Scan.OBSERVES
                        : new PlayerObservation.Scan(false, names.toArray(new String[0]));
                break;
            }
            ROOT_SCANS.put(function, scan);
        }
        return PlayerObservation.observes(scan);
    }

    /** Chain blocks {@link #commandBlockScan} reads behind a head; a longer chain counts as observing. */
    static final int CHAIN_SCAN_MAX = 64;

    /** A command of the run can observe a player. */
    static final int SCAN_OBSERVES = 1;
    /** A command of the run can move or kill a player. */
    static final int SCAN_MOVES = 2;

    /**
     * Island worker, in the block's tick: what the command-block run at {@code pos} can do to players
     * ({@link #SCAN_OBSERVES}, {@link #SCAN_MOVES}). The chain counts too, conditional blocks included: they
     * can observe in the first tick they run. It is followed by facing, as {@code CommandBlock.executeChain}
     * does. What cannot be read counts as both.
     */
    static int commandBlockScan(ServerLevel level, BlockPos pos, BlockState state) {
        int all = SCAN_OBSERVES | SCAN_MOVES;
        if (level == null || pos == null || state == null) return all;
        int found = 0;
        BlockPos at = pos;
        BlockState block = state;
        for (int i = 0; i <= CHAIN_SCAN_MAX; i++) {
            if (!(level.getBlockEntity(at) instanceof CommandBlockEntity cbe)) return all;
            String command = cbe.getCommandBlock().getCommand();
            if (command != null && !command.isBlank() && PlayerObservation.observes(command, false)) {
                found |= SCAN_OBSERVES;
                if (PlayerObservation.movesPlayer(command)) return all;
            }
            if (!block.hasProperty(CommandBlock.FACING)) return all;
            at = at.relative(block.getValue(CommandBlock.FACING));
            if (!level.isLoaded(at)) return all;
            block = level.getBlockState(at);
            if (!block.is(Blocks.CHAIN_COMMAND_BLOCK)) return found;
        }
        return all;
    }

    static void noteObserver(IslandRegistry.PIsland island) {
        noteObserver(island, false);
    }

    /** {@code moves}: the run can also move or kill a player. */
    static void noteObserver(IslandRegistry.PIsland island, boolean moves) {
        if (!ENABLED || island == null) return;
        long now = System.nanoTime();
        if (moves) island.playerMoveRunNanos = now;
        long last = island.commandRunNanos;
        island.commandRunNanos = now;
        if (last == 0L || now - last > OBSERVER_KEEP_NANOS / 2) OBSERVERS.add(island);
    }

    static boolean observer(IslandRegistry.PIsland island, long now) {
        long last = island.commandRunNanos;
        return last != 0L && now - last <= OBSERVER_KEEP_NANOS;
    }

    /** Whether {@code other} published its command phases of tick {@code l} (or is gone). */
    static boolean done(IslandRegistry.PIsland other, long l) {
        return other.retired || other.logicalTick >= l || other.commandsDoneL >= l;
    }

    /**
     * Whether an observer other than {@code island} is still waited for at tick {@code l}: not lagging, and
     * with {@code sameOrEarlier} of the same or an earlier level.
     */
    static boolean pending(IslandRegistry.PIsland island, long l, long now, boolean sameOrEarlier,
                           boolean countLagging) {
        ServerLevel level = island.level;
        for (IslandRegistry.PIsland other : OBSERVERS) {
            if (other == island) continue;
            if (other.retired || !observer(other, now)) {
                OBSERVERS.remove(other);
                continue;
            }
            if (done(other, l)) continue;
            // It cannot run while this unit holds its claim for a copper golem's chests.
            if (CopperIslandClaims.ownsExtra(other, island)) continue;
            if (other.logicalTick < l - ACTIVE_TICKS) {
                if (countLagging) LAGGING.increment();
                continue;
            }
            if (sameOrEarlier && other.level != level) {
                int self = levelOrder(level);
                int o = levelOrder(other.level);
                if (self < 0 || o < 0 || o > self) continue;
            }
            return true;
        }
        return false;
    }

    /**
     * Whether a unit of {@code island}, whose claim the caller holds, must leave {@code other} its claim: its
     * players wait for the command phases of {@code other}, which could not run meanwhile. Of two observers
     * reaching into each other's cells the lower id goes first. Not for sprint units: they wait for their
     * claims on a worker that {@code other} may need.
     */
    static boolean goesFirst(IslandRegistry.PIsland other, IslandRegistry.PIsland island) {
        if (!ENABLED || OBSERVERS.isEmpty() || !hasPlayers(island)) return false;
        long l = island.logicalTick + 1;
        long now = System.nanoTime();
        return observer(other, now) && !done(other, l) && other.logicalTick >= l - ACTIVE_TICKS
                && (other.id < island.id || !observer(island, now));
    }

    private static int levelOrder(ServerLevel level) {
        return level == null ? -1 : CommandLevelOrder.order(level);
    }

    /** Whether players tick in the island's next unit: attached ones, or an arrival ({@link #markArrivals}). */
    static boolean hasPlayers(IslandRegistry.PIsland island) {
        return !island.playerStates.isEmpty() || island.playerArrivalL >= island.logicalTick + 1;
    }

    /**
     * Physical Main, at the publish of {@code tick}, before any island may start a unit of it: marks the
     * island in whose chunks a player between island owners stands. That island attaches the player inside
     * its unit, too late for its order check. Reads only players Main owns.
     */
    static void markArrivals(MinecraftServer server, long tick) {
        if (!ENABLED || server == null || OBSERVERS.isEmpty() || tick <= markedTick) return;
        markedTick = tick;
        for (ServerLevel level : server.getAllLevels()) {
            if (level.players().isEmpty()) continue;
            RegionizedServer rs = RegionScheduler.forLevel(level);
            if (rs == null) continue;
            for (ServerPlayer player : level.players()) {
                if (!AsyncIslandPlayerTicks.betweenIslandOwners(player)) continue;
                IslandRegistry.PIsland venue = rs.islandOwnerOfChunk(player.chunkPosition().pack());
                if (venue == null || venue.retired) continue;
                if (venue.playerArrivalL < tick) venue.playerArrivalL = tick;
                ARRIVALS.increment();
            }
        }
    }

    /**
     * Physical Main, right before the connection tick of T. Vanilla runs the {@code doTick} of T after every
     * command of T, so when Main ticks players itself (riders, the dead, a handoff in flight) it waits until
     * every observer published T, pumping the routed batch those observers wait for.
     *
     * <p>With no such player it waits only for the observers that can move or kill one: such a command hands
     * an island's player to Main and owes its tick of T, which Main lands right after this wait
     * ({@code AsyncIslandPlayerTicks.landBeforeConnections}). After the connection tick that
     * {@code doTick} would be lost.
     */
    static void beforeConnections(MinecraftServer server) {
        if (!ENABLED || server == null || OBSERVERS.isEmpty()) return;
        long t = MainClock.tick();
        if (t == Long.MIN_VALUE || !observersPending(t, false)) return;
        int mainTicked = 0;
        int online = 0;
        for (ServerLevel level : server.getAllLevels()) {
            for (ServerPlayer player : level.players()) {
                online++;
                if (AsyncIslandPlayerTicks.betweenIslandOwners(player)) mainTicked++;
            }
        }
        boolean moversOnly = mainTicked == 0;
        if (moversOnly && (online == 0 || !observersPending(t, true))) return;
        if (RegionWorkerPool.currentThreadCausalOwnerOrNull() != null
                || IslandCommands.fenceWindowHeld() || IslandCommands.mainHoldsAnyClaim()) {
            if (moversOnly) MOVER_SKIPS.increment();
            else MAIN_TICKED_BEFORE.add(mainTicked);
            return;
        }
        long start = System.nanoTime();
        (moversOnly ? MOVER_WAITS : MAIN_PLAYER_WAITS).increment();
        while (observersPending(t, moversOnly)) {
            if (System.nanoTime() - start > WAIT_NANOS || !RegionScheduler.poolRunning()) {
                if (moversOnly) {
                    MOVER_TIMEOUTS.increment();
                } else {
                    MAIN_PLAYER_TIMEOUTS.increment();
                    MAIN_TICKED_BEFORE.add(mainTicked);
                }
                break;
            }
            pumpMain(start + WAIT_NANOS);
        }
        long waited = System.nanoTime() - start;
        (moversOnly ? MOVER_WAIT_NANOS : MAIN_PLAYER_WAIT_NANOS).add(waited);
        (moversOnly ? MOVER_WAIT_MAX_NANOS : MAIN_PLAYER_WAIT_MAX_NANOS).accumulateAndGet(waited, Math::max);
    }

    /** Whether an observer (with {@code moversOnly} a {@link #mover}) has not published tick {@code t}. */
    private static boolean observersPending(long t, boolean moversOnly) {
        long now = System.nanoTime();
        for (IslandRegistry.PIsland other : OBSERVERS) {
            if (!other.retired && observer(other, now) && !done(other, t) && other.logicalTick >= t - ACTIVE_TICKS
                    && (!moversOnly || mover(other, now))) {
                return true;
            }
        }
        return false;
    }

    /** An island that recently ran or routed a command that can move or kill a player. */
    static boolean mover(IslandRegistry.PIsland island, long now) {
        long last = island.playerMoveRunNanos;
        return last != 0L && now - last <= OBSERVER_KEEP_NANOS;
    }

    /**
     * Region worker, in the unit of {@code island} after its block events and before its entity phase:
     * publishes that its command phases of the tick ran, and parks an island with players for the observers.
     */
    static void beforeEntityPhase(RegionizedServer rs, IslandRegistry.PIsland island) {
        if (!ENABLED || island == null) return;
        long l = island.logicalTick + 1;
        island.commandsDoneL = l;
        if (OBSERVERS.isEmpty()) return;
        long now = System.nanoTime();
        boolean players = hasPlayers(island);
        if (players && overtaken(island, l)) OVERTAKEN.increment();
        boolean observer = observer(island, now);
        if (!players) return;
        // An observer waits for the observers of the same or an earlier level, any other island for all.
        // During /tick step or a global sprint Main joins one dimension before it starts the next, so a
        // later dimension cannot publish while we wait.
        boolean sameOrEarlier = observer || island.globalSprintRequest != null;
        PARK_CHECKS.increment();
        if (!pending(island, l, now, sameOrEarlier, true)) return;
        int cap = Math.max(0, RegionScheduler.workerCount() - 1);
        if (PARKED.incrementAndGet() > cap) {
            PARKED.decrementAndGet();
            PARK_CAPPED.increment();
            return;
        }
        // Read by Main's claim spins on this island: they then run the queued routed batch.
        island.playerOrderParked = true;
        try {
            PARKS.increment();
            long[] frameNanos = new long[1];
            boolean[] mainClaim = new boolean[1];
            boolean[] noPlayers = new boolean[1];
            boolean[] sampled = new boolean[1];
            var stalls = new IslandCommands.ParkStalls(now, PARK_WALL_CAP_NANOS, PARK_STALL_NANOS);
            // Does not yield to a Main claim: the players would then tick before the observers' commands.
            IslandCommands.UnitPark outcome = IslandCommands.parkUnitUntil(rs, island, () -> {
                        if (!pending(island, l, System.nanoTime(), sameOrEarlier, false)) return true;
                        if (!hasPlayers(island)) {
                            noPlayers[0] = true;
                            return true;
                        }
                        if (ClockTrace.ENABLED && !sampled[0] && System.nanoTime() - now > WAIT_NANOS / 2) {
                            sampled[0] = true;
                            ClockTrace.mainStack("parkHalf", island, l);
                        }
                        return false;
                    }, now + WAIT_NANOS, FRAMES, frameNanos, false, mainClaim, stalls);
            if (mainClaim[0]) PARK_MAIN_CLAIMS.increment();
            long waited = System.nanoTime() - now;
            PARK_NANOS.add(waited);
            PARK_MAX_NANOS.accumulateAndGet(waited, Math::max);
            long charged = Math.max(0L, waited - frameNanos[0] - stalls.excludedNanos);
            PARK_FRAME_NANOS.add(frameNanos[0]);
            PARK_CHARGED_NANOS.add(charged);
            PARK_CHARGED_MAX_NANOS.accumulateAndGet(charged, Math::max);
            if (stalls.stalls > 0) {
                PARK_STALLS.add(stalls.stalls);
                PARK_STALL_NANOS_TOTAL.add(stalls.excludedNanos);
                PARK_STALL_MAX_NANOS.accumulateAndGet(stalls.maxNanos, Math::max);
            }
            if (outcome == IslandCommands.UnitPark.DONE && noPlayers[0]) PARK_NO_PLAYERS.increment();
            if (outcome == IslandCommands.UnitPark.TIMEOUT) {
                PARK_TIMEOUTS.increment();
                if (stalls.capped) PARK_CAP_TIMEOUTS.increment();
                lastParkTimeout = parkRecord(island, l, mainClaim[0]) + ";stallUs:" + stalls.excludedNanos / 1_000
                        + ";capped:" + stalls.capped;
                if (ClockTrace.ENABLED) {
                    ClockTrace.mainStack("parkTimeout", island, l);
                    ClockTrace.parkTimeout(island, l, waited, frameNanos[0], stalls.excludedNanos, stalls.capped,
                            lastParkTimeout);
                }
            }
        } finally {
            island.playerOrderParked = false;
            PARKED.decrementAndGet();
        }
    }

    /**
     * Counted residual: an observer already published {@code l + 1} while the players of {@code island}
     * have not ticked {@code l}, so those commands saw them as of {@code l - 1}.
     */
    private static boolean overtaken(IslandRegistry.PIsland island, long l) {
        for (IslandRegistry.PIsland other : OBSERVERS) {
            if (other != island && !other.retired && other.commandsDoneL > l) return true;
        }
        return false;
    }

    /** The observers {@code island} still waited for when its park of tick {@code l} timed out. */
    private static String parkRecord(IslandRegistry.PIsland island, long l, boolean mainClaim) {
        StringBuilder b = new StringBuilder(160);
        b.append("isl:").append(island.id).append(";l:").append(l)
                .append(";main:").append(MainClock.tick())
                .append(";routed:").append(IslandCommands.hasRoutedPending())
                .append(";mainClaim:").append(mainClaim);
        for (IslandRegistry.PIsland other : OBSERVERS) {
            if (other == island || done(other, l)) continue;
            b.append(";obs").append(other.id)
                    .append(":lt=").append(other.logicalTick)
                    .append(",cd=").append(other.commandsDoneL)
                    .append(",mi=").append(other.mainInterest())
                    .append(",claim=").append(other.unitClaim.get())
                    .append(",wr=").append(other.waitingOnRoutedCommand)
                    .append(",lvl=").append(other.level == island.level ? "same" : "other");
        }
        return b.toString();
    }

    /**
     * Physical Main, in a wait for the claims of several islands that found {@code parked} parked for the
     * player order with no routed body queued. The caller's claim intents keep the observers from starting
     * their units, so it withdrew them; this runs the observers' routed bodies until the park ended (at most
     * four park bounds), then the caller takes its claims again.
     */
    static void awaitParkForMain(IslandRegistry.PIsland parked, boolean levelQuiesce) {
        MAIN_PARK_YIELDS.increment();
        if (levelQuiesce) MAIN_PARK_YIELDS_LEVEL_QUIESCE.increment();
        long start = System.nanoTime();
        while (parked.playerOrderParked) {
            if (System.nanoTime() - start > 4L * WAIT_NANOS || !RegionScheduler.poolRunning()) {
                MAIN_PARK_YIELD_TIMEOUTS.increment();
                break;
            }
            RegionScheduler.throwWorkerFailureIfAny();
            if (IslandCommands.hasRoutedPending()) {
                long executed = IslandCommands.routedExecuted();
                IslandCommands.drainRoutedBatchUntil(start + 4L * WAIT_NANOS);
                if (IslandCommands.routedExecuted() != executed) continue;
            }
            IslandCommands.drainMainChunkServices();
            LockSupport.parkNanos(20_000L);
        }
        long waited = System.nanoTime() - start;
        MAIN_PARK_YIELD_NANOS.add(waited);
        MAIN_PARK_YIELD_MAX_NANOS.accumulateAndGet(waited, Math::max);
    }

    /** Main: a level is gone, with its islands. */
    static void forget(ServerLevel level) {
        OBSERVERS.removeIf(island -> island.level == level);
    }

    /** Main, scheduler stop: every island is gone, and the next world may have an earlier game time. */
    static void reset() {
        OBSERVERS.clear();
        PARKED.set(0);
        markedTick = Long.MIN_VALUE;
    }

    static String diagnostics() {
        if (!ENABLED) return " d12PlayerOrder=false";
        return " d12PlayerOrder=true d12PlayerOrderObservers=" + OBSERVERS.size()
                + " d12PlayerParkChecks=" + PARK_CHECKS.sum()
                + " d12PlayerParks=" + PARKS.sum()
                + " d12PlayerParkUs=" + PARK_NANOS.sum() / 1_000
                + " d12PlayerParkMaxUs=" + PARK_MAX_NANOS.get() / 1_000
                + " d12PlayerParkTimeouts=" + PARK_TIMEOUTS.sum()
                + " d12PlayerParkMainClaims=" + PARK_MAIN_CLAIMS.sum()
                + " d12PlayerParkCapped=" + PARK_CAPPED.sum()
                + " d12PlayerOrderLagging=" + LAGGING.sum()
                + " d12PlayerArrivals=" + ARRIVALS.sum()
                + " d12PlayerOvertaken=" + OVERTAKEN.sum()
                + " d12MainPlayerBeforeObservers=" + MAIN_TICKED_BEFORE.sum()
                + " d12HandoffOwedTicks=" + AsyncIslandPlayerTicks.HANDOFF_OWED_TICKS.sum()
                + " d12HandoffOwedDedupes=" + AsyncIslandPlayerTicks.HANDOFF_OWED_DEDUPES.sum()
                + " d12HandoffOwedListeners=" + AsyncIslandPlayerTicks.HANDOFF_OWED_LISTENERS.sum()
                + " d12HandoffListenerSkips=" + AsyncIslandPlayerTicks.HANDOFF_LISTENER_SKIPS.sum()
                + " d12HandoffListenerStale=" + AsyncIslandPlayerTicks.HANDOFF_LISTENER_STALE.sum()
                + " d12CutListenerSkips=" + AsyncIslandPlayerTicks.CUT_LISTENER_SKIPS.sum()
                + " d12VenueListenerSkips=" + AsyncIslandPlayerTicks.VENUE_LISTENER_SKIPS.sum()
                + " d12VenueMainBodyListeners=" + AsyncIslandPlayerTicks.VENUE_MAIN_BODY_LISTENERS.sum()
                + " d12CutMainBodyListeners=" + AsyncIslandPlayerTicks.CUT_MAIN_BODY_LISTENERS.sum()
                + " d12ListenerNetherQueued=" + AsyncIslandPlayerTicks.DIRECT_LISTENER_NETHER_QUEUED.sum()
                + " d12ListenerLevelFollows=" + RegionScheduler.LISTENER_LEVEL_FOLLOWS.sum()
                + " d12TopologyGapLevelSettles=" + IslandEntityTracking.TOPOLOGY_GAP_LEVEL_SETTLES.sum()
                + " d12LateCloseHandoffs=" + AsyncIslandPlayerTicks.LATE_CLOSE_HANDOFFS.sum()
                + " d12LateTrackingReleases=" + AsyncIslandPlayerTicks.LATE_TRACKING_RELEASES.sum()
                + " d12LateReleasedSuccessorsOnSource="
                + AsyncIslandPlayerTicks.LATE_RELEASED_SUCCESSORS_ON_SOURCE.sum()
                + " d12RetainedDisconnectIslandKeeps="
                + AsyncIslandPlayerTicks.RETAINED_DISCONNECT_ISLAND_KEEPS.sum()
                + " d12RetainedDisconnectShieldStops="
                + AsyncIslandPlayerTicks.RETAINED_DISCONNECT_SHIELD_STOPS.sum()
                + " d12ChatStageTwoAtHead=" + AsyncIslandPlayerTicks.CHAT_STAGE_TWO_AT_HEAD.sum()
                + " d12NestedCommandDeferrals=" + AsyncIslandPlayerTicks.NESTED_COMMAND_DEFERRALS.sum()
                + " d12NestedCommandTasks=" + AsyncIslandPacketContinuations.NESTED_COMMAND_TASKS.sum()
                + " d12OwnLeaseIngressHandlers=" + AsyncIslandPlayerTicks.OWN_LEASE_INGRESS_HANDLERS.sum()
                + " d12OwnLeaseCommandTasks=" + AsyncIslandPlayerTicks.OWN_LEASE_COMMAND_TASKS.sum()
                + " d12OwnLeaseWaits=" + AsyncIslandPlayerTicks.OWN_LEASE_WAITS.sum()
                + " d12SkipIslandRan=" + AsyncIslandPlayerTicks.SKIP_ISLAND_RAN.sum()
                + " d12SkipRecovered=" + AsyncIslandPlayerTicks.SKIP_RECOVERED.sum()
                + " d12SkipLost=" + AsyncIslandPlayerTicks.SKIP_LOST.sum()
                + " d12SkipWaits=" + AsyncIslandPlayerTicks.SKIP_WAITS.sum()
                + " d12SkipWaitUs=" + AsyncIslandPlayerTicks.SKIP_WAIT_NANOS.sum() / 1_000
                + " d12SkipWaitMaxUs=" + AsyncIslandPlayerTicks.SKIP_WAIT_MAX_NANOS.get() / 1_000
                + " d12SkipTimeouts=" + AsyncIslandPlayerTicks.SKIP_TIMEOUTS.sum()
                + " d12HandoffSkipQueued=" + AsyncIslandPlayerTicks.HANDOFF_SKIP_QUEUED.sum()
                + " d12LandedSkipHandoffs=" + AsyncIslandPlayerTicks.LANDED_SKIP_HANDOFFS.sum()
                + " d12SkipHandoffMisses=" + AsyncIslandPlayerTicks.SKIP_HANDOFF_MISSES.sum()
                + " d12HandoffBodyWaits=" + AsyncIslandPlayerTicks.HANDOFF_BODY_WAITS.sum()
                + " d12ClosedListenerSkips=" + AsyncIslandPlayerTicks.CLOSED_LISTENER_SKIPS.sum()
                + " d12ClosedListenerDeferrals=" + AsyncIslandPlayerTicks.CLOSED_LISTENER_DEFERRALS.sum()
                + " d12DisconnectsAfterIslandListener="
                + AsyncIslandPlayerTicks.DISCONNECTS_AFTER_ISLAND_LISTENER.sum()
                + " d12ClosedTurnWaits=" + AsyncIslandPlayerTicks.CLOSED_TURN_WAITS.sum()
                + " d12ClosedTurnWaitUs=" + AsyncIslandPlayerTicks.CLOSED_TURN_WAIT_NANOS.sum() / 1_000
                + " d12ClosedTurnWaitMaxUs=" + AsyncIslandPlayerTicks.CLOSED_TURN_WAIT_MAX_NANOS.get() / 1_000
                + " d12ClosedTurnTimeouts=" + AsyncIslandPlayerTicks.CLOSED_TURN_TIMEOUTS.sum()
                + " d12ClosedTurnLagging=" + AsyncIslandPlayerTicks.CLOSED_TURN_LAGGING.sum()
                + " d12ClosedTurnSkips=" + AsyncIslandPlayerTicks.CLOSED_TURN_SKIPS.sum()
                + " d12ClosedListenerClosedDuring=" + AsyncIslandPlayerTicks.CLOSED_LISTENER_CLOSED_DURING.sum()
                + " d12ClosedListenerAfterLoop=" + AsyncIslandPlayerTicks.CLOSED_LISTENER_AFTER_LOOP.sum()
                + " d12ClosedLoopDropsNoIsland=" + AsyncIslandPlayerTicks.CLOSED_LOOP_DROPS_NO_ISLAND.sum()
                + " d12ClosedLoopDropsTurnDone=" + AsyncIslandPlayerTicks.CLOSED_LOOP_DROPS_TURN_DONE.sum()
                + " d12ClosedLoopDropsUnitDone=" + AsyncIslandPlayerTicks.CLOSED_LOOP_DROPS_UNIT_DONE.sum()
                + " d12ClosedLoopDropsUnitOpen=" + AsyncIslandPlayerTicks.CLOSED_LOOP_DROPS_UNIT_OPEN.sum()
                + " d12PlayerParkFrames=" + FRAMES.sum()
                + " d12PlayerParkChargedUs=" + PARK_CHARGED_NANOS.sum() / 1_000
                + " d12PlayerParkChargedMaxUs=" + PARK_CHARGED_MAX_NANOS.get() / 1_000
                + " d12PlayerParkFrameUs=" + PARK_FRAME_NANOS.sum() / 1_000
                + " d12PlayerParkStalls=" + PARK_STALLS.sum()
                + " d12PlayerParkStallUs=" + PARK_STALL_NANOS_TOTAL.sum() / 1_000
                + " d12PlayerParkStallMaxUs=" + PARK_STALL_MAX_NANOS.get() / 1_000
                + " d12PlayerParkCapTimeouts=" + PARK_CAP_TIMEOUTS.sum()
                + " d12PlayerParkNoPlayers=" + PARK_NO_PLAYERS.sum()
                + " d12ObsDefers=" + DEFERS.sum()
                + " d12ObsDeferUs=" + DEFER_NANOS.sum() / 1_000
                + " d12ObsDeferMaxUs=" + DEFER_MAX_NANOS.get() / 1_000
                + " d12ObsDeferTimeouts=" + DEFER_TIMEOUTS.sum()
                + " d12ObsDeferNudges=" + DEFER_NUDGES.sum()
                + " d12ObsDeferBoundWakes=" + DEFER_BOUND_WAKES.sum()
                + " d12ObsDeferOverMaxUs=" + DEFER_OVER_MAX_NANOS.get() / 1_000
                + " d12ObsRuns=" + OBSERVING_RUNS.sum()
                + " d12ObsBeforePlayer=" + OBSERVED_BEFORE_PLAYER.sum()
                + " d12ObsAfterPlayer=" + OBSERVED_AFTER_PLAYER.sum()
                + " d12MainMoverWaits=" + MOVER_WAITS.sum()
                + " d12MainMoverWaitUs=" + MOVER_WAIT_NANOS.sum() / 1_000L
                + " d12MainMoverWaitMaxUs=" + MOVER_WAIT_MAX_NANOS.get() / 1_000L
                + " d12MainMoverTimeouts=" + MOVER_TIMEOUTS.sum()
                + " d12MainMoverSkips=" + MOVER_SKIPS.sum()
                + " d12MainPlayerWaits=" + MAIN_PLAYER_WAITS.sum()
                + " d12MainPlayerWaitUs=" + MAIN_PLAYER_WAIT_NANOS.sum() / 1_000
                + " d12MainPlayerWaitMaxUs=" + MAIN_PLAYER_WAIT_MAX_NANOS.get() / 1_000
                + " d12MainPlayerTimeouts=" + MAIN_PLAYER_TIMEOUTS.sum()
                + " d12HeadChecks=" + HEAD_CHECKS.sum()
                + " d12HeadSkips=" + HEAD_SKIPS.sum()
                + " d12HeadWaits=" + HEAD_WAITS.sum()
                + " d12HeadWaitUs=" + HEAD_WAIT_NANOS.sum() / 1_000
                + " d12HeadWaitMaxUs=" + HEAD_WAIT_MAX_NANOS.get() / 1_000
                + " d12HeadTimeouts=" + HEAD_TIMEOUTS.sum()
                + " d12LandedHandoffs=" + AsyncIslandPlayerTicks.LANDED_HANDOFFS.sum()
                + " d12LandedCutTurns=" + AsyncIslandPlayerTicks.LANDED_CUT_TURNS.sum()
                + " d12CutTurnMisses=" + AsyncIslandPlayerTicks.CUT_TURN_MISSES.sum()
                + " d12CutTurnStale=" + AsyncIslandPlayerTicks.CUT_TURN_STALE.sum()
                + " d12CutTurnUnrecorded=" + AsyncIslandPlayerTicks.CUT_TURN_UNRECORDED.sum()
                + " d12LandedIngress=" + AsyncIslandPlayerTicks.LANDED_INGRESS.sum()
                + " d12LandWaits=" + AsyncIslandPlayerTicks.LAND_WAITS.sum()
                + " d12LandWaitUs=" + AsyncIslandPlayerTicks.LAND_WAIT_NANOS.sum() / 1_000
                + " d12LandWaitMaxUs=" + AsyncIslandPlayerTicks.LAND_WAIT_MAX_NANOS.get() / 1_000
                + " d12LandTimeouts=" + AsyncIslandPlayerTicks.LAND_TIMEOUTS.sum()
                + " d12LandSkips=" + AsyncIslandPlayerTicks.LAND_SKIPS.sum()
                + " d12MainListenerQueued=" + AsyncIslandPlayerTicks.MAIN_LISTENER_QUEUED.sum()
                + " d12MainParkYields=" + MAIN_PARK_YIELDS.sum()
                + " d12MainParkYieldsLevelQuiesce=" + MAIN_PARK_YIELDS_LEVEL_QUIESCE.sum()
                + " d12MainParkYieldUs=" + MAIN_PARK_YIELD_NANOS.sum() / 1_000
                + " d12MainParkYieldMaxUs=" + MAIN_PARK_YIELD_MAX_NANOS.get() / 1_000
                + " d12MainParkYieldTimeouts=" + MAIN_PARK_YIELD_TIMEOUTS.sum()
                + " d12SkipLateTimeout=" + AsyncIslandPlayerTicks.SKIP_LATE_TIMEOUT.sum()
                + " d12SkipLateUnitEnded=" + AsyncIslandPlayerTicks.SKIP_LATE_UNIT_ENDED.sum()
                + " d12SkipLateSweep=" + AsyncIslandPlayerTicks.SKIP_LATE_SWEEP.sum()
                + " d12SkipLateOverwrite=" + AsyncIslandPlayerTicks.SKIP_LATE_OVERWRITE.sum()
                + " d12SkipLateIslandRan=" + AsyncIslandPlayerTicks.SKIP_LATE_ISLAND_RAN.sum()
                + " d12SkipLateRecovered=" + AsyncIslandPlayerTicks.SKIP_LATE_RECOVERED.sum()
                + " d12SkipLateMaxTicks=" + AsyncIslandPlayerTicks.SKIP_LATE_MAX_TICKS.get()
                + " d12SkipLateAbandoned=" + AsyncIslandPlayerTicks.SKIP_LATE_ABANDONED.sum()
                + " d12SkipLateOpen=" + AsyncIslandPlayerTicks.SKIP_LATE_OPEN.sum()
                + " d12SkipAppendsByPath=" + AsyncIslandPlayerTicks.appendsByPath()
                + " d12LandedSkipHandoffsBeforeWait=" + AsyncIslandPlayerTicks.LANDED_SKIP_HANDOFFS_BEFORE_WAIT.sum()
                + " d12LastSkipLoss=" + AsyncIslandPlayerTicks.lastSkipLoss
                + " d12LastParkTimeout=" + lastParkTimeout;
    }
}
