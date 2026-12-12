package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CollectionTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Design 12: commands whose whole footprint is command state run without the all-island fence.
 *
 * <p>Command state is the server-wide state that only commands write: fake-player scores, command
 * storage and custom random sequences, plus blocks of the executing island itself. A command block
 * whose command touches nothing else runs inline on its island's thread (no routing to Main, no
 * park, no fence). A Main command (console, RCON, player) of the same shape runs on Main without
 * quiescing the islands. With coupling groups ({@link CouplingGroups}) all command blocks of a
 * level form one island, so they keep vanilla's order among themselves.
 *
 * <p>Exclusion is a fair read/write lock instead of the fence:
 * <ul>
 *   <li>write: every inline command-state command (island or Main). Writers exclude each other.</li>
 *   <li>read: every other thread that touches command state while islands run: owner-local
 *   function bodies and their fake-score pre-check (they read fake scores and storage, and keep
 *   the live storage compound while a line runs), criteria score writes of players (they write
 *   their own holder's score map, which a fake-holder writer could share by name), and the
 *   scoreboard sync of a joining player on Main. Readers do not exclude each other.</li>
 *   <li>everything else that touches command state runs under the all-island fence (routed bodies,
 *   fenced Main commands and functions, saves), so no island runs, including no lock holder.</li>
 * </ul>
 *
 * <p>Bounded wait: a writer tries the lock for {@link #ISLAND_WAIT_NANOS} (island) or
 * {@link #MAIN_WAIT_NANOS} (Main). On timeout the command takes its previous path (island: routed
 * to Main under the fence; Main: the fence). Readers never hold the lock across a wait for Main
 * or another island, except a reader that parks inside an owner-local body for a fenced
 * escalation; a writer then times out and falls back.
 *
 * <p>FIX11 adds the Main window ({@link #runMainWindow}): datapack functions whose whole call
 * closure is command state ({@link CommandStateFunctions}) and, when switched on, Main commands of
 * that shape run under the write lock instead of the all-island fence. The window first lands a
 * head or tail write on a common island boundary (FIX10 {@link LandingGate}, without the fence),
 * then claims every island that can run command-state commands inline (each level's command
 * island and every island that ran one in the last second), so the write falls between two units
 * of each of them, as under the fence; other islands only read command state, under the read side.
 * It also bounds the storage an inline command may copy ({@code fabrolia.d12.storageInlineMaxTags})
 * and orders inline commands of different levels ({@link CommandLevelOrder}).
 *
 * <p>Feature off ({@code -Dfabrolia.orderIds=false}, {@code -Dfabrolia.coupling=false} or
 * {@code -Dfabrolia.d12.inline=false}): {@link #ENABLED} is a constant false; no lock is taken.
 */
public final class CommandState {
    public static final boolean ENABLED = CouplingGroups.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.d12.inline", "true"));
    /**
     * Main commands of command-state shape under the write lock instead of the fence. Off by
     * default: vanilla runs console and RCON commands between ticks, and FIX10 reproduces that by
     * landing them on a common island boundary inside the fence (the write-landing gate). Skipping the fence
     * skips the landing, so such a write could fall between two command blocks of one island tick.
     */
    public static final boolean MAIN_ENABLED = ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.d12.main", "false"));

    /**
     * FIX11 step 3: a datapack function whose whole call closure is command state runs in the Main
     * window instead of the all-island function fence; the same for {@code /schedule} of it.
     */
    public static final boolean FUNCTIONS_ENABLED = ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.d12.functions", "true"));

    static final long ISLAND_WAIT_NANOS =
            Long.getLong("fabrolia.d12.islandWaitMicros", 2_000L) * 1_000L;
    static final long MAIN_WAIT_NANOS =
            Long.getLong("fabrolia.d12.mainWaitMicros", 20_000L) * 1_000L;
    /** Main window: total time to take the claims of the command-state islands. */
    static final long CLAIM_WAIT_NANOS =
            Long.getLong("fabrolia.d12.claimWaitMicros", 20_000L) * 1_000L;
    /** An island that ran an inline command-state command this recently is claimed by the window. */
    static final long RECENT_INLINE_NANOS = 1_000_000_000L;
    /**
     * FIX11 step 8: an inline command copies each storage compound it reads ({@code get} under the
     * write side, see {@code CommandStorageCommandStateMixin}). Above this many tags in one
     * compound the command takes the old path (route or fence) instead. Negative: no bound.
     *
     * <p>Choice of 4096: copying a tag costs roughly 50–100 ns (one object, plus a map entry for a
     * compound member), so a copy of 4096 tags costs about 0.2–0.4 ms, a fifth of the island
     * writer's 2 ms lock bound; readers of other islands wait for at most that much more. The size
     * check walks at most this many tags (no copy), a few µs.
     */
    static final int STORAGE_MAX_TAGS = Integer.getInteger("fabrolia.d12.storageInlineMaxTags", 4096);

    /**
     * FIX11 c2 (review B1): one island run is atomic against other command-state writers, as in
     * vanilla, where nothing runs between two blocks of one chain. A run is one
     * {@code CommandBlock.tick} on a region worker: the impulse or repeat head and the chain blocks
     * it executes in that tick ({@link #islandRun}). Its first inline command-state command takes
     * the write side as before (order token, {@link #ISLAND_WAIT_NANOS} bound, routed fallback);
     * the run keeps it until it ends. It releases it earlier only before its island parks for
     * Main (a routed command of the chain): Main's fenced body reads command state, and readers of
     * other islands blocked on the write side would never let Main's fence complete. The run's
     * later commands take it again (counted as a split; the chain is then atomic per segment
     * between routed commands, as Main runs the routed command under the fence at that point).
     *
     * <p>Waits on a held run: a writer of another island waits at most {@link #ISLAND_WAIT_NANOS}
     * and routes (Main runs it under the fence, after the run); Main's window writer waits at most
     * {@code MAIN_WAIT_NANOS} and takes the fence; a reader waits for the rest of the run, which
     * vanilla runs whole in its tick too (one chain, at most {@code maxCommandChainLength}
     * blocks), with {@link #READ_FAIL_NANOS} as the fail-stop bound. Island function head passes
     * hold the read side for the whole pass in the same way ({@code IslandFunctionHead.runIslandHead}).
     * Switch: {@code -Dfabrolia.d12.runHold=false} (per command, the c1 behaviour).
     */
    static volatile boolean RUN_HOLD = Boolean.parseBoolean(System.getProperty("fabrolia.d12.runHold", "true"));
    /**
     * Off by default (0). When set, a run that has held the write side this long while another
     * thread waits for the lock gives it up at its next inline command (counted as a yield). That
     * bounds a reader's wait for one long chain, but a reader or writer that gets in then sees the
     * chain half done, which vanilla never shows (f11_atomic with the level order off: one record
     * of 177 broken at 2000 µs), so it is not the default.
     */
    static volatile long RUN_YIELD_NANOS = Long.getLong("fabrolia.d12.runYieldMicros", 0L) * 1_000L;
    /**
     * A reader that has not got the read side after this long fails the server (fail-stop instead
     * of a hang). Every writer holds the write side for one command, one run (one chain, which a
     * vanilla tick runs whole) or one Main window (one function, which a
     * vanilla tick would run whole), so only a stuck writer reaches it; 60 s is the vanilla
     * watchdog's tick limit.
     */
    static final long READ_FAIL_NANOS = Long.getLong("fabrolia.d12.readFailMillis", 60_000L) * 1_000_000L;
    /** Main's waits for the lock are sliced so it keeps servicing chunk executors (review M7). */
    static final long MAIN_SLICE_NANOS = 250_000L;

    private CommandState() {}

    private static final ReentrantReadWriteLock LOCK = new ReentrantReadWriteLock(true);

    // Diagnostics (read by the orderids debug line).
    static final LongAdder ISLAND_INLINE = new LongAdder();
    static final LongAdder MAIN_INLINE = new LongAdder();
    static final LongAdder NOT_STATE = new LongAdder();
    static final LongAdder HOLDER_ROUTED = new LongAdder();
    static final LongAdder WRITE_CONTENDED = new LongAdder();
    static final LongAdder WRITE_WAIT_NANOS = new LongAdder();
    static final LongAdder WRITE_TIMEOUTS = new LongAdder();
    static final LongAdder READ_CONTENDED = new LongAdder();
    static final LongAdder READ_WAIT_NANOS = new LongAdder();
    static final LongAdder FUNCTION_INLINE = new LongAdder();
    static final LongAdder STORAGE_ROUTED = new LongAdder();
    static final LongAdder CLAIMS = new LongAdder();
    static final LongAdder CLAIM_CONTENDED = new LongAdder();
    static final LongAdder CLAIM_WAIT_NANOS_TOTAL = new LongAdder();
    static final LongAdder CLAIM_TIMEOUTS = new LongAdder();
    static final LongAdder CLAIM_PLAYER_PARKED = new LongAdder();
    static final LongAdder WINDOW_LANDINGS = new LongAdder();
    static final LongAdder FUNCTION_NOT_STATE = new LongAdder();
    static final LongAdder WINDOW_HOLD_NANOS = new LongAdder();
    static final java.util.concurrent.atomic.AtomicLong WINDOW_HOLD_MAX_NANOS = new java.util.concurrent.atomic.AtomicLong();
    /** FIX11 c2 (B1): island runs that held the write side, their hold time, splits and yields. */
    static final LongAdder RUNS = new LongAdder();
    static final LongAdder RUN_REUSED = new LongAdder();
    static final LongAdder RUN_HOLD_NANOS = new LongAdder();
    static final java.util.concurrent.atomic.AtomicLong RUN_HOLD_MAX_NANOS = new java.util.concurrent.atomic.AtomicLong();
    static final LongAdder RUN_SPLITS = new LongAdder();
    static final LongAdder RUN_YIELDS = new LongAdder();
    static final java.util.concurrent.atomic.AtomicLong READ_WAIT_MAX_NANOS = new java.util.concurrent.atomic.AtomicLong();
    static final java.util.concurrent.atomic.AtomicLong WRITE_WAIT_MAX_NANOS = new java.util.concurrent.atomic.AtomicLong();
    /** Island function head passes that held the read side, and the longest such hold. */
    static final LongAdder PASS_HOLDS = new LongAdder();
    static final java.util.concurrent.atomic.AtomicLong PASS_HOLD_MAX_NANOS = new java.util.concurrent.atomic.AtomicLong();
    /** Commands that keep the routed/fenced path, by reason (root or rule), for the frequency table. */
    private static final ConcurrentHashMap<String, LongAdder> ROUTED_REASONS = new ConcurrentHashMap<>();

    /**
     * A parsed command: whether its shape is command state only, and what to check per run.
     * {@code storages}: command storage ids it reads or writes; {@code calls}: functions it calls
     * (function lines only, {@link #parseLine}).
     */
    record Plan(boolean ok, String[] holders, String[] blockCoords, String[] storages, String[] calls,
                String reason) {
        static Plan reject(String reason) {
            return new Plan(false, new String[0], new String[0], new String[0], new String[0], reason);
        }
    }

    private static final ConcurrentHashMap<String, Plan> PLANS = new ConcurrentHashMap<>();

    // ------------------------------------------------------------------ writers

    /**
     * Region worker, inside the unit of the island that owns {@code d}, for a command block of that
     * island. Runs {@code body} inline when the command is command-state only and the lock is
     * taken within the bound; returns null when the command must take the routed path.
     */
    static Boolean tryIslandInline(String command, BlockPos src, RegionizedServer rs, EpochDomain d,
                                   BooleanSupplier body) {
        Plan plan = plan(command);
        if (!plan.ok()) {
            reject(plan.reason());
            return null;
        }
        if (!holdersOwnable(plan)) return null;
        String[] c = plan.blockCoords();
        for (int i = 0; i + 2 < c.length; i += 3) {
            if (!IslandCommands.tripleLocal(c, i, src, rs, d)) {
                reject("block-not-local");
                return null;
            }
        }
        // One island per level runs command-state commands: the one that holds every
        // command-block cell of its level (the coupling group). A command block in another island
        // (placed before the next coupling rebuild, or a minecart outside the group) routes.
        IslandRegistry.PIsland island = d.owner;
        if (island == null || !CouplingGroups.holdsAllCommandCells(island)) {
            reject("not-coupled");
            return null;
        }
        long l = d.unitGameTime;
        RegionWorkerThread w = (RegionWorkerThread) Thread.currentThread();
        boolean inRun = w.commandStateRunDepth > 0;
        // FIX11 c2 (B1): only with the optional yield (off by default, RUN_YIELD_NANOS): a run
        // that has held the write side past it while others wait gives it up here, between two of
        // its commands, and takes it again below.
        long yieldNanos = RUN_YIELD_NANOS;
        boolean yielded = false;
        if (yieldNanos > 0 && w.commandStateRunHeld && System.nanoTime() - w.commandStateRunHeldSince > yieldNanos
                && LOCK.hasQueuedThreads()) {
            endRunHold(w);
            RUN_YIELDS.increment();
            yielded = true;
        }
        boolean reused = w.commandStateRunHeld;
        if (!reused) {
            // FIX11 step 7: vanilla's level order against the command islands of other levels.
            CommandLevelOrder.beforeInline(island, l);
            // After a yield the run queues behind the waiters instead of barging past them.
            if (!lockWrite(ISLAND_WAIT_NANOS, yielded)) return null;
        }
        boolean entered = false;
        try {
            // FIX11 step 8: checked before the inline flag is set, so the size walk reads the
            // live compounds (no copy).
            if (!storagesWithinBound(rs.level.getServer(), plan.storages(), 1L)) {
                STORAGE_ROUTED.increment();
                reject("storage-size");
                return null;
            }
            entered = true;
        } finally {
            // A run's hold stays (the routed path releases it before it parks).
            if (!entered && !reused) LOCK.writeLock().unlock();
        }
        // This command's own hold (released below), unless a run keeps it.
        boolean perCommand = !reused && !(inRun && RUN_HOLD);
        if (reused) {
            RUN_REUSED.increment();
        } else if (!perCommand) {
            w.commandStateRunHeld = true;
            w.commandStateRunHeldSince = System.nanoTime();
            RUNS.increment();
        }
        boolean previous = w.commandStateInline;
        w.commandStateInline = true;
        try {
            ISLAND_INLINE.increment();
            island.commandStateInlineNanos = System.nanoTime();
            CommandLevelOrder.noteInline(island, l);
            return RegionScheduler.callSuccessBooleanIfHealthy(body);
        } finally {
            w.commandStateInline = previous;
            if (perCommand) LOCK.writeLock().unlock();
        }
    }

    /**
     * FIX11 c2 (B1): runs one island command-block tick (head plus chain) as one run: the write
     * side its first inline command takes is kept until the run ends (see {@link #RUN_HOLD}).
     * Anything else (feature off, Main, a worker outside an island) runs {@code body} as is.
     */
    public static void islandRun(Runnable body) {
        islandRun(body, null, null, null);
    }

    /**
     * {@link #islandRun(Runnable)} for the command block at {@code pos} ({@code state} its block
     * state). Null arguments: the run counts as one that can observe a player.
     */
    public static void islandRun(Runnable body, net.minecraft.server.level.ServerLevel level, BlockPos pos,
                                 net.minecraft.world.level.block.state.BlockState state) {
        if (!ENABLED || !(Thread.currentThread() instanceof RegionWorkerThread w)) {
            body.run();
            return;
        }
        if (w.commandStateRunDepth++ == 0 && PlayerTickOrder.ENABLED) {
            // FIX11 c4 (C): a run that can observe a player (its command or its chain's) makes this
            // island an observer (PlayerTickOrder) before its observing command first routes: the
            // players of that tick must already wait for it (marking only on an observing routed
            // body let a round's first conditional read come after the player's tick).
            EpochDomain d = w.currentRegion != null && w.currentRegion.domain != null
                    ? w.currentRegion.domain : w.currentDomain;
            int scan = d == null ? 0 : PlayerTickOrder.commandBlockScan(level, pos, state);
            if (scan != 0) {
                PlayerTickOrder.noteObserver(d.owner, (scan & PlayerTickOrder.SCAN_MOVES) != 0);
            }
        }
        try {
            body.run();
        } finally {
            if (--w.commandStateRunDepth == 0) endRunHold(w);
        }
    }

    /**
     * FIX11 c2 (B1): an island coordinator is about to park for Main (a routed command or function
     * line). A run's write hold ends here: Main's fenced body reads command state, and an island
     * reader blocked on the write side would never let the fence complete.
     */
    static void beforeIslandPark() {
        if (Thread.currentThread() instanceof RegionWorkerThread w && w.commandStateRunHeld) {
            endRunHold(w);
            RUN_SPLITS.increment();
        }
    }

    private static void endRunHold(RegionWorkerThread w) {
        if (!w.commandStateRunHeld) return;
        w.commandStateRunHeld = false;
        long held = System.nanoTime() - w.commandStateRunHeldSince;
        RUN_HOLD_NANOS.add(held);
        RUN_HOLD_MAX_NANOS.accumulateAndGet(held, Math::max);
        LOCK.writeLock().unlock();
    }

    /** FIX11 c2 (B1): an island function head pass held the read side for {@code nanos}. */
    static void notePassHold(long nanos) {
        PASS_HOLDS.increment();
        PASS_HOLD_MAX_NANOS.accumulateAndGet(nanos, Math::max);
    }

    /**
     * Physical Main, outside any fence: true when {@code command} was run in the Main window
     * instead of the all-island fence. Main has no island, so a command that names a block routes.
     */
    public static boolean tryMainInline(String command, Runnable body) {
        if (!MAIN_ENABLED || command == null) return false;
        Plan plan = plan(command);
        if (!plan.ok()) {
            reject("main:" + plan.reason());
            return false;
        }
        if (plan.blockCoords().length != 0) {
            reject("main:block");
            return false;
        }
        if (!runMainWindow("main:", plan.holders(), plan.storages(), 1L, body)) return false;
        MAIN_INLINE.increment();
        return true;
    }

    /**
     * Physical Main, outside any fence, for a function the active plan judged command state
     * ({@code verdict}, null for none): true when it ran in the Main window instead of the
     * all-island function fence. False: nothing ran, the caller takes the fence.
     */
    public static boolean tryMainFunction(CommandStateFunctions.Verdict verdict, Runnable body) {
        if (!FUNCTIONS_ENABLED) return false;
        if (verdict == null || !verdict.ok()) {
            // Not command state: the fence, as before (counted apart from the command reasons).
            FUNCTION_NOT_STATE.increment();
            return false;
        }
        if (!runMainWindow("fn:", verdict.holders(), verdict.storages(), Math.max(1L, verdict.storageLines()),
                body)) {
            return false;
        }
        FUNCTION_INLINE.increment();
        return true;
    }

    /**
     * The Main window: land, claim the command-state islands, take the write side, check the
     * storage bound, run {@code body}. Every step is bounded and counted; a step that fails
     * releases what was taken and returns false before {@code body} is entered.
     *
     * <ol>
     *   <li>Landing ({@link LandingGate#commandStateLandingBegins}): a head write (scheduled
     *   function) or tail write (marked Main command) lands on a common island boundary as in
     *   FIX10 (W2 sync, at most {@code fabrolia.landing.syncMs}); a Main-resident {@code #tick}
     *   root lands as a head write without W2 (FIX11 c2 B, {@link LandingGate}).</li>
     *   <li>Claims: every island that can run command-state commands inline, i.e. each level's
     *   command island ({@link CouplingGroups#isCommandIsland}) and every island that ran one in
     *   the last second. Bounded by {@link #CLAIM_WAIT_NANOS} in total; an island that waits for a
     *   routed command waits for Main, so the window gives up at once.</li>
     *   <li>Write side, bounded by {@link #MAIN_WAIT_NANOS}.</li>
     *   <li>Storage bound ({@link #STORAGE_MAX_TAGS}).</li>
     * </ol>
     *
     * A landing whose body did not run stays in force: the fence the caller takes next completes
     * it (its {@code land} returns at once, its release ends it); without a fence the next Main
     * frame ends it as abandoned.
     */
    private static boolean runMainWindow(String kind, String[] holders, String[] storages, long storageLines,
                                         Runnable body) {
        if (MAIN_WINDOW.get() != null) {
            throw new IllegalStateException("command-state window re-entered");
        }
        for (String h : holders) {
            if (!holderOwnable(h)) {
                HOLDER_ROUTED.increment();
                reject(kind + "holder");
                return false;
            }
        }
        boolean landed = LandingGate.commandStateLandingBegins();
        if (landed) WINDOW_LANDINGS.increment();
        ArrayList<IslandRegistry.PIsland> claimed = new ArrayList<>(4);
        boolean locked = false;
        boolean entered = false;
        Throwable failure = null;
        try {
            if (!claimWriters(claimed, kind)) return false;
            if (!lockWrite(MAIN_WAIT_NANOS)) return false;
            locked = true;
            if (!storagesWithinBound(RegionScheduler.getServer(), storages, storageLines)) {
                STORAGE_ROUTED.increment();
                reject(kind + "storage-size");
                return false;
            }
            if (landed) LandingGate.commandStateLandingHeld();
            entered = true;
            MAIN_WINDOW.set(Boolean.TRUE);
            long t0 = System.nanoTime();
            try {
                RegionScheduler.runSuccessBodyIfHealthy(body);
            } catch (Throwable thrown) {
                failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            } finally {
                MAIN_WINDOW.remove();
                long held = System.nanoTime() - t0;
                WINDOW_HOLD_NANOS.add(held);
                WINDOW_HOLD_MAX_NANOS.accumulateAndGet(held, Math::max);
            }
            return true;
        } finally {
            if (locked) LOCK.writeLock().unlock();
            for (IslandRegistry.PIsland island : claimed) {
                try {
                    IslandCommands.mainRelease(island);
                } catch (Throwable thrown) {
                    failure = failure == null ? thrown : FailStops.mergeFailure(failure, thrown);
                }
            }
            if (entered && landed) LandingGate.commandStateLandingEnds();
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }
    }

    /** Physical Main: claims every island that can run command-state commands inline. */
    private static boolean claimWriters(ArrayList<IslandRegistry.PIsland> claimed, String kind) {
        long now = System.nanoTime();
        long deadline = now + CLAIM_WAIT_NANOS;
        for (RegionizedServer rs : RegionScheduler.publishedLevels()) {
            if (!IslandCommands.requiresMainFence(rs)) continue;
            for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
                if (island.retired || IslandCommands.mainHolds(island)) continue;
                long stamp = island.commandStateInlineNanos;
                boolean writer = (stamp != 0 && now - stamp < RECENT_INLINE_NANOS)
                        || CouplingGroups.isCommandIsland(island);
                if (!writer) continue;
                if (!claimOne(island, deadline)) {
                    reject(kind + "claim");
                    return false;
                }
                claimed.add(island);
            }
        }
        return true;
    }

    private static boolean claimOne(IslandRegistry.PIsland island, long deadline) {
        CLAIMS.increment();
        if (IslandCommands.tryMainClaim(island, "commandStateWindow")) return true;
        CLAIM_CONTENDED.increment();
        long t0 = System.nanoTime();
        island.announceClaimInterest();
        try {
            while (true) {
                // It waits for Main (a routed command), or it is gone: the fence path handles both.
                if (island.retired || island.hasRoutedWaiter()) {
                    CLAIM_TIMEOUTS.increment();
                    return false;
                }
                if (island.playerOrderWaiter() != null) {
                    // FIX11 c4: it waits for other islands' routed commands (the player order):
                    // the fence path runs them and finds it parked at its frame.
                    CLAIM_PLAYER_PARKED.increment();
                    return false;
                }
                if (IslandCommands.tryMainClaim(island, "commandStateWindow")) return true;
                if (System.nanoTime() - deadline > 0) {
                    CLAIM_TIMEOUTS.increment();
                    return false;
                }
                // Every Main claim spin keeps servicing chunk executors (IslandCommands lock order).
                IslandCommands.drainMainChunkServices();
                RegionScheduler.throwWorkerFailureIfAny();
                LockSupport.parkNanos(20_000L);
            }
        } finally {
            island.withdrawClaimInterest();
            CLAIM_WAIT_NANOS_TOTAL.add(System.nanoTime() - t0);
        }
    }

    private static final ThreadLocal<Boolean> MAIN_WINDOW = new ThreadLocal<>();

    /**
     * Physical Main, inside the Main window: whether a nested Main command dispatch may run in
     * place. Only a command-state command without blocks or calls may; anything else would need
     * the fence, which cannot be taken while this thread holds the write side (an island reader
     * blocked on it would never let its unit end).
     */
    public static boolean nestedAllowed(String command) {
        if (command == null) return false;
        Plan plan = plan(command);
        if (!plan.ok() || plan.blockCoords().length != 0) return false;
        for (String h : plan.holders()) {
            if (!holderOwnable(h)) return false;
        }
        return true;
    }

    /**
     * Fail-stop for a fence or a blocking claim inside the Main window: islands blocked on the
     * read side cannot end their units while this thread holds the write side.
     */
    public static void forbidInMainWindow(String what) {
        if (ENABLED && MAIN_WINDOW.get() != null) {
            IslandCommands.publishAndPropagate(new IllegalStateException(
                    what + " inside a command-state window (write side held)"));
        }
    }

    /** The current thread runs an inline command-state command (it holds the write side). */
    public static boolean inlineWriterOnThisThread() {
        if (!ENABLED) return false;
        Thread t = Thread.currentThread();
        if (t instanceof RegionWorkerThread w) return w.commandStateInline;
        return MAIN_WINDOW.get() != null;
    }

    /** Tests and assertions: the current thread runs a command under the write lock. */
    static boolean writeHeldByCurrentThread() {
        return LOCK.isWriteLockedByCurrentThread();
    }

    /** Tests: a thread waits for the lock. */
    static boolean lockQueued() {
        return LOCK.hasQueuedThreads();
    }

    /** True inside the Main window (a command or a function): nested dispatch must not fence. */
    public static boolean mainWindowHeld() {
        return ENABLED && MAIN_WINDOW.get() != null;
    }

    private static boolean holdersOwnable(Plan plan) {
        for (String h : plan.holders()) {
            if (!holderOwnable(h)) {
                HOLDER_ROUTED.increment();
                reject("holder");
                return false;
            }
        }
        return true;
    }

    private static boolean lockWrite(long waitNanos) {
        return lockWrite(waitNanos, false);
    }

    /** {@code fair}: no barging first attempt (the timed attempt honours the lock's fairness). */
    private static boolean lockWrite(long waitNanos, boolean fair) {
        ReentrantReadWriteLock.WriteLock wl = LOCK.writeLock();
        if (!(fair && LOCK.hasQueuedThreads()) && wl.tryLock()) return true;
        // A thread that holds the read lock cannot upgrade; its command keeps the old path.
        if (LOCK.getReadHoldCount() > 0) {
            reject("read-held");
            return false;
        }
        WRITE_CONTENDED.increment();
        long t0 = System.nanoTime();
        boolean got = false;
        try {
            if (Thread.currentThread() instanceof RegionWorkerThread) {
                got = wl.tryLock(waitNanos, TimeUnit.NANOSECONDS);
            } else {
                // Review M7: Main keeps servicing chunk executors while it waits (an island reader
                // may wait for a chunk service; IslandCommands lock order). A no-op off Main.
                long deadline = t0 + waitNanos;
                while (true) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) break;
                    if (wl.tryLock(Math.min(left, MAIN_SLICE_NANOS), TimeUnit.NANOSECONDS)) {
                        got = true;
                        break;
                    }
                    IslandCommands.drainMainChunkServices();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            got = false;
        }
        long waited = System.nanoTime() - t0;
        WRITE_WAIT_NANOS.add(waited);
        WRITE_WAIT_MAX_NANOS.accumulateAndGet(waited, Math::max);
        if (!got) {
            WRITE_TIMEOUTS.increment();
            reject("lock-timeout");
        }
        return got;
    }

    /**
     * Writer, holding the write side, before the inline flag is set: true when the copies the
     * body may make stay within {@link #STORAGE_MAX_TAGS}, i.e. {@code storageLines} (storage lines
     * it runs, 1 for one command) times the largest compound it names.
     *
     * <p>Review M5 (documented limit, performance only): the bound counts storage lines, not storage
     * reads. The inline copy-on-read copies on every {@code CommandStorage.get}, and one line can read
     * several storages or one storage twice, so the copies a body makes can exceed the bound by that
     * factor. The result of the body does not change; only its copy cost can be larger than the
     * bound suggests. A per-line count of storage references in {@code CommandStateFunctions} would
     * make it exact.
     */
    static boolean storagesWithinBound(MinecraftServer server, String[] storages, long storageLines) {
        if (storages.length == 0 || STORAGE_MAX_TAGS < 0 || server == null) return true;
        long lines = Math.max(1L, storageLines);
        if (lines > STORAGE_MAX_TAGS) return false;
        int limit = (int) (STORAGE_MAX_TAGS / lines);
        var storage = server.getCommandStorage();
        for (String s : storages) {
            Identifier id = Identifier.tryParse(s);
            if (id == null) continue;
            if (weight(storage.get(id), limit) > limit) return false;
        }
        return true;
    }

    /**
     * Copy weight of {@code root}: one per tag, plus one per 32 elements of a primitive array.
     * Stops as soon as the weight exceeds {@code limit} (so the walk itself is bounded).
     */
    static int weight(Tag root, int limit) {
        if (root == null) return 0;
        ArrayDeque<Tag> stack = new ArrayDeque<>();
        stack.push(root);
        int w = 1;
        while (!stack.isEmpty()) {
            Tag t = stack.pop();
            if (t instanceof CompoundTag c) {
                for (Tag v : c.values()) {
                    if (++w > limit) return w;
                    stack.push(v);
                }
            } else if (t instanceof ListTag list) {
                for (Tag v : list) {
                    if (++w > limit) return w;
                    stack.push(v);
                }
            } else if (t instanceof CollectionTag array) {
                w += array.size() / 32;
                if (w > limit) return w;
            }
        }
        return w;
    }

    private static void reject(String reason) {
        NOT_STATE.increment();
        ROUTED_REASONS.computeIfAbsent(reason, k -> new LongAdder()).increment();
    }

    // ------------------------------------------------------------------ readers

    /** Runs {@code body} holding the read side (no-op when the feature is off). */
    public static void read(Runnable body) {
        if (!ENABLED) {
            body.run();
            return;
        }
        lockRead();
        try {
            body.run();
        } finally {
            LOCK.readLock().unlock();
        }
    }

    public static <T> T readValue(Supplier<T> body) {
        if (!ENABLED) return body.get();
        lockRead();
        try {
            return body.get();
        } finally {
            LOCK.readLock().unlock();
        }
    }

    private static void lockRead() {
        ReentrantReadWriteLock.ReadLock rl = LOCK.readLock();
        try {
            // tryLock(0) honours fairness: it does not barge past a queued writer.
            if (rl.tryLock(0L, TimeUnit.NANOSECONDS)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        READ_CONTENDED.increment();
        long t0 = System.nanoTime();
        // Bounded (FIX11 c2): a writer holds the lock for one command, one island run or one Main
        // window, each bounded; a reader still waiting after READ_FAIL_NANOS found a stuck writer
        // and fails the server instead of hanging it. Main waits in slices and keeps servicing
        // chunk executors meanwhile (review M7).
        boolean main = !(Thread.currentThread() instanceof RegionWorkerThread);
        long deadline = t0 + READ_FAIL_NANOS;
        boolean got = false;
        try {
            while (!got) {
                long left = deadline - System.nanoTime();
                if (left <= 0) break;
                got = rl.tryLock(main ? Math.min(left, MAIN_SLICE_NANOS) : left, TimeUnit.NANOSECONDS);
                if (!got && main) IslandCommands.drainMainChunkServices();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            // Keep the read semantics: an interrupted reader still needs the lock.
            rl.lock();
            got = true;
        }
        long waited = System.nanoTime() - t0;
        READ_WAIT_NANOS.add(waited);
        READ_WAIT_MAX_NANOS.accumulateAndGet(waited, Math::max);
        if (!got) {
            throw new IllegalStateException("command-state read side not acquired within "
                    + (READ_FAIL_NANOS / 1_000_000L) + " ms on " + Thread.currentThread().getName()
                    + " (a writer is stuck; write locked=" + LOCK.isWriteLocked() + ")");
        }
    }

    // ------------------------------------------------------------------ holders

    /**
     * Holders other threads can write outside the fence are excluded: selectors and wildcards
     * (they reach entities), UUID holders (a non-player entity's removal resets them on its island)
     * and online players (their own island writes criteria scores and the holder is also their
     * team member name).
     */
    static boolean holderOwnable(String h) {
        if (h.isEmpty() || h.charAt(0) == '@' || h.equals("*")) return false;
        if (looksLikeUuid(h)) return false;
        return !FunctionPlayerSnapshot.isOnlinePlayerName(h);
    }

    /**
     * Exactly the names vanilla's {@code ScoreHolderArgument} resolves as an entity UUID: it tries
     * {@link java.util.UUID#fromString} on every name (review I3; a signed group such as
     * {@code +1-2-3-4-5} parses). {@code fromString} accepts only strings of at most 36 chars with
     * exactly four dashes, so the cheap pre-check keeps the exception off the common path.
     */
    static boolean looksLikeUuid(String h) {
        if (h.length() > 36) return false;
        int dashes = 0;
        for (int i = 0; i < h.length(); i++) {
            if (h.charAt(i) == '-') dashes++;
        }
        if (dashes != 4) return false;
        try {
            java.util.UUID.fromString(h);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ grammar

    static Plan plan(String command) {
        Plan p = PLANS.get(command);
        if (p != null) return p;
        p = parse(command);
        if (PLANS.size() > 4096) PLANS.clear();
        PLANS.put(command, p);
        return p;
    }

    /** A single command (command block, console, RCON, player): no {@code function}, no {@code return}. */
    static Plan parse(String command) {
        return parse(command, false);
    }

    /**
     * FIX11: one line of a datapack function. As {@link #parse}, plus plain {@code function <id>}
     * calls (recorded in {@link Plan#calls}; a tag, macro arguments or {@code with} are not command
     * state) and {@code return <int>|fail|run <command>}.
     */
    static Plan parseLine(String text) {
        return parse(text, true);
    }

    private static Plan parse(String command, boolean functionLine) {
        String s = command.startsWith("/") ? command.substring(1) : command;
        List<String> tok = tokens(s.trim());
        if (tok == null || tok.isEmpty()) return Plan.reject("unparsed");
        Footprint f = new Footprint(functionLine);
        String r = command(tok, 0, f);
        if (r != null) return Plan.reject(r);
        for (String h : f.holders) {
            // selectors and the wildcard reach entities and every holder
            if (!isName(h)) return Plan.reject("selector");
        }
        return new Plan(true, f.holders.toArray(new String[0]), f.blocks.toArray(new String[0]),
                f.storages.toArray(new String[0]), f.calls.toArray(new String[0]), "ok");
    }

    /** What one command touches; {@code functionLine} admits calls and {@code return}. */
    private static final class Footprint {
        final boolean functionLine;
        final ArrayList<String> holders = new ArrayList<>(2);
        final ArrayList<String> blocks = new ArrayList<>(0);
        final ArrayList<String> storages = new ArrayList<>(0);
        final ArrayList<String> calls = new ArrayList<>(0);

        Footprint(boolean functionLine) {
            this.functionLine = functionLine;
        }
    }

    /** Null when tok[i..] is a command-state command; otherwise the reason (its root). */
    private static String command(List<String> t, int i, Footprint f) {
        if (i >= t.size()) return "empty";
        String root = t.get(i);
        return switch (root) {
            case "scoreboard" -> scoreboard(t, i + 1, f.holders);
            case "data" -> data(t, i + 1, f);
            case "execute" -> execute(t, i + 1, f);
            case "random" -> random(t, i + 1);
            case "time" -> (t.size() == i + 3 && t.get(i + 1).equals("query") && t.get(i + 2).equals("gametime"))
                    ? null : "time";
            case "function" -> function(t, i + 1, f);
            case "return" -> returnCommand(t, i + 1, f);
            default -> root;
        };
    }

    private static String function(List<String> t, int i, Footprint f) {
        if (!f.functionLine) return "function";
        if (i >= t.size()) return "function-shape";
        String id = t.get(i);
        // A tag resolves its members at run time; arguments make it a macro call.
        if (id.startsWith("#")) return "function-tag";
        if (t.size() != i + 1) return "function-macro";
        f.calls.add(id);
        return null;
    }

    private static String returnCommand(List<String> t, int i, Footprint f) {
        if (!f.functionLine) return "return";
        if (i >= t.size()) return "return-shape";
        String a = t.get(i);
        if (a.equals("run")) return command(t, i + 1, f);
        if (t.size() != i + 1) return "return-shape";
        return a.equals("fail") || isInt(a) ? null : "return-shape";
    }

    private static String scoreboard(List<String> t, int i, List<String> holders) {
        if (i + 1 >= t.size() || !t.get(i).equals("players")) return "scoreboard-objectives";
        String sub = t.get(i + 1);
        int n = t.size() - (i + 2);
        switch (sub) {
            case "add", "remove", "set" -> {
                if (n != 3 || !isName(t.get(i + 3)) || !isInt(t.get(i + 4))) return "scoreboard-shape";
                holders.add(t.get(i + 2));
                return null;
            }
            case "get" -> {
                if (n != 2 || !isName(t.get(i + 3))) return "scoreboard-shape";
                holders.add(t.get(i + 2));
                return null;
            }
            case "reset" -> {
                if (n < 1 || n > 2 || (n == 2 && !isName(t.get(i + 3)))) return "scoreboard-shape";
                holders.add(t.get(i + 2));
                return null;
            }
            case "operation" -> {
                if (n != 5 || !isName(t.get(i + 3)) || !isName(t.get(i + 6))) return "scoreboard-shape";
                holders.add(t.get(i + 2));
                holders.add(t.get(i + 5));
                return null;
            }
            default -> {
                // list (reads every holder), enable (trigger lock of a player), display
                return "scoreboard-" + sub;
            }
        }
    }

    private static String data(List<String> t, int i, Footprint f) {
        // data <get|merge|modify|remove> storage <id> ...
        if (i + 2 >= t.size()) return "data-shape";
        String sub = t.get(i);
        if (!t.get(i + 1).equals("storage")) return "data-" + t.get(i + 1);
        String id = t.get(i + 2);
        int path = i + 3;
        switch (sub) {
            case "get", "remove", "merge" -> {
                f.storages.add(id);
                return null;
            }
            case "modify" -> {
                // modify storage <id> <path> <op> [index] <value|from|string> ...
                if (path + 1 >= t.size()) return "data-shape";
                String op = t.get(path + 1);
                int k = path + 2;
                if (op.equals("insert")) {
                    k++;
                } else if (!(op.equals("set") || op.equals("append") || op.equals("prepend")
                        || op.equals("merge"))) {
                    return "data-shape";
                }
                if (k >= t.size()) return "data-shape";
                f.storages.add(id);
                return switch (t.get(k)) {
                    case "value" -> null;
                    case "from", "string" -> dataSource(t, k + 1, f);
                    default -> "data-" + t.get(k);
                };
            }
            default -> {
                return "data-shape";
            }
        }
    }

    private static String dataSource(List<String> t, int i, Footprint f) {
        if (i >= t.size()) return "data-shape";
        switch (t.get(i)) {
            case "storage" -> {
                if (i + 1 >= t.size()) return "data-shape";
                f.storages.add(t.get(i + 1));
                return null;
            }
            case "block" -> {
                if (i + 3 >= t.size()) return "data-shape";
                f.blocks.add(t.get(i + 1));
                f.blocks.add(t.get(i + 2));
                f.blocks.add(t.get(i + 3));
                return null;
            }
            default -> {
                return "data-from-" + t.get(i);
            }
        }
    }

    private static String execute(List<String> t, int i, Footprint f) {
        while (i < t.size()) {
            String sub = t.get(i);
            switch (sub) {
                case "run" -> {
                    return command(t, i + 1, f);
                }
                case "if", "unless" -> {
                    if (i + 1 >= t.size()) return "execute-shape";
                    String what = t.get(i + 1);
                    switch (what) {
                        case "score" -> {
                            // if score <h> <obj> matches <range>
                            // if score <h> <obj> <op> <h2> <obj2>
                            if (i + 5 >= t.size()) return "execute-shape";
                            f.holders.add(t.get(i + 2));
                            if (t.get(i + 4).equals("matches")) {
                                i += 6;
                            } else {
                                if (i + 6 >= t.size()) return "execute-shape";
                                f.holders.add(t.get(i + 5));
                                i += 7;
                            }
                        }
                        case "data" -> {
                            // if data storage <id> <path> | if data block <x> <y> <z> <path>
                            if (i + 4 >= t.size()) return "execute-shape";
                            String kind = t.get(i + 2);
                            if (kind.equals("storage")) {
                                f.storages.add(t.get(i + 3));
                                i += 5;
                            } else if (kind.equals("block")) {
                                if (i + 6 >= t.size()) return "execute-shape";
                                f.blocks.add(t.get(i + 3));
                                f.blocks.add(t.get(i + 4));
                                f.blocks.add(t.get(i + 5));
                                i += 7;
                            } else {
                                return "execute-if-data-" + kind;
                            }
                        }
                        case "block" -> {
                            // if block <x> <y> <z> <predicate>
                            if (i + 5 >= t.size()) return "execute-shape";
                            f.blocks.add(t.get(i + 2));
                            f.blocks.add(t.get(i + 3));
                            f.blocks.add(t.get(i + 4));
                            i += 6;
                        }
                        default -> {
                            return "execute-if-" + what;
                        }
                    }
                }
                case "store" -> {
                    // store <result|success> score <h> <obj>
                    // store <result|success> storage <id> <path> <type> <scale>
                    if (i + 2 >= t.size()) return "execute-shape";
                    String kind = t.get(i + 2);
                    if (kind.equals("score")) {
                        if (i + 4 >= t.size()) return "execute-shape";
                        f.holders.add(t.get(i + 3));
                        i += 5;
                    } else if (kind.equals("storage")) {
                        if (i + 6 >= t.size()) return "execute-shape";
                        f.storages.add(t.get(i + 3));
                        i += 7;
                    } else {
                        return "execute-store-" + kind;
                    }
                }
                default -> {
                    // as/at/positioned/in/... change the source or reach entities
                    return "execute-" + sub;
                }
            }
        }
        // conditions only: the result is the whole effect
        return null;
    }

    private static String random(List<String> t, int i) {
        // random <value|roll> <range> <sequence>. Without a sequence it draws the level random,
        // which is per thread (C02): keep the routed path so the draw stays on Main.
        if (i + 1 >= t.size()) return "random-shape";
        String sub = t.get(i);
        if (!(sub.equals("value") || sub.equals("roll"))) return "random-" + sub;
        if (t.size() != i + 3) return "random-no-sequence";
        // A roll announces to every player; keep it on Main.
        if (sub.equals("roll")) return "random-roll";
        return null;
    }

    private static boolean isInt(String s) {
        try {
            Integer.parseInt(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isName(String s) {
        return !s.isEmpty() && s.charAt(0) != '@' && !s.equals("*");
    }

    /** Whitespace split that keeps quoted strings and bracketed NBT/JSON in one token; null on imbalance. */
    static List<String> tokens(String s) {
        ArrayList<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                cur.append(ch);
                if (ch == '\\' && i + 1 < s.length()) {
                    cur.append(s.charAt(++i));
                } else if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '"' || ch == '\'') {
                quote = ch;
                cur.append(ch);
            } else if (ch == '{' || ch == '[') {
                depth++;
                cur.append(ch);
            } else if (ch == '}' || ch == ']') {
                depth--;
                if (depth < 0) return null;
                cur.append(ch);
            } else if (Character.isWhitespace(ch) && depth == 0) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(ch);
            }
        }
        if (quote != 0 || depth != 0) return null;
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    public static String diagnostics() {
        if (!ENABLED) return " d12=false" + IslandCommands.leaseDiagnostics();
        StringBuilder b = new StringBuilder(" d12=true d12main=").append(MAIN_ENABLED);
        b.append(" d12IslandInline=").append(ISLAND_INLINE.sum())
                .append(" d12MainInline=").append(MAIN_INLINE.sum())
                .append(" d12NotState=").append(NOT_STATE.sum())
                .append(" d12HolderRouted=").append(HOLDER_ROUTED.sum())
                .append(" d12WriteContended=").append(WRITE_CONTENDED.sum())
                .append(" d12WriteWaitUs=").append(WRITE_WAIT_NANOS.sum() / 1_000)
                .append(" d12WriteTimeouts=").append(WRITE_TIMEOUTS.sum())
                .append(" d12ReadContended=").append(READ_CONTENDED.sum())
                .append(" d12ReadWaitUs=").append(READ_WAIT_NANOS.sum() / 1_000)
                .append(" d12ReadWaitMaxUs=").append(READ_WAIT_MAX_NANOS.get() / 1_000)
                .append(" d12WriteWaitMaxUs=").append(WRITE_WAIT_MAX_NANOS.get() / 1_000)
                .append(" d12RunHold=").append(RUN_HOLD)
                .append(" d12Runs=").append(RUNS.sum())
                .append(" d12RunReused=").append(RUN_REUSED.sum())
                .append(" d12RunHoldUs=").append(RUN_HOLD_NANOS.sum() / 1_000)
                .append(" d12RunHoldMaxUs=").append(RUN_HOLD_MAX_NANOS.get() / 1_000)
                .append(" d12RunSplits=").append(RUN_SPLITS.sum())
                .append(" d12RunYields=").append(RUN_YIELDS.sum())
                .append(" d12PassHolds=").append(PASS_HOLDS.sum())
                .append(" d12PassHoldMaxUs=").append(PASS_HOLD_MAX_NANOS.get() / 1_000)
                .append(" d12functions=").append(FUNCTIONS_ENABLED)
                .append(" d12FunctionInline=").append(FUNCTION_INLINE.sum())
                .append(" d12FunctionNotState=").append(FUNCTION_NOT_STATE.sum())
                .append(" d12WindowHoldUs=").append(WINDOW_HOLD_NANOS.sum() / 1_000)
                .append(" d12WindowHoldMaxUs=").append(WINDOW_HOLD_MAX_NANOS.get() / 1_000)
                .append(" d12StorageRouted=").append(STORAGE_ROUTED.sum())
                .append(" d12StorageMaxTags=").append(STORAGE_MAX_TAGS)
                .append(" d12WindowClaims=").append(CLAIMS.sum())
                .append(" d12WindowClaimContended=").append(CLAIM_CONTENDED.sum())
                .append(" d12WindowClaimWaitUs=").append(CLAIM_WAIT_NANOS_TOTAL.sum() / 1_000)
                .append(" d12WindowClaimTimeouts=").append(CLAIM_TIMEOUTS.sum())
                .append(" d12WindowClaimPlayerParked=").append(CLAIM_PLAYER_PARKED.sum())
                .append(" d12WindowLandings=").append(WINDOW_LANDINGS.sum());
        b.append(CommandLevelOrder.diagnostics());
        b.append(IslandCommands.leaseDiagnostics());
        if (!ROUTED_REASONS.isEmpty()) {
            b.append(" d12Reasons=");
            ROUTED_REASONS.forEach((k, v) -> b.append(k).append(':').append(v.sum()).append(','));
        }
        return b.toString();
    }
}
