package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBuffer;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CollectionTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Runs commands whose whole footprint is command state (fake-player scores, command storage,
 * custom random sequences, and local island blocks) without the all-island fence.
 * A fair RW lock separates inline writers (command blocks on their coupling island, or Main
 * functions via {@link #runMainWindow}) from concurrent readers (owner-local function bodies,
 * player criteria writes, joining-player scoreboard sync). Everything else runs under the full
 * fence. Writers wait up to {@link #ISLAND_WAIT_NANOS}/{@link #MAIN_WAIT_NANOS} before falling
 * back to routing/fencing; cross-level order uses {@link CommandLevelOrder}.
 */
public final class CommandState {
    public static final boolean ENABLED = CouplingGroups.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.d12.inline", "true"));

    /** Run pure command-state datapack functions (and their {@code /schedule}) in the Main window. */
    public static final boolean FUNCTIONS_ENABLED = ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.d12.functions", "true"));

    static final long ISLAND_WAIT_NANOS = 2_000_000L;
    static final long MAIN_WAIT_NANOS = 20_000_000L;
    /** Main window budget to claim all command-state islands. */
    static final long CLAIM_WAIT_NANOS = 20_000_000L;
    /** Islands with an inline command within this window are claimed by {@link #runMainWindow}. */
    static final long RECENT_INLINE_NANOS = 1_000_000_000L;
    /**
     * Max tag weight per inline storage copy ({@code CommandStorageCommandStateMixin}); larger
     * compounds fall back to route/fence. Negative disables the bound.
     */
    static final int STORAGE_MAX_TAGS = 4096;

    /**
     * Keep the write lock across one command-block tick ({@link #islandRun}, head plus chain) so
     * chains stay atomic against other command-state writers; released before parking for Main.
     * Switch: {@code -Dfabrolia.d12.runHold=false}.
     */
    static volatile boolean RUN_HOLD = Boolean.parseBoolean(System.getProperty("fabrolia.d12.runHold", "true"));
    /** Reader fail-stop bound (vanilla watchdog tick limit) in case a writer hangs. */
    static final long READ_FAIL_NANOS = 60_000_000_000L;
    /** Main lock wait slice so Main keeps servicing chunk executors. */
    static final long MAIN_SLICE_NANOS = 250_000L;

    private CommandState() {}

    private static final ReentrantReadWriteLock LOCK = new ReentrantReadWriteLock(true);

    static final LongAdder ISLAND_INLINE = new LongAdder();
    static final LongAdder NOT_STATE = new LongAdder();
    static final LongAdder HOLDER_ROUTED = new LongAdder();
    static final LongAdder WRITE_CONTENDED = new LongAdder();
    static final LongAdder WRITE_WAIT_NANOS = new LongAdder();
    static final LongAdder WRITE_TIMEOUTS = new LongAdder();
    static final LongAdder READ_CONTENDED = new LongAdder();
    static final LongAdder READ_WAIT_NANOS = new LongAdder();
    static final LongAdder FUNCTION_INLINE = new LongAdder();
    static final LongAdder STORAGE_ROUTED = new LongAdder();
    /** Functions/commands routed because an island left preceding Main work (e.g. advancement rewards). */
    static final LongAdder HANDED_OVER_ROUTED = new LongAdder();
    static final LongAdder CLAIMS = new LongAdder();
    static final LongAdder CLAIM_CONTENDED = new LongAdder();
    static final LongAdder CLAIM_WAIT_NANOS_TOTAL = new LongAdder();
    static final LongAdder CLAIM_TIMEOUTS = new LongAdder();
    static final LongAdder CLAIM_PLAYER_PARKED = new LongAdder();
    static final LongAdder WINDOW_LANDINGS = new LongAdder();
    static final LongAdder FUNCTION_NOT_STATE = new LongAdder();
    static final LongAdder WINDOW_HOLD_NANOS = new LongAdder();
    static final AtomicLong WINDOW_HOLD_MAX_NANOS = new AtomicLong();
    static final LongAdder RUNS = new LongAdder();
    static final LongAdder RUN_REUSED = new LongAdder();
    static final LongAdder RUN_HOLD_NANOS = new LongAdder();
    static final AtomicLong RUN_HOLD_MAX_NANOS = new AtomicLong();
    static final LongAdder RUN_SPLITS = new LongAdder();
    static final AtomicLong READ_WAIT_MAX_NANOS = new AtomicLong();
    static final AtomicLong WRITE_WAIT_MAX_NANOS = new AtomicLong();
    static final LongAdder PASS_HOLDS = new LongAdder();
    static final AtomicLong PASS_HOLD_MAX_NANOS = new AtomicLong();
    static final ConcurrentHashMap<String, LongAdder> ROUTED_REASONS = new ConcurrentHashMap<>();
    /** Cap on distinct reason keys since a reason can include a command token. */
    static final int MAX_ROUTED_REASONS = 256;

    /** Parsed command-state check; {@code calls} is populated only by {@link #parseLine}. */
    record Plan(boolean ok, String[] holders, String[] blockCoords, String[] storages, String[] calls,
                String reason) {
        static Plan reject(String reason) {
            return new Plan(false, new String[0], new String[0], new String[0], new String[0], reason);
        }
    }

    private static final ConcurrentHashMap<String, Plan> PLANS = new ConcurrentHashMap<>();

    /**
     * Worker: runs a command block inline when its footprint is command state only and the write
     * lock is acquired in time; returns null to fall back to the routed path.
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
        // Only the level's coupling command island runs inline; uncoupled blocks/minecarts route.
        IslandRegistry.PIsland island = d.owner;
        if (island == null || !CouplingGroups.holdsAllCommandCells(island)) {
            reject("not-coupled");
            return null;
        }
        long l = d.unitGameTime;
        if (AdvancementBuffer.hasPreceding(from -> from.precedes(l, island))) {
            // A preceding tick's reward function can write the same score; Main applies it before routing.
            HANDED_OVER_ROUTED.increment();
            reject("handed-over");
            return null;
        }
        RegionWorkerThread w = (RegionWorkerThread) Thread.currentThread();
        boolean inRun = w.commandStateRunDepth > 0;
        boolean reused = w.commandStateRunHeld;
        if (!reused) {
            CommandLevelOrder.beforeInline(island, l);
            if (!lockWrite(ISLAND_WAIT_NANOS)) return null;
        }
        boolean entered = false;
        try {
            // Checked before setting commandStateInline so the size walk reads live compounds without copying.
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

    /** Runs one island command-block tick (head + chain) keeping the write lock across inline commands. */
    public static void islandRun(Runnable body) {
        islandRun(body, null, null, null);
    }

    /** {@link #islandRun(Runnable)} for {@code pos}; null arguments treat the run as player-observing. */
    public static void islandRun(Runnable body, ServerLevel level, BlockPos pos, BlockState state) {
        if (!ENABLED || !(Thread.currentThread() instanceof RegionWorkerThread w)) {
            body.run();
            return;
        }
        if (w.commandStateRunDepth++ == 0 && PlayerTickOrder.ENABLED) {
            // Mark observer before any observing command routes so players of this tick already wait for it.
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

    /** Release a run's write hold before parking for Main so readers on other islands don't stall Main's fence. */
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

    static void notePassHold(long nanos) {
        PASS_HOLDS.increment();
        PASS_HOLD_MAX_NANOS.accumulateAndGet(nanos, Math::max);
    }

    /**
     * Physical Main, outside any fence: runs a command-state function in the Main window, or returns false to fence.
     */
    public static boolean tryMainFunction(CommandStateFunctions.Verdict verdict, Runnable body) {
        if (!FUNCTIONS_ENABLED) return false;
        if (verdict == null || !verdict.ok()) {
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
     * Main window: land on a common island boundary, claim all command-state writer islands, take
     * the write lock, check storage bounds and deferred rewards, then run {@code body}. On failure
     * before entry, releases taken resources (any landing stays in force for the fallback fence).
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
            if (AdvancementBuffer.hasDeferred()) {
                HANDED_OVER_ROUTED.increment();
                reject(kind + "handed-over");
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
                if (island.retired || island.hasRoutedWaiter() || ModMobTurn.waiting(island)) {
                    CLAIM_TIMEOUTS.increment();
                    return false;
                }
                if (island.playerOrderPark() != null) {
                    // Parked for player order; the fence path drains routed bodies and finds it parked.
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

    /** Main window: allow nested dispatch only for pure command-state commands (no fence while write-locked). */
    public static boolean nestedAllowed(String command) {
        if (command == null) return false;
        Plan plan = plan(command);
        if (!plan.ok() || plan.blockCoords().length != 0) return false;
        for (String h : plan.holders()) {
            if (!holderOwnable(h)) return false;
        }
        return true;
    }

    /** Fail-stop if Main attempts a fence or blocking claim while holding the write lock. */
    public static void forbidInMainWindow(String what) {
        if (ENABLED && MAIN_WINDOW.get() != null) {
            IslandCommands.publishAndPropagate(new IllegalStateException(
                    what + " inside a command-state window (write side held)"));
        }
    }

    public static boolean inlineWriterOnThisThread() {
        if (!ENABLED) return false;
        Thread t = Thread.currentThread();
        if (t instanceof RegionWorkerThread w) return w.commandStateInline;
        return MAIN_WINDOW.get() != null;
    }

    static boolean writeHeldByCurrentThread() {
        return LOCK.isWriteLockedByCurrentThread();
    }

    static boolean lockQueued() {
        return LOCK.hasQueuedThreads();
    }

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
        ReentrantReadWriteLock.WriteLock wl = LOCK.writeLock();
        if (wl.tryLock()) return true;
        // Read lock cannot upgrade; fall back to the routed/fenced path.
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
                // Main slices its wait to keep servicing chunk executors (IslandCommands lock order).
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
     * Writer, write-locked before setting {@code commandStateInline}: checks {@code storageLines}
     * times each named compound's weight against {@link #STORAGE_MAX_TAGS}.
     * Performance-only limit: counts storage lines rather than per-line {@code get} calls.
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

    /** Copy weight (1 per tag + 1 per 32 primitive-array elements), stopping once &gt; {@code limit}. */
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

    static void reject(String reason) {
        NOT_STATE.increment();
        LongAdder count = ROUTED_REASONS.get(reason);
        if (count == null) {
            String counted = ROUTED_REASONS.size() < MAX_ROUTED_REASONS ? reason : "other";
            count = ROUTED_REASONS.computeIfAbsent(counted, k -> new LongAdder());
        }
        count.increment();
    }

    static boolean readByCurrentThread() {
        return LOCK.getReadHoldCount() > 0;
    }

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
            // tryLock(0) honours fairness and does not barge past a queued writer.
            if (rl.tryLock(0L, TimeUnit.NANOSECONDS)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        READ_CONTENDED.increment();
        long t0 = System.nanoTime();
        // Fail-stop after READ_FAIL_NANOS on a stuck writer; Main slices waits to pump chunk services.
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
            // Interrupted reader still requires the lock for its body.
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

    /** Excludes holders other threads can write outside the fence: selectors, wildcards, UUIDs, online players. */
    static boolean holderOwnable(String h) {
        if (h.isEmpty() || h.charAt(0) == '@' || h.equals("*")) return false;
        if (looksLikeUuid(h)) return false;
        return !FunctionPlayerSnapshot.isOnlinePlayerName(h);
    }

    /**
     * Matches vanilla {@code ScoreHolderArgument} ({@link UUID#fromString}, incl. signed groups) with a fast pre-check.
     */
    static boolean looksLikeUuid(String h) {
        if (h.length() > 36) return false;
        int dashes = 0;
        for (int i = 0; i < h.length(); i++) {
            if (h.charAt(i) == '-') dashes++;
        }
        if (dashes != 4) return false;
        try {
            UUID.fromString(h);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static Plan plan(String command) {
        Plan p = PLANS.get(command);
        if (p != null) return p;
        p = parse(command);
        if (PLANS.size() > 4096) PLANS.clear();
        PLANS.put(command, p);
        return p;
    }

    /** Single command: no {@code function} or {@code return}. */
    static Plan parse(String command) {
        return parse(command, false);
    }

    /** Function line: also allows plain {@code function <id>} (no tags/macros) and {@code return}. */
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
        StringBuilder b = new StringBuilder(" d12=true");
        b.append(" d12IslandInline=").append(ISLAND_INLINE.sum())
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
                .append(" d12PassHolds=").append(PASS_HOLDS.sum())
                .append(" d12PassHoldMaxUs=").append(PASS_HOLD_MAX_NANOS.get() / 1_000)
                .append(" d12functions=").append(FUNCTIONS_ENABLED)
                .append(" d12FunctionInline=").append(FUNCTION_INLINE.sum())
                .append(" d12FunctionNotState=").append(FUNCTION_NOT_STATE.sum())
                .append(" d12WindowHoldUs=").append(WINDOW_HOLD_NANOS.sum() / 1_000)
                .append(" d12WindowHoldMaxUs=").append(WINDOW_HOLD_MAX_NANOS.get() / 1_000)
                .append(" d12StorageRouted=").append(STORAGE_ROUTED.sum())
                .append(" d12HandedOverRouted=").append(HANDED_OVER_ROUTED.sum())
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
