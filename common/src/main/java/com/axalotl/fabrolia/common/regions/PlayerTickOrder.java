package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * FIX11 c3/c4 (C, owner decision 2): the players of an island tick L after the commands of tick L
 * that can observe them, and the commands of L+1 that can observe them come after their tick L.
 *
 * <p>Vanilla ({@code MinecraftServer.tickChildren}) runs the {@code #tick} functions, then ticks each
 * level whole (block ticks with the command blocks, then the entities with {@code ServerPlayer.tick}),
 * and after every level the connection tick runs each player's {@code ServerPlayer.doTick}: air,
 * damage, death and the criteria writes they cause. So a command of tick T sees each player as of
 * its {@code doTick} of T-1, a command's write to a player's score in T is seen by the later commands
 * of T, the player's criteria writes of T come after every command write of T, and a {@code tp} or
 * {@code kill} of the player in T comes before its {@code doTick} of T.
 *
 * <p>In Fabrolia a player's {@code ServerPlayer.tick} and {@code doTick} run inside the unit of the
 * player's island (A5: the early half in the entity phase, the late turn at the unit tail). A
 * command of another island that touches the player is routed: Main runs it under the all-island
 * fence, bound to the routing island's tick L. The order, kept only for commands that can observe a
 * player ({@link PlayerObservation}: a selector that can match a player, a holder name of an online
 * player, a root with implicit player effects, any escalated function pass); a command that cannot
 * observe one pays nothing for it:
 * <ul>
 * <li>Observers are the islands that, in the last {@link #OBSERVER_KEEP_NANOS}, ran a command-block
 * run that can observe a player ({@link #commandBlockScan}: its own command or a command of
 * the chain it runs can, since a chain block, a conditional one too, can observe in the first tick
 * it runs, before it ever routed), escalated a function pass, or routed a body that can observe a
 * player ({@link #noteObserver}, {@link #noteRouted}). Every island
 * publishes, right before its entity phase of L, that its command phases of L ran
 * ({@code commandsDoneL}); its routed commands of those phases have completed then.
 * <li>Edge 1 (commands of L before the players' tick of L): an island with players parks before its
 * entity phase of L ({@link #beforeEntityPhase}) until the observers published L: an observer for the
 * observers of the same or an earlier level ({@link CommandLevelOrder} orders later levels), any
 * other island for all observers. Parked, it acknowledges Main's global-fence frames and marks itself
 * {@code playerOrderParked}, so a Main claim spin on it runs the routed batch it waits for; at most
 * {@code workers - 1} islands park at once (more are counted and do not wait). The c3 pacer gate
 * (before the whole unit) is off by default ({@link #GATE}).
 * <li>Edge 4 (the players' tick of L before the commands of L+1): Main defers a routed body of tick
 * L+1 that can observe a player while an island with players has not run its {@code doTick} of L
 * ({@link #deferRouted}; that island publishes it right after its late turn, {@link #afterPlayersLate},
 * and nudges Main). The body's island stays parked; the other bodies run. Such a body takes no fence
 * lease meanwhile ({@link #mustWaitForPlayers}).
 * <li>Main's {@code #tick} head of T+1 waits, when a Main-resident root can observe a player
 * ({@link #rootObservesPlayers}), until the islands with players ran their {@code doTick} of T
 * ({@link #beforeMainHead}).
 * <li>Players Main ticks itself (between island owners: riders, the dead, a handoff in flight): Main's
 * connection tick of T waits until the observers published T ({@link #beforeConnections}); the bodies
 * Main owes them in T land before the next {@code #tick} head
 * ({@code AsyncIslandPlayerTicks.landBeforeConnections}).
 * <li>Players an observer's command of T can move or kill (a routed {@code tp}, {@code kill}, a
 * dimension change): while players are online, Main's connection tick of T also waits for the
 * observers whose commands can do that ({@link #mover}, {@link PlayerObservation#movesPlayer}), so the
 * A5 handoff such a command starts owes the player's tick of T before that connection tick and lands
 * there (entity body, then {@code doTick}). An island that hands a player to Main before its turn of T
 * (a packet that must run on Main first) is landed there too.
 * </ul>
 * Arrivals: Main marks, at the publish of each tick, the island in whose chunks a player between
 * island owners stands ({@link #markArrivals}); that unit is ordered like any unit with players.
 *
 * <p>Exact for observers on the same or an earlier level. For an observer on a later level vanilla
 * runs its commands after the player's {@code ServerPlayer.tick} and the island's other entities and
 * before {@code doTick}. Here an island with players that is no observer runs both after those
 * commands (the {@code doTick} part is exact; {@code ServerPlayer.tick} and the island's entities are
 * seen one tick early), and an observer island with players runs both before them (they see its
 * players after their {@code doTick} of T instead of T-1). FIX11 c5 (item 6, not changed): the
 * exact order needs Main to run that command under its all-island fence while the player is
 * between its two halves ({@code IslandPlayerTurnSession} phase {@code EARLY_DONE}). A c5 attempt
 * held the player there in a park that acknowledged Main's fence frames; Main's disconnect path
 * fail-stopped on that phase ("A5 physical-Main disconnect crossed entered player phase
 * EARLY_DONE"). The other fenced Main paths that touch a player were not audited for it. Handing
 * the player's {@code doTick} to Main after its {@code ServerPlayer.tick} instead has no session
 * transition (the packet-prefix cut leaves {@code EARLY_RESERVED}, before the entity body) and no
 * tracker handoff (the self tracker of a real player is published by the late turn after
 * {@code doTick}). Not covered: commands an observer runs in its entity
 * phase (command-block minecarts); the first observing run of an island after
 * {@link #OBSERVER_KEEP_NANOS} without one (an impulse block that fires, a repeat block that is
 * powered or gets an observing command, a first routed observing body: it is not an observer yet,
 * so the players of that one tick do not wait for it).
 *
 * <p>Bounded, counted, with a fallback: every wait lasts at most {@link #WAIT_NANOS} (default 50 ms,
 * {@code fabrolia.d12.playerOrderWaitMicros}), checked in the waiting loop itself, then the waiter
 * goes on (counted as a timeout; the order of that tick is c2's). A park ends at most one global-fence
 * frame after the bound (inside a frame the island is held by Main's fence in any case; the park time
 * without frames is counted separately). FIX11 26.4 (item 2, owner question 9's rule): a stall of the
 * parked coordinator itself (a GC or safepoint pause, or the OS did not run it; a gap of more than
 * {@link #PARK_STALL_NANOS} between two clock reads) does not count against the park's bound either;
 * a hard cap of {@link #PARK_WALL_CAP_NANOS} outside frames, stalls included, still ends it (counted:
 * {@code d12PlayerParkStalls}, {@code d12PlayerParkStallUs}, {@code d12PlayerParkStallMaxUs},
 * {@code d12PlayerParkCapTimeouts}). A park also ends when its island has no player left (the last
 * one went to Main, counted: {@code d12PlayerParkNoPlayers}). An island lagging by more than
 * {@link #ACTIVE_TICKS} runs on another timeline and is not waited for (counted).
 *
 * <p>Switch: {@code -Dfabrolia.d12.playerOrder=false} (c2: no order).
 */
public final class PlayerTickOrder {
    static final boolean ENABLED = CommandState.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.d12.playerOrder", "true"));
    /**
     * FIX11 c4: c3's pacer gate (a non-observer island with players waits before its whole unit).
     * Off by default: such an island parks before its entity phase instead ({@link #beforeEntityPhase}).
     */
    static volatile boolean GATE = Boolean.getBoolean("fabrolia.d12.playerOrderGate"); // tests set it too
    static final long WAIT_NANOS = Long.getLong("fabrolia.d12.playerOrderWaitMicros", 50_000L) * 1_000L;
    /**
     * FIX11 26.4 (item 2): a gap between two clock reads of the player park longer than this is a
     * stall of the parked coordinator (as {@code CommandLevelOrder.STALL_NANOS} for the order token).
     */
    static final long PARK_STALL_NANOS = Long.getLong("fabrolia.d12.playerParkStallMicros", 1_000L) * 1_000L;
    /** FIX11 26.4 (item 2): hard bound of one player park outside frames, stalls included. */
    static final long PARK_WALL_CAP_NANOS = Math.max(WAIT_NANOS,
            Long.getLong("fabrolia.d12.playerParkWallCapMicros", 140_000L) * 1_000L);
    /** Re-check cadence of a gated island if no observer progress wakes it first. */
    static final long RETRY_NANOS = 2_000_000L;
    /** An island that ran a command this recently observes players. */
    static final long OBSERVER_KEEP_NANOS = 60_000_000_000L;
    /** An observer whose clock lags the needed tick by more than this is not waited for. */
    static final long ACTIVE_TICKS = 2L;

    private static final Set<IslandRegistry.PIsland> OBSERVERS = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger PARKED = new AtomicInteger();

    static final LongAdder GATE_CHECKS = new LongAdder();
    static final LongAdder GATE_WAITS = new LongAdder();
    static final LongAdder GATE_WAIT_NANOS = new LongAdder();
    static final AtomicLong GATE_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder GATE_TIMEOUTS = new LongAdder();
    static final LongAdder WAKES = new LongAdder();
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
    /**
     * FIX11 c4: park time without the global-fence frames it acknowledged (the bound applies to it);
     * FIX11 26.4 (item 2): also without the stalls of the parked coordinator.
     */
    static final LongAdder PARK_CHARGED_NANOS = new LongAdder();
    static final AtomicLong PARK_CHARGED_MAX_NANOS = new AtomicLong();
    static final LongAdder PARK_FRAME_NANOS = new LongAdder();
    /** FIX11 26.4 (item 2): stalls of the parked coordinator, excluded from the park's bound. */
    static final LongAdder PARK_STALLS = new LongAdder();
    static final LongAdder PARK_STALL_NANOS_TOTAL = new LongAdder();
    static final AtomicLong PARK_STALL_MAX_NANOS = new AtomicLong();
    /** FIX11 26.4 (item 2): parks that ended on the hard cap (also in {@link #PARK_TIMEOUTS}). */
    static final LongAdder PARK_CAP_TIMEOUTS = new LongAdder();
    /** FIX11 26.4 (item 2): parks that ended because their island had no player left. */
    static final LongAdder PARK_NO_PLAYERS = new LongAdder();
    /**
     * FIX11 c4: Main's waits for several islands' claims (per-level quiesce, bucket drain) that
     * found an island parked for the player order and withdrew their claim intents so the
     * observers it waits for could run ({@link #awaitParkForMain}).
     */
    static final LongAdder MAIN_PARK_YIELDS = new LongAdder();
    /** FIX11 c5 (item 7): the part of {@link #MAIN_PARK_YIELDS} from the per-level quiesce. */
    static final LongAdder MAIN_PARK_YIELDS_LEVEL_QUIESCE = new LongAdder();
    static final LongAdder MAIN_PARK_YIELD_NANOS = new LongAdder();
    static final AtomicLong MAIN_PARK_YIELD_MAX_NANOS = new AtomicLong();
    static final LongAdder MAIN_PARK_YIELD_TIMEOUTS = new LongAdder();
    /** FIX11 c4 diagnostic: the state of the last park that ended on its bound. */
    static volatile String lastParkTimeout = "-";
    /** FIX11 c4 (edge 4): routed bodies that can observe a player, deferred for the players' doTick. */
    static final LongAdder DEFERS = new LongAdder();
    static final LongAdder DEFER_NANOS = new LongAdder();
    static final AtomicLong DEFER_MAX_NANOS = new AtomicLong();
    static final LongAdder DEFER_TIMEOUTS = new LongAdder();
    static final AtomicInteger DEFERRED = new AtomicInteger();
    static final LongAdder DEFER_NUDGES = new LongAdder();
    /**
     * FIX11 26.4 (item 5): the earliest bound of a deferred body (nanoTime, just past it), or
     * {@code Long.MAX_VALUE}. Between ticks Main parks until the next tick unless a task arrives;
     * this ends that park at the bound ({@link #clampTaskWait}, {@link #afterTaskWait}).
     */
    static final AtomicLong DEFER_WAKE_AT = new AtomicLong(Long.MAX_VALUE);
    /** FIX11 26.4 (item 5): Main woke at a deferral's bound and queued the routed drain. */
    static final LongAdder DEFER_BOUND_WAKES = new LongAdder();
    /** FIX11 26.4 (item 5): how far past its bound a deferral ended, at most (the fallback's delay). */
    static final AtomicLong DEFER_OVER_MAX_NANOS = new AtomicLong();
    /** FIX11 c4: Main's connection tick waits for the observers before the players it ticks. */
    static final LongAdder MAIN_PLAYER_WAITS = new LongAdder();
    static final LongAdder MAIN_PLAYER_WAIT_NANOS = new LongAdder();
    static final AtomicLong MAIN_PLAYER_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder MAIN_PLAYER_TIMEOUTS = new LongAdder();
    /** FIX11 c4 (item 2): Main's connection tick waits for the observers that can move a player. */
    static final LongAdder MOVER_WAITS = new LongAdder();
    static final LongAdder MOVER_WAIT_NANOS = new LongAdder();
    static final AtomicLong MOVER_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder MOVER_TIMEOUTS = new LongAdder();
    /** Mover waits skipped: inside a success body, a fence window or a held claim. */
    static final LongAdder MOVER_SKIPS = new LongAdder();
    /** FIX11 c4: Main's #tick head waits for the players' doTick of the previous tick. */
    static final LongAdder HEAD_CHECKS = new LongAdder();
    /** Head waits skipped: inside a success body, a fence window or a held claim. */
    static final LongAdder HEAD_SKIPS = new LongAdder();
    static final LongAdder HEAD_WAITS = new LongAdder();
    static final LongAdder HEAD_WAIT_NANOS = new LongAdder();
    static final AtomicLong HEAD_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder HEAD_TIMEOUTS = new LongAdder();
    /**
     * FIX11 c4, exact detectors at the point of observation (Main runs a routed body of tick L that
     * can observe a player): an island with players had not run its doTick of L-1 yet (the body saw
     * the player one tick early), or had already run its doTick of L (the body saw it one tick late).
     */
    static final LongAdder OBSERVING_RUNS = new LongAdder();
    static final LongAdder OBSERVED_BEFORE_PLAYER = new LongAdder();
    static final LongAdder OBSERVED_AFTER_PLAYER = new LongAdder();

    /** Main's last tick whose arrivals {@link #markArrivals} marked. */
    private static volatile long markedTick = Long.MIN_VALUE;

    private PlayerTickOrder() {}

    /**
     * Region worker, before {@code island} routes {@code inv} to Main: the island observes players
     * when that body can observe one ({@link PlayerObservation}; an escalated function pass always
     * can). An island whose routed commands cannot observe a player orders no player tick.
     */
    static void noteRouted(IslandRegistry.PIsland island, IslandCommands.Invocation inv) {
        if (!ENABLED || island == null || inv == null) return;
        if (observes(inv)) noteObserver(island, moves(inv));
    }

    /** True when the routed body {@code inv}, which can observe a player, can move or kill one. */
    static boolean moves(IslandCommands.Invocation inv) {
        byte known = inv.movesPlayers;
        if (known == 1) return true;
        if (known == 2) return false;
        boolean moves = !"command_block".equals(inv.sourceKind) || PlayerObservation.movesPlayer(inv.command);
        inv.movesPlayers = moves ? (byte) 1 : (byte) 2;
        return moves;
    }

    /** True when the routed body {@code inv} can observe a player now. */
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
     * Region worker, before a routed body may run in its island's fence lease: false when it can
     * observe a player whose doTick of {@code ownerTime - 1} has not run (the lease would hold that
     * player's island; the queued path defers it instead).
     */
    static boolean mustWaitForPlayers(IslandCommands.Invocation inv, long ownerTime) {
        return ENABLED && ownerTime != Long.MIN_VALUE && observes(inv) && playersBehind(ownerTime - 1, false);
    }

    /**
     * FIX11 c5 (item 5): {@link #deferRouted} without its side effects (no deferral starts or ends,
     * nothing is counted), for a pre-check before a bounded drain takes its fence.
     */
    static boolean deferredNow(IslandCommands.Invocation inv, long ownerTime, long now) {
        if (!ENABLED || ownerTime == Long.MIN_VALUE) return false;
        if (!(observes(inv) && playersBehind(ownerTime - 1, false))) return false;
        long since = inv.deferSince;
        return since == 0L || since != -1L && now - since <= WAIT_NANOS;
    }

    /**
     * Physical Main, draining the routed batch (edge 4 of the order: a command of tick L comes after
     * every player's doTick of L-1): true when {@code inv}, bound to its island's tick
     * {@code ownerTime}, can observe a player and an island with players has not run its doTick of
     * {@code ownerTime - 1}. Main leaves it queued (its island stays parked) and runs the others;
     * the next drain checks it again. At most {@link #WAIT_NANOS}, then it runs (counted): FIX11
     * 26.4 (item 5) wakes a sleeping Main at that bound ({@link #DEFER_WAKE_AT}), so the body runs
     * at its bound or at Main's next drain while Main is busy in its tick (the excess is counted,
     * {@code d12ObsDeferOverMaxUs}).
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

    /**
     * Physical Main, in vanilla's wait for tasks ({@code MinecraftServer.waitForTasks}; between
     * ticks it parks until the next tick unless a task arrives): the park, cut to end at the
     * earliest deferral bound.
     */
    public static long clampTaskWait(long parkNanos) {
        long at = DEFER_WAKE_AT.get();
        if (at == Long.MAX_VALUE) return parkNanos;
        long left = at - System.nanoTime();
        return left < parkNanos ? Math.max(0L, left) : parkNanos;
    }

    /**
     * Physical Main, right after that park: at a deferral bound, queues the routed drain the nudge
     * of {@link #afterPlayersLate} queues, so the deferred body runs (its fallback) at its bound.
     */
    public static void afterTaskWait(net.minecraft.server.MinecraftServer server) {
        long at = DEFER_WAKE_AT.get();
        if (at == Long.MAX_VALUE || System.nanoTime() - at < 0) return;
        if (!DEFER_WAKE_AT.compareAndSet(at, Long.MAX_VALUE)) return;
        if (DEFERRED.get() <= 0 || !IslandCommands.hasRoutedPending()) return;
        DEFER_BOUND_WAKES.increment();
        RegionScheduler.runSuccessBodyIfHealthy(() -> server.schedule(new net.minecraft.server.TickTask(
                server.getTickCount(), () -> {
                    if (IslandCommands.hasRoutedPending()) IslandCommands.drainRoutedBatch(true);
                })));
    }

    /**
     * Region worker, at the unit tail right after the players' late turns of {@code island}:
     * publishes their doTick, and asks Main to drain the routed bodies deferred for it.
     */
    static void afterPlayersLate(IslandRegistry.PIsland island) {
        if (!ENABLED || island == null || island.playerStates.isEmpty()) return;
        island.playersDoneL = island.logicalTick + 1;
        if (DEFERRED.get() <= 0) return;
        var server = RegionScheduler.getServer();
        if (server == null) return;
        DEFER_NUDGES.increment();
        RegionScheduler.runSuccessBodyIfHealthy(() -> server.schedule(new net.minecraft.server.TickTask(
                server.getTickCount(), () -> {
                    if (IslandCommands.hasRoutedPending()) IslandCommands.drainRoutedBatch(true);
                })));
    }

    /**
     * Physical Main, under the routed batch's fence, as it enters the body {@code inv} of tick
     * {@code ownerTime}: the exact detectors of the order at the point of observation.
     */
    static void observedAt(IslandCommands.Invocation inv, long ownerTime) {
        if (!ENABLED || ownerTime == Long.MIN_VALUE || !observes(inv)) return;
        OBSERVING_RUNS.increment();
        boolean before = false;
        boolean after = false;
        for (RegionizedServer rs : RegionScheduler.publishedLevels()) {
            for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
                if (island.retired || !hasPlayers(island) || island.id == inv.sourceIslandId) continue;
                long done = Math.max(island.logicalTick, island.playersDoneL);
                // A lagging island is on another timeline (not waited for, counted as lagging).
                if (done < ownerTime - 1 && done >= ownerTime - 1 - ACTIVE_TICKS) before = true;
                if (done >= ownerTime && !island.playerStates.isEmpty()) after = true;
            }
        }
        if (before) OBSERVED_BEFORE_PLAYER.increment();
        if (after) OBSERVED_AFTER_PLAYER.increment();
    }

    /**
     * Physical Main, at its {@code #tick} head of tick T+1 ({@code T = MainClock.tick()}), when
     * Main-resident {@code #tick} roots run (they can observe players): vanilla runs them after
     * every player's doTick of T. Waits until each island with players ran it, pumping the routed
     * batch (the observers' commands those islands wait for) and the Main-sync work. At most
     * {@link #WAIT_NANOS} (counted); an island lagging by more than {@link #ACTIVE_TICKS} is not
     * waited for (counted).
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
            RegionScheduler.throwWorkerFailureIfAny();
            IslandCommands.drainMainChunkServices();
            // Not a plain boundary (inside the function tick): no fence lease. FIX11 c5 (item 5):
            // within this wait's bound.
            IslandCommands.drainRoutedBatchUntil(start + WAIT_NANOS);
            RegionScheduler.drainMainSyncOutOfPhase();
            java.util.concurrent.locks.LockSupport.parkNanos(20_000L);
        }
        long waited = System.nanoTime() - start;
        HEAD_WAIT_NANOS.add(waited);
        HEAD_WAIT_MAX_NANOS.accumulateAndGet(waited, Math::max);
    }

    /** Cache of {@link #rootObservesPlayers}: per plan generation, per root function. */
    private static FunctionPlan observedPlan;
    private static final java.util.IdentityHashMap<Object, PlayerObservation.Scan> ROOT_SCANS =
            new java.util.IdentityHashMap<>();

    /**
     * Physical Main, at the {@code #tick} head: true when the Main-resident root {@code function}
     * of {@code plan} can observe a player ({@link PlayerObservation} over each of its lines as
     * function lines; a root without analysed lines, a macro or a call of another function can).
     * Only such roots make the head wait for the players' doTick ({@link #beforeMainHead}).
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
                java.util.ArrayList<String> names = new java.util.ArrayList<>();
                boolean always = false;
                for (FunctionPlan.LinePlan line : root.lines()) {
                    PlayerObservation.Scan s = PlayerObservation.scan(line.text(), true);
                    if (s.always()) {
                        always = true;
                        break;
                    }
                    java.util.Collections.addAll(names, s.names());
                }
                scan = always ? PlayerObservation.Scan.OBSERVES
                        : new PlayerObservation.Scan(false, names.toArray(new String[0]));
                break;
            }
            ROOT_SCANS.put(function, scan);
        }
        return PlayerObservation.observes(scan);
    }

    /** Region worker: {@code island} runs a command-block run or escalates a function pass now. */
    /** Chain blocks {@link #commandBlockScan} reads behind a head; a longer chain counts as observing. */
    static final int CHAIN_SCAN_MAX = 64;

    /** {@link #commandBlockScan}: a command of the run can observe a player. */
    static final int SCAN_OBSERVES = 1;
    /** {@link #commandBlockScan}: a command of the run can move or kill a player. */
    static final int SCAN_MOVES = 2;

    /**
     * FIX11 c4 (C): can the command-block run at {@code pos} (an impulse or repeat block and the chain
     * it runs) observe a player ({@link #SCAN_OBSERVES}), and move or kill one ({@link #SCAN_MOVES})?
     * Yes when its own command or the command of a chain block it runs can ({@link PlayerObservation}):
     * a chain block, a conditional one too, can observe in the first tick it runs, so the run marks
     * its island before. The chain is followed as vanilla's {@code CommandBlock.executeChain} does
     * (each chain block's facing), at most {@link #CHAIN_SCAN_MAX} blocks. Island worker, in the
     * block's tick; null arguments, a longer chain, an unloaded block or a chain block without its
     * block entity count as both.
     */
    static int commandBlockScan(net.minecraft.server.level.ServerLevel level,
                                net.minecraft.core.BlockPos pos,
                                net.minecraft.world.level.block.state.BlockState state) {
        int all = SCAN_OBSERVES | SCAN_MOVES;
        if (level == null || pos == null || state == null) return all;
        int found = 0;
        net.minecraft.core.BlockPos at = pos;
        net.minecraft.world.level.block.state.BlockState block = state;
        for (int i = 0; i <= CHAIN_SCAN_MAX; i++) {
            if (!(level.getBlockEntity(at)
                    instanceof net.minecraft.world.level.block.entity.CommandBlockEntity cbe)) {
                return all;
            }
            String command = cbe.getCommandBlock().getCommand();
            if (command != null && !command.isBlank() && PlayerObservation.observes(command, false)) {
                found |= SCAN_OBSERVES;
                if (PlayerObservation.movesPlayer(command)) return all;
            }
            if (!block.hasProperty(net.minecraft.world.level.block.CommandBlock.FACING)) return all;
            at = at.relative(block.getValue(net.minecraft.world.level.block.CommandBlock.FACING));
            if (!level.isLoaded(at)) return all;
            block = level.getBlockState(at);
            if (!block.is(net.minecraft.world.level.block.Blocks.CHAIN_COMMAND_BLOCK)) return found;
        }
        return all;
    }

    static void noteObserver(IslandRegistry.PIsland island) {
        noteObserver(island, false);
    }

    /** {@link #noteObserver(IslandRegistry.PIsland)}; {@code moves}: the run can also move or kill a player. */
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

    /** True when {@code other} published its command phases of tick {@code l} (or is gone). */
    static boolean done(IslandRegistry.PIsland other, long l) {
        return other.retired || other.logicalTick >= l || other.commandsDoneL >= l;
    }

    /**
     * True when an observer other than {@code island} has not published tick {@code l} yet and is
     * waited for: not lagging, and with {@code sameOrEarlier} of the same or an earlier level.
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

    private static int levelOrder(ServerLevel level) {
        return level == null ? -1 : CommandLevelOrder.order(level);
    }

    /**
     * Players tick in the island's next unit: players attached to it, or a player between island
     * owners in its chunks at Main's publish of that tick ({@link #markArrivals}).
     */
    static boolean hasPlayers(IslandRegistry.PIsland island) {
        return !island.playerStates.isEmpty() || island.playerArrivalL >= island.logicalTick + 1;
    }

    /**
     * Physical Main, at the publish of its tick {@code tick} (before any island may start a unit of
     * it): marks the island in whose chunks a player between island owners stands (Main ticks it,
     * or its A5 handoff is in flight: after a teleport, a death, a dimension change, a login or a
     * walk into another island). That island attaches the player inside its unit, after the pacer
     * gate checked it, so without the mark its first player tick ran before the observers' commands
     * of the tick. Once per Main tick, only while observers exist; reads only players Main owns.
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
     * Physical Main, right before the connection tick of its tick T, when it ticks players itself
     * (between island owners: riders, the dead, a handoff in flight): vanilla runs their
     * {@code doTick} of T after every command of T. FIX11 c4: Main waits until every observer
     * published T (c3 only counted it), pumping the routed batch those observers wait for, the
     * Main-sync work and the chunk services. At most {@link #WAIT_NANOS}; after it the players
     * Main ticks are counted ({@code d12MainPlayerBeforeObservers}) and tick before those commands.
     * An observer lagging by more than {@link #ACTIVE_TICKS} is not waited for.
     *
     * <p>FIX11 c4 (item 2): with no such player, Main still waits, for the observers whose commands
     * can move or kill a player ({@link IslandRegistry.PIsland#playerMoveRunNanos}) while players
     * are online: such a command of T (a routed {@code tp} or {@code kill}) hands an island's player
     * to Main and owes its tick of T, which Main lands right after this wait
     * ({@code AsyncIslandPlayerTicks.landBeforeConnections}); after the connection tick its
     * {@code doTick} of T would be lost. Counted apart ({@code d12MainMoverWaits}); same bound.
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
            RegionScheduler.throwWorkerFailureIfAny();
            IslandCommands.drainMainChunkServices();
            // FIX11 c5 (item 5): within this wait's bound.
            IslandCommands.drainRoutedBatchUntil(start + WAIT_NANOS);
            RegionScheduler.drainMainSyncOutOfPhase();
            java.util.concurrent.locks.LockSupport.parkNanos(20_000L);
        }
        long waited = System.nanoTime() - start;
        (moversOnly ? MOVER_WAIT_NANOS : MAIN_PLAYER_WAIT_NANOS).add(waited);
        (moversOnly ? MOVER_WAIT_MAX_NANOS : MAIN_PLAYER_WAIT_MAX_NANOS).accumulateAndGet(waited, Math::max);
    }

    /**
     * An observer (not lagging) that has not published its command phases of tick {@code t};
     * with {@code moversOnly} one whose commands can move or kill a player.
     */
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

    /** An island whose last run or routed body that can move or kill a player is recent. */
    static boolean mover(IslandRegistry.PIsland island, long now) {
        long last = island.playerMoveRunNanos;
        return last != 0L && now - last <= OBSERVER_KEEP_NANOS;
    }

    /** An island whose units the pacer gate orders: players and no observer itself (c3; off by default). */
    private static boolean gated(IslandRegistry.PIsland island, long now) {
        return ENABLED && GATE && !OBSERVERS.isEmpty() && hasPlayers(island) && !observer(island, now);
    }

    /**
     * Pacer daemon, before admission of the next unit (tick {@code logicalTick + 1}) of an island
     * with players: 0 when it may start, else the delay after which the pacer re-checks it (an
     * observer's progress wakes it earlier). Counts and times the wait; ends it after
     * {@link #WAIT_NANOS}.
     */
    static long gate(IslandRegistry.PIsland island, long now) {
        if (!gated(island, now)) return endGate(island, now);
        long l = island.logicalTick + 1;
        boolean first = island.playerOrderCheckedL != l;
        if (first) {
            island.playerOrderCheckedL = l;
            GATE_CHECKS.increment();
        }
        if (!pending(island, l, now, false, first)) return endGate(island, now);
        long since = island.playerOrderWaitSince;
        if (since == 0L) {
            since = now;
            island.playerOrderWaitSince = now;
            GATE_WAITS.increment();
        }
        long left = WAIT_NANOS - (now - since);
        if (left <= 0L) {
            GATE_TIMEOUTS.increment();
            return endGate(island, now);
        }
        return Math.max(100_000L, Math.min(RETRY_NANOS, left));
    }

    private static long endGate(IslandRegistry.PIsland island, long now) {
        long since = island.playerOrderWaitSince;
        if (since != 0L) {
            island.playerOrderWaitSince = 0L;
            long waited = now - since;
            GATE_WAIT_NANOS.add(waited);
            GATE_WAIT_MAX_NANOS.accumulateAndGet(waited, Math::max);
        }
        return 0L;
    }

    /** Pure: true when the gate lets the island's next unit start now (ignoring the bound). */
    static boolean ready(IslandRegistry.PIsland island) {
        long now = System.nanoTime();
        return !gated(island, now) || !pending(island, island.logicalTick + 1, now, false, false);
    }

    /**
     * Region worker, inside the unit of {@code island} (unit tick {@code logicalTick + 1}), after
     * its block events and before its entity phase: publishes that its command phases of the tick
     * ran, wakes the gated islands, and parks an observer with players for the observers of the
     * same or an earlier level.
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
        if (observer && GATE) TemporalControl.PACER.observerProgress();
        if (!players) return;
        // FIX11 c4: every island with players parks here (c3: only observers; the others waited
        // in the pacer before their whole unit). An observer waits for the observers of the same
        // or an earlier level (CommandLevelOrder orders later levels); any other island for all.
        // During /tick step or global sprint Main joins one dimension before
        // starting the next. A later dimension cannot publish while we wait.
        boolean sameOrEarlier = observer || island.globalSprintRequest != null;
        PARK_CHECKS.increment();
        if (!pending(island, l, now, sameOrEarlier, true)) return;
        int cap = Math.max(0, RegionScheduler.workerCount() - 1);
        if (PARKED.incrementAndGet() > cap) {
            PARKED.decrementAndGet();
            PARK_CAPPED.increment();
            return;
        }
        // FIX11 c4: parked, the unit waits on Main's routed batch (the observers' commands), so
        // Main's claim spins on this island run a queued batch instead of waiting for the bound.
        island.playerOrderParked = true;
        try {
            PARKS.increment();
            long[] frameNanos = new long[1];
            boolean[] mainClaim = new boolean[1];
            boolean[] noPlayers = new boolean[1];
            boolean[] sampled = new boolean[1];
            IslandCommands.ParkStalls stalls = new IslandCommands.ParkStalls(now, PARK_WALL_CAP_NANOS, PARK_STALL_NANOS);
            // FIX11 c4: the park does not yield to a Main claim (c3 did: the players then ticked
            // before the observers' commands); Main's claim spin runs the routed batch meanwhile.
            // FIX11 26.4 (item 2): it ends when the island has no player left to order (the last one
            // went to Main in a handoff: the park had no purpose and ran out its bound).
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
     * Counted residual: an observer already published tick {@code l + 1} while the players of
     * {@code island} have not ticked {@code l} (the island was held behind it). Those commands of
     * {@code l + 1} saw the players as of {@code l - 1}; nothing orders them after this island.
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
     * Physical Main, in a wait for the claims of several islands (the per-level quiesce, the
     * bucket drain) that found {@code parked} parked for the player order with no routed body
     * queued. Its observers have not routed their commands of the tick, and the caller's claim
     * intents keep them from starting their units, so the park could end only on its bound (and
     * the players would tick before those commands). The caller withdrew its intents; this runs
     * the observers' routed bodies as they come until the park ended. Bounded (the park's own
     * bound; a cap of four bounds behind it, counted), then the caller takes its claims again.
     */
    static void awaitParkForMain(IslandRegistry.PIsland parked, boolean levelQuiesce) {
        MAIN_PARK_YIELDS.increment();
        // FIX11 c5 (item 7): which of the two waits yielded.
        if (levelQuiesce) MAIN_PARK_YIELDS_LEVEL_QUIESCE.increment();
        long start = System.nanoTime();
        while (parked.playerOrderParked) {
            if (System.nanoTime() - start > 4L * WAIT_NANOS || !RegionScheduler.poolRunning()) {
                MAIN_PARK_YIELD_TIMEOUTS.increment();
                break;
            }
            RegionScheduler.throwWorkerFailureIfAny();
            if (IslandCommands.hasRoutedPending()) {
                // FIX11 c5 (item 5): within this wait's bound.
                long executed = IslandCommands.routedExecuted();
                IslandCommands.drainRoutedBatchUntil(start + 4L * WAIT_NANOS);
                if (IslandCommands.routedExecuted() != executed) continue;
            }
            IslandCommands.drainMainChunkServices();
            java.util.concurrent.locks.LockSupport.parkNanos(20_000L);
        }
        long waited = System.nanoTime() - start;
        MAIN_PARK_YIELD_NANOS.add(waited);
        MAIN_PARK_YIELD_MAX_NANOS.accumulateAndGet(waited, Math::max);
    }

    static void noteWake(int n) {
        if (n > 0) WAKES.add(n);
    }

    static void resetForTest() {
        OBSERVERS.clear();
        PARKED.set(0);
        markedTick = Long.MIN_VALUE;
    }

    static String diagnostics() {
        if (!ENABLED) return " d12PlayerOrder=false";
        return " d12PlayerOrder=true d12PlayerOrderObservers=" + OBSERVERS.size()
                + " d12PlayerGateChecks=" + GATE_CHECKS.sum()
                + " d12PlayerGateWaits=" + GATE_WAITS.sum()
                + " d12PlayerGateWaitUs=" + GATE_WAIT_NANOS.sum() / 1_000
                + " d12PlayerGateWaitMaxUs=" + GATE_WAIT_MAX_NANOS.get() / 1_000
                + " d12PlayerGateTimeouts=" + GATE_TIMEOUTS.sum()
                + " d12PlayerGateWakes=" + WAKES.sum()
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
                + " d12PlayerOrderGate=" + GATE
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
