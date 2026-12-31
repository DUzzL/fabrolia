package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.axalotl.fabrolia.common.compat.SharedTurn;
import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBuffer;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BaseCommandBlock;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Island command execution with exactly-once vanilla semantics:
 * island-local commands/functions run inline on the island thread; everything else routes to the
 * server thread under the routed batch's global fence (or a lent single-island claim) while the
 * source coordinator parks until the vanilla result is known. Also provides Main-context global
 * and single-island fences.
 */
public final class IslandCommands {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-A8");

    static {
        SyncItemPickup.borrowGuardsWhen(FabroliaLocks::mainRunsForIsland);
    }

    private IslandCommands() {}

    private static final AtomicLong NEXT_INVOCATION_ID = new AtomicLong(1);

    /** Coordination mode for a mod call ({@link #routeModCall}). */
    enum ModCall {
        /** Complete in itself. */
        ALONE,
        EXACT,
        /** Cross-island look: Main holds a lease until the follow-up change. */
        LOOK,
        /** Follow-up change: runs only while Main still holds the lease from {@link #LOOK}. */
        SEEN
    }

    /** One logical routed invocation; admits at most one execution. */
    public static final class Invocation {
        public final long id = NEXT_INVOCATION_ID.getAndIncrement();
        public final String sourceKind;         // "command_block" | "function" | "island_task"
        public final long sourceIslandId;       // -1 = global context
        public final String command;
        public volatile byte state;
        public volatile int result;
        public volatile Throwable failure;
        /** Main only: nanoTime of this body's first player-order deferral (0 = never deferred). */
        long deferSince;
        /** 0 unknown, 1 can observe a player, 2 cannot. */
        volatile byte observesPlayers;
        /** 0 unknown, 1 can move or kill a player, 2 cannot. */
        volatile byte movesPlayers;
        /** Immutable after queue: ridden-tree body eligible for a lent single-island claim. */
        volatile boolean riddenLend;
        /** Immutable after queue: plain {@code tellraw @a} body eligible for a lent single-island claim. */
        volatile boolean broadcastLend;
        /** Main, before lending: true while the block still holds the routed command text. */
        volatile BooleanSupplier lendGuard;
        /**
         * Lend handshake state ({@link #LEND_OPEN}, {@link #LEND_LENT}, {@link #LEND_RETURNED}, {@link #LEND_CLOSED}).
         */
        final AtomicInteger lend = new AtomicInteger();
        /** Immutable after queue: parked coordinator may take back on a {@link LockCircle}. */
        boolean returnable;
        /** Immutable after queue: non-null only for mod calls. */
        ModCall modCall;
        /** Immutable after queue: request a fence lease ({@link #leaseCandidate}). */
        boolean wantsLease;
        /** Only a synchronous waiter lends its collected ticks, through either the queue or an open lease. */
        IslandScheduledTicks.SliceExecution<?> scheduledSlice;
        /** Coordinator moved on without this body; Main only completes the receipt. */
        private boolean takenBack;

        Invocation(String sourceKind, long islandId, String command) {
            this.sourceKind = sourceKind;
            this.sourceIslandId = islandId;
            this.command = command;
        }

        /** Main, entering the body: false if the coordinator already took it back. */
        private synchronized boolean enter() {
            state = 1;
            return !takenBack;
        }

        /** Parked coordinator: false once Main entered the body. */
        private synchronized boolean takeBack() {
            if (state != 0) return false;
            takenBack = true;
            return true;
        }
    }

    public static final LongAdder LOCAL_INLINE = new LongAdder();
    public static final LongAdder ROUTED_GLOBAL = new LongAdder();
    public static final LongAdder MAIN_FENCED = new LongAdder();
    public static final LongAdder FUNCTION_FENCED = new LongAdder();
    /** One fence taken around a TimerQueue tick with >=2 due function callbacks. */
    public static final LongAdder SCHEDULED_WINDOWS = new LongAdder();
    static final LongAdder ROUTE_WAIT_NANOS = new LongAdder();
    static final LongAdder QUIESCE_NANOS = new LongAdder();
    static final LongAdder BATCH_EXECUTED = new LongAdder();
    public static final LongAdder LOCAL_FN_INLINE = new LongAdder();
    public static final LongAdder TICK_FN_ISLAND_DISPATCH = new LongAdder();
    static final LongAdder MOD_CALLS_TAKEN_BACK = new LongAdder();
    /** Exactly-once invariant counter: must stay zero. */
    static final LongAdder DUPLICATE_EXEC_ATTEMPTS = new LongAdder();

    public static String stats() {
        return "cmd inline=" + LOCAL_INLINE.sum()
                + " fnInline=" + LOCAL_FN_INLINE.sum()
                + " entityInline=" + EntityCommandProof.INLINE.sum()
                + " entitySelRouted=" + EntityCommandProof.SELECTION_ROUTED.sum()
                + " bcastLent=" + BROADCAST_LENT.sum()
                + " tickFnIsland=" + TICK_FN_ISLAND_DISPATCH.sum()
                + " routed=" + ROUTED_GLOBAL.sum()
                + " mainFenced=" + MAIN_FENCED.sum()
                + " rpcFenced=" + ManagementRpcFence.FENCED.sum()
                + " fnFenced=" + FUNCTION_FENCED.sum()
                + " schedWindows=" + SCHEDULED_WINDOWS.sum()
                + " waitMs=" + ROUTE_WAIT_NANOS.sum() / 1_000_000
                + " quiesceMs=" + QUIESCE_NANOS.sum() / 1_000_000
                + " modCalls=" + IslandMainCall.PARKED.sum()
                + " modCallsLater=" + IslandMainCall.LATER.sum()
                + " modCallsTakenBack=" + MOD_CALLS_TAKEN_BACK.sum()
                + " modLooks=" + IslandMainCall.LOOKS.sum()
                + " modLooksAlone=" + IslandMainCall.LOOKS_ALONE.sum()
                + " dupExec=" + DUPLICATE_EXEC_ATTEMPTS.sum();
    }

    /** Roots whose world footprint is fully bounded by their coordinate arguments. */
    private static boolean isLocalRoot(String root) {
        return switch (root) {
            // clone's destination box is not bounded by its three coordinate triples alone.
            case "setblock", "fill", "summon", "data" -> true;
            default -> false;
        };
    }

    /**
     * True when {@code cmd} is proven island-local for {@code d}: allowlisted root, no selectors,
     * and every coordinate argument resolves into a cell owned by {@code d}. Any doubt routes.
     */
    static boolean isIslandLocal(String cmd, BlockPos src, RegionizedServer rs, EpochDomain d) {
        if (cmd.indexOf('@') >= 0) {
            return false;
        }
        String s = cmd.startsWith("/") ? cmd.substring(1) : cmd;
        String[] tok = s.trim().split("\\s+");
        if (tok.length == 0 || !isLocalRoot(tok[0])) {
            return false;
        }
        try {
            switch (tok[0]) {
                case "setblock":
                    return tok.length >= 4 && tripleLocal(tok, 1, src, rs, d);
                case "fill":
                    return tok.length >= 7 && fillBoxLocal(tok, src, rs, d);
                case "summon":
                    if (tok.length <= 2) return true;
                    return tok.length >= 5 && tripleLocal(tok, 2, src, rs, d);
                case "data":
                    if (tok.length >= 6 && "block".equals(tok[2]) && dataReadsOnlyTarget(tok)) {
                        return tripleLocal(tok, 3, src, rs, d);
                    }
                    return false;
                default:
                    return false;
            }
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** True when a {@code data ... block x y z} tail contains no external source keyword. */
    static boolean dataReadsOnlyTarget(String[] tok) {
        for (int i = 6; i < tok.length; i++) {
            switch (tok[i]) {
                case "from", "string", "compute" -> {
                    return false;
                }
                default -> { }
            }
        }
        return true;
    }

    /** Validates a load-time function locality analysis against {@code d} at {@code src}. */
    static boolean fnInlineEligible(FunctionAnalyzer.Analysis a, BlockPos src,
                                    RegionizedServer rs, EpochDomain d) {
        switch (a.kind()) {
            case PURE_LOCAL_REL -> {
                int r = a.maxRelRadius();
                return boxOwnedBy(rs, d, src.getX() - r, src.getZ() - r,
                        src.getX() + r, src.getZ() + r);
            }
            case PURE_LOCAL_ABS -> {
                return boxOwnedBy(rs, d, a.minX(), a.minZ(), a.maxX(), a.maxZ());
            }
            default -> {
                return false;
            }
        }
    }

    static boolean boxOwnedBy(RegionizedServer rs, EpochDomain d,
                              int minX, int minZ, int maxX, int maxZ) {
        ThreadedRegionizer reg = rs.regionizer();
        int shift = reg.grid.shift + 4; // blocks per region cell
        for (int cx = minX >> shift; cx <= maxX >> shift; cx++) {
            for (int cz = minZ >> shift; cz <= maxZ >> shift; cz++) {
                Region r = reg.peekByGridKey(
                        reg.grid.keyFor((cx << shift) >> 4, (cz << shift) >> 4));
                if (r == null || r.domain != d) return false;
            }
        }
        return true;
    }

    /** "function ns:path" (no macro args or tags) -> id token, else null. */
    private static String localFunctionId(String cmd) {
        String t = cmd.startsWith("/") ? cmd.substring(1) : cmd;
        String[] tok = t.trim().split("\\s+");
        if (tok.length != 2 || !"function".equals(tok[0])) return null;
        return tok[1].indexOf('#') < 0 ? tok[1] : null;
    }

    static boolean tripleLocal(String[] tok, int i, BlockPos src,
                                       RegionizedServer rs, EpochDomain d) {
        double x = coord(tok[i], src.getX());
        double y = coord(tok[i + 1], src.getY());
        double z = coord(tok[i + 2], src.getZ());
        if (Double.isNaN(x) || Double.isNaN(y) || Double.isNaN(z)) {
            return false;
        }
        ThreadedRegionizer reg = rs.regionizer();
        Region r = reg.peekByGridKey(reg.grid.keyFor(((int) Math.floor(x)) >> 4, ((int) Math.floor(z)) >> 4));
        return r != null && r.domain == d;
    }

    private static boolean fillBoxLocal(String[] tok, BlockPos src,
                                        RegionizedServer rs, EpochDomain d) {
        double x1 = coord(tok[1], src.getX());
        double y1 = coord(tok[2], src.getY());
        double z1 = coord(tok[3], src.getZ());
        double x2 = coord(tok[4], src.getX());
        double y2 = coord(tok[5], src.getY());
        double z2 = coord(tok[6], src.getZ());
        if (!Double.isFinite(x1) || !Double.isFinite(y1) || !Double.isFinite(z1)
                || !Double.isFinite(x2) || !Double.isFinite(y2) || !Double.isFinite(z2)) {
            return false;
        }
        return boxOwnedBy(rs, d,
                (int) Math.floor(Math.min(x1, x2)), (int) Math.floor(Math.min(z1, z2)),
                (int) Math.floor(Math.max(x1, x2)), (int) Math.floor(Math.max(z1, z2)));
    }

    /** Resolves plain absolutes and ~relatives; '^' local coords return NaN so they route. */
    private static double coord(String t, double base) {
        if (t.isEmpty()) return Double.NaN;
        if (t.charAt(0) == '^') return Double.NaN;
        if (t.charAt(0) == '~') {
            if (t.length() == 1) return base;
            try { return base + Double.parseDouble(t.substring(1)); }
            catch (NumberFormatException e) { return Double.NaN; }
        }
        try { return Double.parseDouble(t); }
        catch (NumberFormatException e) { return Double.NaN; }
    }

    /**
     * Runs a command block from its island coordinator: inline when proven local/state/entity/function
     * safe, otherwise routed to Main while this coordinator parks for the vanilla boolean result.
     */
    public static boolean routeCommandBlock(BaseCommandBlock block, ServerLevel level, BooleanSupplier original) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) {
            return RegionScheduler.callSuccessBooleanIfHealthy(original);
        }
        RegionizedServer rs = RegionScheduler.publishedForLevel(level);
        if (rs == null || !requiresMainFence(rs)) {
            return RegionScheduler.callSuccessBooleanIfHealthy(original);
        }
        IslandRegistry.PIsland owner = exclusiveCoordinatorIsland(level);
        if (owner == null) {
            throw new IllegalStateException("Command block requires its exclusive island coordinator; "
                    + "submit the entire command-capable callback with RegionScheduler.enqueueGlobal "
                    + "before it starts, not from a running region helper");
        }
        var sourceStack = block.createCommandSourceStack(level, CommandSource.NULL);
        BlockPos sourcePos = BlockPos.containing(sourceStack.getPosition());
        String command = block.getCommand();
        if (command == null || command.isEmpty()) {
            return RegionScheduler.callSuccessBooleanIfHealthy(original);
        }
        EpochDomain d = owner.domain;
        BooleanSupplier proven = () -> runProven(command, original);
        if (isIslandLocal(command, sourcePos, rs, d)) {
            return RegionScheduler.callSuccessBooleanIfHealthy(() -> {
                LOCAL_INLINE.increment();
                return proven.getAsBoolean();
            });
        }
        if (CommandState.ENABLED) {
            Boolean stateResult = CommandState.tryIslandInline(command, sourcePos, rs, d, proven);
            if (stateResult != null) return stateResult;
        }
        Boolean entityResult = EntityCommandProof.tryInline(command, sourceStack, level, rs, owner, proven);
        if (entityResult != null) return entityResult;
        String fnId = localFunctionId(command);
        if (fnId != null) {
            Identifier ident = Identifier.tryParse(fnId);
            if (ident != null) {
                // Holds FunctionAnalyzer's read lease across proof and execution so reloads cannot race.
                Boolean inlineResult = FunctionAnalyzer.withExactCurrentAnalysis(
                        sourceStack.getServer().getFunctions(), ident,
                        (exactness, analysis) -> {
                            if (exactness != FunctionAnalyzer.Exactness.EXACT
                                    || !fnInlineEligible(
                                            analysis, sourcePos, rs, d)) {
                                return null;
                            }
                            return RegionScheduler.callSuccessBooleanIfHealthy(() -> {
                                LOCAL_FN_INLINE.increment();
                                return proven.getAsBoolean();
                            });
                        });
                if (inlineResult != null) return inlineResult;
            }
        }
        // Keep the complete BaseCommandBlock.performCommand envelope on Main (enable check,
        // success callback, lastExecution, and boolean return for unconditional chains).
        Invocation inv = new Invocation("command_block", owner.id, command);
        // Plain `tellraw @a` broadcasts run under this island's lent claim (unless holding a
        // copper container window). Deliberate timing deviation: other islands keep ticking, so
        // the message can arrive between packets of another island's tick rather than between whole
        // ticks; every player still receives each message once in Main's execution order.
        if (RIDDEN_LEND && PlayerObservation.plainBroadcast(command)) {
            if (holdsContainerWindow(rs, owner)) {
                RIDDEN_LEND_WINDOW.increment();
            } else {
                inv.lendGuard = () -> command.equals(block.getCommand());
                inv.broadcastLend = true;
            }
        }
        return routeAndPark(rs, owner, inv, original, "routed command");
    }

    /** Runs a command block's envelope whose {@code command} may run on this island ({@link IslandModCommands}). */
    private static boolean runProven(String command, BooleanSupplier envelope) {
        RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
        String outer = worker.provenCommand;
        worker.provenCommand = Commands.trimOptionalPrefix(command);
        try {
            return envelope.getAsBoolean();
        } finally {
            worker.provenCommand = outer;
        }
    }

    /** Returns the island iff the current thread is its exclusive unit coordinator. */
    static IslandRegistry.PIsland exclusiveCoordinatorIsland(ServerLevel level) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)
                || worker.islandDispatchInFlight) return null;
        EpochDomain domain = worker.currentDomain;
        IslandRegistry.PIsland owner = domain == null ? null : domain.owner;
        if (owner != null && !owner.retired && owner.domainLevel() == level && owner.domain == domain
                && owner.unitClaim.get() && owner.claimHolder == worker
                && (worker.currentRegion == null
                    || IslandEntityPhaseScope.owns(worker.currentRegion))) return owner;
        return null;
    }

    /** Hands one body from an island coordinator to Main's routed batch and parks until completion. */
    static boolean routeFencedIslandBody(RegionizedServer rs, IslandRegistry.PIsland owner,
                                         String label, BooleanSupplier body) {
        if (owner == null || exclusiveCoordinatorIsland(rs.level) != owner) {
            throw new IllegalStateException(label + " requires its exclusive island coordinator");
        }
        Invocation inv = new Invocation("function", owner.id, label);
        return routeAndPark(rs, owner, inv, body, "routed function line");
    }

    /**
     * Routes a mod call ({@link IslandMainCall}) outside the player order. If another thread waits
     * on a lock held by this coordinator, the call is taken back and {@code false} is returned
     * (likewise for a {@link ModCall#SEEN} whose lease already ended).
     */
    static boolean routeModCall(RegionizedServer rs, IslandRegistry.PIsland owner, String label, Runnable body,
                                ModCall kind) {
        if (owner == null || exclusiveCoordinatorIsland(rs.level) != owner) {
            throw new IllegalStateException(label + " requires its exclusive island coordinator");
        }
        Invocation inv = new Invocation("mod_call", owner.id, label);
        inv.observesPlayers = 2;
        inv.movesPlayers = 2;
        inv.returnable = true;
        inv.modCall = kind;
        inv.wantsLease = kind == ModCall.LOOK || System.nanoTime() - owner.modCallEnd < LEASE_IDLE_NANOS;
        try {
            return routeAndPark(rs, owner, inv, () -> {
                body.run();
                return true;
            }, "routed mod call");
        } finally {
            owner.modCallEnd = System.nanoTime();
        }
    }

    /**
     * Ticks a player-carrying entity tree on Main at its ordinal position in the island's entity
     * pass, outside the player order ({@link PlayerTickOrder}). Uses an open lease, a lent island
     * claim ({@link #runLentRiddenBodies}), or the routed batch's all-island fence.
     */
    static boolean routeEntityOrdinal(RegionizedServer rs, IslandRegistry.PIsland owner,
                                      BooleanSupplier body) {
        if (owner == null || exclusiveCoordinatorIsland(rs.level) != owner) {
            throw new IllegalStateException("routed entity tick requires its exclusive island coordinator");
        }
        Invocation inv = new Invocation("entity_tick", owner.id, "ridden tree");
        inv.observesPlayers = 2;
        inv.movesPlayers = 2;
        // Container-window units hold other islands' claims; take the fence to borrow the whole window.
        boolean window = RIDDEN_LEND && holdsContainerWindow(rs, owner);
        if (window) RIDDEN_LEND_WINDOW.increment();
        inv.riddenLend = RIDDEN_LEND && !window;
        return routeAndPark(rs, owner, inv, () -> {
            noteRiddenFrame(owner);
            return body.getAsBoolean();
        }, "routed entity tick");
    }

    /** Run ridden-tree and plain broadcast bodies under their parked island's lent claim instead of a fence. */
    static final boolean RIDDEN_LEND =
            !"false".equalsIgnoreCase(System.getProperty("fabrolia.riddenLend", "true"));
    /** States of {@link Invocation#lend}. */
    static final int LEND_OPEN = 0, LEND_LENT = 1, LEND_RETURNED = 2, LEND_CLOSED = 3;
    static final LongAdder RIDDEN_LENT = new LongAdder();
    static final LongAdder BROADCAST_LENT = new LongAdder();
    static final LongAdder BROADCAST_LEND_CHANGED = new LongAdder();
    static final LongAdder RIDDEN_LEND_FENCED = new LongAdder();
    static final LongAdder RIDDEN_LEND_LEASED = new LongAdder();
    static final LongAdder RIDDEN_LEND_HELD = new LongAdder();
    static final LongAdder RIDDEN_LEND_WINDOW = new LongAdder();

    /** True if {@code source}'s running unit reserved another island for a copper container window. */
    private static boolean holdsContainerWindow(RegionizedServer rs, IslandRegistry.PIsland source) {
        var islands = rs.islandRegistry.identitySnapshot();
        for (int i = 0, n = islands.size(); i < n; i++) {
            if (islands.get(i).containerClaimSource == source) return true;
        }
        return false;
    }

    /** Coordinators that waited for Main's hand-back of a lent claim while unwinding. */
    static final LongAdder RIDDEN_LEND_UNWIND_WAITS = new LongAdder();
    static final LongAdder RIDDEN_LEND_NANOS = new LongAdder();
    static final LongAdder RIDDEN_LEASED = new LongAdder();
    static final LongAdder RIDDEN_FRAMES = new LongAdder();
    /** Main-confined: frame of the last ridden-tree body. */
    private static GlobalFenceFrame lastRiddenFrame;

    private static void noteRiddenFrame(IslandRegistry.PIsland owner) {
        GlobalFenceFrame frame = ACTIVE_FENCE;
        if (frame != null && frame != lastRiddenFrame) {
            lastRiddenFrame = frame;
            RIDDEN_FRAMES.increment();
        }
        Lease lease = LEASE;
        if (lease != null && lease.owner == owner && lease.bodyRunning) RIDDEN_LEASED.increment();
    }

    private static boolean routeAndPark(RegionizedServer rs, IslandRegistry.PIsland owner,
                                        Invocation inv, BooleanSupplier body, String lane) {
        // The body or an island Main's fence waits on may need the shared turn.
        int turn = SharedTurn.pause();
        try {
            return parkForMain(rs, owner, inv, body, lane);
        } finally {
            SharedTurn.resume(turn);
        }
    }

    private static boolean parkForMain(RegionizedServer rs, IslandRegistry.PIsland owner,
                                       Invocation inv, BooleanSupplier body, String lane) {
        CommandState.beforeIslandPark();
        ModMobTurn.request();
        PlayerTickOrder.noteRouted(owner, inv);
        inv.scheduledSlice = IslandScheduledTicks.CURRENT_SLICE.get();
        LockCircle.Watch locks = inv.returnable ? new LockCircle.Watch() : null;
        Lease lease = LEASE;
        if (lease != null && lease.owner == owner
                && !PlayerTickOrder.mustWaitForPlayers(inv, IslandClock.contextTime())) {
            Boolean leased = submitToLease(lease, owner, inv, body, lane, locks);
            if (leased != null) return leased;
        }
        if (inv.modCall == ModCall.SEEN) return false;
        RoutedResult fut = new RoutedResult();
        // Bound around Main execution so command-block once-per-tick guards and time queries use island time.
        long ownerTime = IslandClock.contextTime();
        RoutedCmd command = new RoutedCmd(inv, body, fut, null, ownerTime, IslandClock.beforeTick() != 0L,
                owner, Thread.currentThread());
        long w0;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                ROUTED.add(command);
                if (ClockTrace.ENABLED) ClockTrace.routedQueued(ownerTime, inv.sourceIslandId, inv.command);
                var sv = RegionScheduler.getServer();
                if (sv != null) {
                    RegionScheduler.runSuccessBodyIfHealthy(() -> scheduleRoutedDrain(sv, fut, true));
                }
            });
            RegionScheduler.commitSuccessIfHealthy(ROUTED_GLOBAL::increment);
            // Pumping worker tasks here could race Main on this island.
            owner.waitingOnRoutedCommand = true;
            w0 = System.nanoTime();
            while (!fut.isDone() && RegionScheduler.poolRunning()) {
                RegionScheduler.throwWorkerFailureIfAny();
                if (locks != null && locks.closed() && inv.takeBack()) {
                    ROUTED.remove(command);
                    MOD_CALLS_TAKEN_BACK.increment();
                    if (inv.modCall == ModCall.EXACT) ModMobTurn.holdsLock();
                    LOGGER.warn("[async-islands] {} {}: {}", inv.command, switch (inv.modCall) {
                        case LOOK -> "goes on without the hold";
                        case EXACT -> "gives way; these mobs tick on Main until a restart";
                        default -> "runs after this tick";
                    }, locks.circle());
                    return false;
                }
                if (!parkCommandWaiterForGlobalFence(rs, owner, fut, locks)) {
                    if (!fut.isDone()) {
                        LockSupport.parkNanos(50_000L);
                    }
                    RegionScheduler.throwWorkerFailureIfAny();
                }
            }
        } finally {
            // One CAS arbitrates between Main lending and this coordinator exiting; waits for hand-back if Main won.
            closeLend(inv.lend);
            owner.waitingOnRoutedCommand = false;
        }
        long routedWaitNanos = System.nanoTime() - w0;
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> ROUTE_WAIT_NANOS.add(routedWaitNanos));
        return exactCommandResult(fut, inv, lane);
    }

    /** Acknowledges the routed batch's global fence frame while parked so Main can borrow this unit's claim. */
    private static boolean parkCommandWaiterForGlobalFence(
            RegionizedServer rs, IslandRegistry.PIsland owner, RoutedResult fut, LockCircle.Watch locks) {
        if (!(rs.globalFenceIntentReceipt() instanceof GlobalFenceFrame frame)
                || !frame.routedBatch) return false;
        awaitRoutedFence(rs, frame, owner, fut, locks);
        return true;
    }

    /**
     * Lends this coordinator's unit claim (and any copper window claims) for {@code frame}.
     * Does not unwind until Main clears the frame, except on a successful completion into this
     * frame's lease or a confirmed {@link LockCircle} where Main itself waits on this thread.
     */
    private static void awaitRoutedFence(RegionizedServer rs, GlobalFenceFrame frame,
                                         IslandRegistry.PIsland owner, RoutedResult fut,
                                         LockCircle.Watch locks) {
        var worker = (RegionWorkerThread) Thread.currentThread();
        worker.parkedCommandFence = frame;
        try {
            while (rs.globalFenceIntentMatches(frame) && !completedInLease(frame, owner, fut)) {
                if (locks != null && locks.closed()) {
                    frame.returnRequested = true;
                    if (locks.mainWaits()) publishAndPropagate(lockedCall(locks));
                }
                LockSupport.parkNanos(50_000L);
            }
        } finally {
            worker.parkedCommandFence = null;
        }
        RegionScheduler.throwWorkerFailureIfAny();
    }

    private static IllegalStateException lockedCall(LockCircle.Watch locks) {
        return new IllegalStateException("a call of another mod that Main runs waits for a lock which the mod"
                + " holds around that call: " + locks.circle());
    }

    private static boolean completedInLease(GlobalFenceFrame frame, IslandRegistry.PIsland owner,
                                            RoutedResult fut) {
        if (fut == null || !fut.succeeded()) return false;
        Lease lease = LEASE;
        return lease != null && lease.frame == frame && lease.owner == owner;
    }

    /** Outcome of {@link #parkUnitUntil}. */
    enum UnitPark { DONE, TIMEOUT, MAIN_CLAIM }

    /**
     * Excludes GC/OS pauses longer than {@link #threshold} from a player-order park deadline up to
     * {@link #capDeadline} (which shifts only on acknowledged fence frames). Single-threaded.
     */
    static final class ParkStalls {
        static final long PARK_NANOS = 20_000L;
        final long threshold;
        long capDeadline;
        private long last;
        int stalls;
        long excludedNanos;
        long maxNanos;
        boolean capped;

        ParkStalls(long start, long wallCapNanos, long thresholdNanos) {
            this.threshold = thresholdNanos;
            this.capDeadline = start + wallCapNanos;
            this.last = start;
        }

        /** Shifts {@code due} forward by any stall exceeding {@link #threshold} since the last read. */
        long read(long now, long due) {
            long gap = now - last;
            last = now;
            if (gap <= threshold) return due;
            long excluded = gap - PARK_NANOS;
            stalls++;
            excludedNanos += excluded;
            if (excluded > maxNanos) maxNanos = excluded;
            return due + excluded;
        }

        boolean capPassed(long now) {
            if (now - capDeadline <= 0) return false;
            capped = true;
            return true;
        }

        void frame(long frameNanos, long now) {
            capDeadline += frameNanos;
            last = now;
        }
    }

    /**
     * Parks {@code owner}'s coordinator at a phase boundary until {@code done}, {@code deadline},
     * or (when {@code yieldToMainClaim}) Main requests this island's claim. Acknowledges every
     * global-fence frame via {@link RegionWorkerThread#parkedUnitFence} and stays parked until Main
     * clears that frame. When {@code frameNanos} or {@code stalls} are given, fence time and thread
     * stalls shift {@code deadline}.
     */
    static UnitPark parkUnitUntil(RegionizedServer rs, IslandRegistry.PIsland owner,
                                  BooleanSupplier done, long deadline,
                                  LongAdder frames, long[] frameNanos,
                                  boolean yieldToMainClaim, boolean[] mainClaimSeen, ParkStalls stalls) {
        long due = deadline;
        while (true) {
            RegionScheduler.throwWorkerFailureIfAny();
            if (done.getAsBoolean()) return UnitPark.DONE;
            Object receipt = rs == null ? null : rs.globalFenceIntentReceipt();
            if (receipt == null) {
                if (owner.mainInterest()) {
                    if (yieldToMainClaim) return UnitPark.MAIN_CLAIM;
                    if (mainClaimSeen != null) mainClaimSeen[0] = true;
                }
                long now = System.nanoTime();
                if (stalls != null) {
                    due = stalls.read(now, due);
                    if (stalls.capPassed(now)) return UnitPark.TIMEOUT;
                }
                if (now - due > 0 || !RegionScheduler.poolRunning()) {
                    return UnitPark.TIMEOUT;
                }
                LockSupport.parkNanos(ParkStalls.PARK_NANOS);
                continue;
            }
            if (!(Thread.currentThread() instanceof RegionWorkerThread worker)
                    || worker.parkedUnitFence != null || worker.parkedCommandFence != null) {
                publishAndPropagate(new IllegalStateException(
                        "unit waiter is no region worker or already has a global-fence park acknowledgement"));
                return UnitPark.TIMEOUT; // unreachable
            }
            worker.parkedUnitFence = receipt;
            frames.increment();
            long frame0 = System.nanoTime();
            try {
                while (rs.globalFenceIntentMatches(receipt)) LockSupport.parkNanos(50_000L);
            } finally {
                worker.parkedUnitFence = null;
            }
            RegionScheduler.throwWorkerFailureIfAny();
            if (frameNanos != null) {
                long frame = System.nanoTime() - frame0;
                frameNanos[0] += frame;
                due += frame;
                if (stalls != null) stalls.frame(frame, System.nanoTime());
            }
        }
    }

    /**
     * True when {@code owner}'s claim (or its container-window source's claim) is held by a
     * coordinator parked for {@code frame}. Mid-unit routed parks lend only to routed-batch frames;
     * phase-boundary unit parks lend to every frame.
     */
    private static boolean commandWaiterParkedForGlobalFence(
            RegionizedServer rs, IslandRegistry.PIsland owner,
            GlobalFenceFrame frame) {
        IslandRegistry.PIsland source = owner.containerClaimSource;
        if (source == null) source = owner;
        if (rs == null || !rs.globalFenceIntentMatches(frame)) return false;
        if (ModMobTurn.lentToMain(owner)) return true;
        if (!(source.claimHolder instanceof RegionWorkerThread coordinator)
                || coordinator.currentDomain != source.domain || owner.claimHolder != coordinator
                || !source.unitClaim.get() || !owner.unitClaim.get()) {
            return false;
        }
        return coordinator.parkedUnitFence == frame
                || frame.routedBatch && coordinator.parkedCommandFence == frame;
    }

    private static boolean parkedForFrame(IslandRegistry.PIsland owner, GlobalFenceFrame frame) {
        var level = owner.domainLevel();
        return level != null
                && commandWaiterParkedForGlobalFence(RegionScheduler.publishedForLevel(level), owner, frame);
    }

    /** Poll-only routed result. */
    private static boolean exactCommandResult(RoutedResult result,
                                              Invocation invocation,
                                              String lane) {
        RegionScheduler.throwWorkerFailureIfAny();
        Throwable bodyFailure = invocation.failure;
        if (bodyFailure != null) {
            FailStops.<RuntimeException>rethrow(bodyFailure);
        }
        if (!result.isDone()) {
            RegionScheduler.throwWorkerFailureIfAny();
            throw new IllegalStateException(lane
                    + " lost its completion before the worker generation stopped");
        }
        boolean value = result.joinExact();
        RegionScheduler.throwWorkerFailureIfAny();
        return value;
    }

    /**
     * Rebases a scheduled tick's trigger time into the target chunk container's tagged clock
     * domain (preserving delay). Same-domain calls return {@code tick} unchanged.
     */
    public static <T> ScheduledTick<T> rebaseScheduledTick(
            LevelTicks<T> scheduler,
            ScheduledTick<T> tick) {
        RegionizedServer rs = RegionScheduler.forTicksInstance(scheduler);
        if (rs == null) {
            return tick;
        }
        @SuppressWarnings("unchecked")
        LevelTicksIslandAccess<T> access = (LevelTicksIslandAccess<T>) scheduler;
        long chunkKey = ChunkPos.pack(
                tick.pos().getX() >> 4, tick.pos().getZ() >> 4);
        Object cObj = access.fabrolia$allContainers().get(chunkKey);
        if (!(cObj instanceof LevelChunkTicks<?> c)) {
            return tick;
        }
        // The container's own tag says which clock its triggers use, not the region's current owner.
        long tagId = ((FabroliaTickDomain) (Object) c).fabrolia$domainIsland();
        long ctxId = -1;
        if (Thread.currentThread() instanceof RegionWorkerThread w) {
            EpochDomain cd = w.currentRegion != null ? w.currentRegion.domain : w.currentDomain;
            if (cd != null && cd.owner != null && cd.unitGameTime != 0) {
                ctxId = cd.owner.id;
            }
        }
        // Main can run before-tick work counted from the previous tick.
        if (tagId == ctxId && (ctxId >= 0 || !rs.asyncActive || !IslandClock.mainBeforeTick())) {
            return tick;
        }
        if (!rs.asyncActive) {
            // Sync mode: collapse any stale async-era container tag to wall clock instead of shifting.
            TickStripes stripes = ((LevelTicksIslandAccess<?>) scheduler).fabrolia$tickStripes();
            stripes.lock(chunkKey);
            try {
                TickDomains.fabrolia$collapseStaleTag(rs.level, chunkKey, c, "schedule-sync");
            } finally {
                stripes.unlock(chunkKey);
            }
            return tick;
        }
        long tagNow = IslandClock.delayBase(TickDomains.resolveNow(rs.level, c));
        long ctxNow = rs.level.getGameTime() + IslandClock.beforeTick();
        long delta = tagNow - ctxNow;
        if (delta == 0) {
            return tick;
        }
        return new ScheduledTick<>(
                tick.type(), tick.pos(), tick.triggerTick() + delta,
                tick.priority(), tick.subTickOrder());
    }

    private static final class RoutedResult {
        private static final int PENDING = 0;
        private static final int SUCCEEDED = 1;
        private static final int FAILED = 2;

        private final AtomicInteger terminal = new AtomicInteger(PENDING);
        private volatile boolean value;
        private volatile Throwable failure;

        boolean isDone() {
            return terminal.get() != PENDING;
        }

        boolean succeeded() {
            return terminal.get() == SUCCEEDED;
        }

        void completeSuccessInHealthyCut(boolean completedValue) {
            value = completedValue;
            terminal.set(SUCCEEDED);
        }

        boolean completeFailureAfterFatal(Throwable winner) {
            failure = winner;
            return terminal.compareAndSet(PENDING, FAILED);
        }

        boolean joinExact() {
            int observed = terminal.get();
            if (observed == FAILED) {
                FailStops.<RuntimeException>rethrow(failure);
            }
            if (observed != SUCCEEDED) {
                throw new IllegalStateException("routed result observed before terminal");
            }
            return value;
        }
    }

    /** Accepted routed body; executes under the all-island fence or its island's lent claim. */
    private record RoutedCmd(Invocation inv, BooleanSupplier body, RoutedResult fut,
                             Runnable trackedBody, long ownerTime, boolean beforeTick,
                             IslandRegistry.PIsland owner, Thread waiter) {
        /** Main-side receipt or body without a parked island waiter: never leased. */
        RoutedCmd(Invocation inv, BooleanSupplier body, RoutedResult fut,
                  Runnable trackedBody, long ownerTime) {
            this(inv, body, fut, trackedBody, ownerTime, false, null, null);
        }
    }

    private static final ConcurrentLinkedQueue<RoutedCmd> ROUTED = new ConcurrentLinkedQueue<>();

    public static boolean hasRoutedPending() {
        return !ROUTED.isEmpty();
    }

    static void wakeTurnRequest(Thread holder) {
        var server = RegionScheduler.getServer();
        if (server == null) return;
        for (RoutedCmd request : ROUTED) {
            if (request.waiter == holder) {
                scheduleRoutedDrain(server, request.fut, false);
                LockSupport.unpark(server.getRunningThread());
                return;
            }
        }
    }

    /** Routed bodies executed so far. */
    public static long routedExecuted() {
        return BATCH_EXECUTED.sum();
    }

    /** Failed-generation sweep: fail all unstarted queued entries so no parked island hangs. */
    static Throwable cancelFailedGeneration(Throwable primary) {
        Throwable failure = primary;
        inBatch = false;
        RoutedCmd queued;
        while ((queued = ROUTED.poll()) != null) {
            failure = cancelQueued(queued, failure);
        }
        return failure;
    }

    static boolean failedGenerationQueuesEmpty() {
        return ROUTED.isEmpty();
    }

    /** Clear Main-side claim state after all workers have stopped. */
    static void forgetClaimsAfterStop() {
        ACTIVE_FENCE = null;
        LEASE = null;
        MAIN_HELD.clear();
        inBatch = false;
    }

    private static Throwable cancelQueued(RoutedCmd queued, Throwable primary) {
        Throwable failure = publishFatalPreserving(primary);
        try {
            if (queued.inv.state != 0) {
                throw new IllegalStateException(
                        "failed-generation sweep found entered routed invocation "
                                + queued.inv.id + " state=" + queued.inv.state);
            }
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        return failAcceptedRouted(queued, failure);
    }

    /** Execute ready routed bodies under one fence acknowledged by waiters (no command-island lease). */
    public static void drainRoutedBatch() {
        drainRoutedBatch(false);
    }

    /**
     * Execute ready routed bodies. {@code mayLease} is true only at a plain Main boundary holding
     * nothing, allowing a single-island command batch to keep the fence as a lease.
     */
    public static void drainRoutedBatch(boolean mayLease) {
        requireMain("drainRoutedBatch");
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (!ROUTED.isEmpty()) {
                fabrolia$drainRoutedBatchEntered(mayLease);
            }
        });
    }

    /**
     * Bounded routed drain for Main's player-order waits: acquires the fence and starts bodies
     * only before {@code deadlineNanos} (a started body finishes). Only {@link ModCall#LOOK} may lease.
     */
    public static void drainRoutedBatchUntil(long deadlineNanos) {
        if (ROUTED.isEmpty()) return;
        requireMain("drainRoutedBatchUntil");
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (!ROUTED.isEmpty()) {
                fabrolia$drainRoutedBatchBounded(deadlineNanos);
            }
        });
    }

    static final LongAdder BOUNDED_FENCE_MISSES = new LongAdder();
    static final LongAdder BOUNDED_DEADLINE_STOPS = new LongAdder();
    static final LongAdder BOUNDED_EXECUTED = new LongAdder();

    private static boolean runnableRoutedQueued(long now) {
        return runnableRoutedQueued(now, false);
    }

    /** {@code skipLendable}: ignore bodies {@link #lendsNow} would lend instead of fencing. */
    private static boolean runnableRoutedQueued(long now, boolean skipLendable) {
        for (RoutedCmd next : ROUTED) {
            if (skipLendable && lendsNow(next)) continue;
            // Arm new deferrals even if all bodies are deferred so bounded pumps still advance timers.
            if (next.owner() != null && next.waiter() != null
                    && (next.inv().deferSince == 0L
                        ? PlayerTickOrder.deferRouted(next.inv(), next.ownerTime(), now)
                        : PlayerTickOrder.deferredNow(next.inv(), next.ownerTime(), now))) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static void fabrolia$drainRoutedBatchBounded(long deadline) {
        long now = System.nanoTime();
        if (now - deadline >= 0L || !runnableRoutedQueued(now)) return;
        runLentRiddenBodies(deadline);
        now = System.nanoTime();
        boolean lendNow = mayLendNow();
        if (now - deadline >= 0L || !runnableRoutedQueued(now, lendNow)) return;
        ArrayList<RoutedCmd> done = new ArrayList<>();
        RoutedCmd detached = null;
        Throwable batchFailure = null;
        boolean took = false;
        boolean leased = false;
        try {
            took = acquireRoutedFence(deadline);
            if (!took) {
                if (ACTIVE_FENCE != null) {
                    throw new IllegalStateException(
                            "bounded routed-command drain found an outer global frame");
                }
                if (requiresMainFence()) {
                    BOUNDED_FENCE_MISSES.increment();
                    return;
                }
            }
            inBatch = true;
            Throwable fencedFailure = null;
            try {
                if (took) {
                    long quiesceNanos = System.nanoTime() - now;
                    RegionScheduler.commitSuccessIfHealthy(() -> QUIESCE_NANOS.add(quiesceNanos));
                }
                long deferNow = System.nanoTime();
                boolean look = false;
                Iterator<RoutedCmd> queued = ROUTED.iterator();
                while (queued.hasNext()) {
                    if (System.nanoTime() - deadline >= 0L) {
                        BOUNDED_DEADLINE_STOPS.increment();
                        break;
                    }
                    RoutedCmd next = queued.next();
                    if (next.owner() != null && next.waiter() != null
                            && PlayerTickOrder.deferRouted(next.inv(), next.ownerTime(), deferNow)) {
                        continue;
                    }
                    if (lendNow && lendsNow(next)) continue;
                    // Main can lease for one LOOK island at a time; others wait for the next step.
                    if (look && next.inv().modCall == ModCall.LOOK) continue;
                    if (System.nanoTime() - deadline >= 0L) {
                        BOUNDED_DEADLINE_STOPS.increment();
                        break;
                    }
                    look |= next.inv().modCall == ModCall.LOOK;
                    queued.remove();
                    detached = next;
                    RoutedCmd owned = next;
                    RegionScheduler.commitSuccessIfHealthy(() -> done.add(owned));
                    detached = null;
                    RegionScheduler.runSuccessBodyIfHealthy(() -> execute(owned));
                    BATCH_EXECUTED.increment();
                    BOUNDED_EXECUTED.increment();
                }
                IslandRegistry.PIsland lessee = took && look ? leaseCandidate(done, false) : null;
                if (lessee != null) {
                    leased = true;
                    runLease(lessee, done, Math.min(lookMaxNanos / 2, deadline - System.nanoTime()));
                }
            } catch (Throwable bodyFailure) {
                fencedFailure = publishFatalPreserving(bodyFailure);
            }
            inBatch = false;
            if (took) {
                took = false;
                try {
                    releaseAllExcept();
                } catch (Throwable cleanupFailure) {
                    fencedFailure = publishFatalPreserving(
                            FailStops.mergeFailure(fencedFailure, cleanupFailure));
                }
            }
            if (fencedFailure != null) {
                FailStops.<RuntimeException>rethrow(fencedFailure);
            }
        } catch (Throwable failure) {
            batchFailure = publishFatalPreserving(failure);
        } finally {
            inBatch = false;
            if (leased) LEASE = null;
            batchFailure = settleBatch(done, List.of(), detached, batchFailure);
        }
        if (batchFailure != null) {
            batchFailure = publishFatalPreserving(batchFailure);
            RegionScheduler.throwWorkerFailureIfAny();
            FailStops.<RuntimeException>rethrow(batchFailure);
        }
    }

    /** True while the routed batch executes on Main under its writer fence (Main-confined). */
    private static boolean inBatch;

    public static boolean inRoutedBatch() {
        return inBatch;
    }

    /** Publish a Main-fenced continuation; never runs inline in an outer claim. */
    static void enqueueFencedBody(Runnable body) {
        Invocation inv = new Invocation("island_task", -1, "<retired island task>");
        RoutedResult receipt = new RoutedResult();
        try {
            RegionScheduler.executeTrackedExternal(tracked -> {
                ROUTED.add(new RoutedCmd(inv, () -> {
                    tracked.run();
                    return true;
                }, receipt, tracked, -1L));
                var server = RegionScheduler.getServer();
                if (server != null) {
                    scheduleRoutedDrain(server, receipt, false);
                }
            }, body);
        } catch (Throwable failure) {
            publishAndPropagate(failure);
        }
    }

    private static void scheduleRoutedDrain(MinecraftServer server, RoutedResult receipt, boolean mayLease) {
        server.schedule(new TickTask(server.getTickCount(), () -> {
            if (!receipt.isDone()) drainRoutedBatch(mayLease);
        }));
    }

    /**
     * Runs queued ridden-tree ({@link Invocation#riddenLend}) and plain broadcast
     * ({@link Invocation#broadcastLend}) bodies under their parked island's lent claim alone,
     * letting other islands continue ticking. Requires Main to hold no fence, lease, or claim;
     * otherwise bodies stay queued for the batch fence. Completes each future after claim hand-back.
     */
    private static void runLentRiddenBodies(long deadlineNanos) {
        if (!RIDDEN_LEND || !lendableQueued()) return;
        if (ACTIVE_FENCE != null) {
            RIDDEN_LEND_FENCED.increment();
            return;
        }
        if (LEASE != null) {
            RIDDEN_LEND_LEASED.increment();
            return;
        }
        if (inBatch || !MAIN_HELD.isEmpty() || mainHoldsAnyLevel()) {
            RIDDEN_LEND_HELD.increment();
            return;
        }
        // Re-scan after lending so newly-queued lendable bodies don't fall into the batch fence below.
        ArrayList<RoutedCmd> changed = null;
        boolean lentAny = true;
        while (lentAny) {
            lentAny = false;
            java.util.Iterator<RoutedCmd> queued = ROUTED.iterator();
            while (queued.hasNext()) {
                RoutedCmd next = queued.next();
                if (!lendable(next.inv) || next.owner() == null || next.waiter() == null) continue;
                if (changed != null && containsSame(changed, next)) continue;
                if (deadlineNanos != Long.MAX_VALUE && System.nanoTime() >= deadlineNanos) return;
                // A claim wait inside a previous body may have pumped a nested batch and completed this entry.
                if (next.fut.isDone()) continue;
                // If the block's command changed since queueing, leave it for the full fence.
                BooleanSupplier guard = next.inv.lendGuard;
                if (guard != null && !guard.getAsBoolean()) {
                    BROADCAST_LEND_CHANGED.increment();
                    if (changed == null) changed = new ArrayList<>();
                    changed.add(next);
                    continue;
                }
                if (!tryOpenLend(next.inv.lend)) continue;
                queued.remove();
                Throwable failure = null;
                try {
                    lendAndExecute(next);
                    if (next.inv.failure != null || next.inv.state != 1 || next.fut.isDone()) {
                        throw new IllegalStateException(
                                "lent ridden-tree body lost its healthy completion state for invocation "
                                        + next.inv.id);
                    }
                    boolean result = next.inv.result != 0;
                    RegionScheduler.commitSuccessIfHealthy(() -> {
                        next.inv.state = 2;
                        next.fut.completeSuccessInHealthyCut(result);
                    });
                    BATCH_EXECUTED.increment();
                    if (next.inv.broadcastLend) {
                        BROADCAST_LENT.increment();
                    } else {
                        RIDDEN_LENT.increment();
                    }
                    lentAny = true;
                } catch (Throwable thrown) {
                    failure = publishFatalPreserving(thrown);
                }
                if (failure != null) {
                    if (!next.fut.isDone()) failure = failAcceptedRouted(next, failure);
                    RoutedCmd pending;
                    while ((pending = ROUTED.poll()) != null) {
                        failure = failAcceptedRouted(pending, failure);
                    }
                    failure = publishFatalPreserving(failure);
                    RegionScheduler.throwWorkerFailureIfAny();
                    FailStops.<RuntimeException>rethrow(failure);
                }
            }
        }
    }

    private static boolean lendable(Invocation inv) {
        return inv.riddenLend || inv.broadcastLend;
    }

    private static boolean lendableQueued() {
        for (RoutedCmd next : ROUTED) {
            if (lendable(next.inv) && next.owner() != null && next.waiter() != null
                    && next.inv.lend.get() == LEND_OPEN) {
                return true;
            }
        }
        return false;
    }

    /** True when none of {@link #runLentRiddenBodies}'s refusal conditions apply. */
    private static boolean mayLendNow() {
        return RIDDEN_LEND && ACTIVE_FENCE == null && LEASE == null && !inBatch && MAIN_HELD.isEmpty()
                && !mainHoldsAnyLevel();
    }

    /** True when {@link #runLentRiddenBodies} would lend {@code next} instead of fencing it. */
    private static boolean lendsNow(RoutedCmd next) {
        if (!lendable(next.inv) || next.owner() == null || next.waiter() == null || next.fut.isDone()
                || next.inv.lend.get() != LEND_OPEN) {
            return false;
        }
        BooleanSupplier guard = next.inv.lendGuard;
        return guard == null || guard.getAsBoolean();
    }

    private static boolean containsSame(ArrayList<RoutedCmd> list, RoutedCmd cmd) {
        for (int i = 0, n = list.size(); i < n; i++) {
            if (list.get(i) == cmd) return true;
        }
        return false;
    }

    private static boolean mainHoldsAnyLevel() {
        for (RegionizedServer rs : RegionScheduler.publishedLevels()) {
            if (rs.mainHoldsAllClaims()) return true;
        }
        return false;
    }

    private static void lendAndExecute(RoutedCmd rc) {
        long t0 = System.nanoTime();
        if (lentDispatch != null) {
            throw new IllegalStateException("lent body of invocation " + rc.inv.id
                    + " started inside the lent broadcast " + lentDispatch);
        }
        // Allows the broadcast's own dispatch to pass CommandsMixin without the all-island fence.
        lentDispatch = rc.inv.broadcastLend ? Commands.trimOptionalPrefix(rc.inv.command) : null;
        try {
            runUnderLentClaim(rc.owner(), rc.waiter(), rc.inv.lend,
                    () -> RegionScheduler.runSuccessBodyIfHealthy(() -> execute(rc)));
        } finally {
            lentDispatch = null;
            RIDDEN_LEND_NANOS.add(System.nanoTime() - t0);
        }
    }

    /** Main-confined: command text of the broadcast currently running under a lent claim. */
    private static String lentDispatch;

    /**
     * CommandsMixin on Main: true when {@code command} matches the lent plain broadcast so it
     * dispatches without an all-island fence. Any other dispatch inside that lend fails.
     */
    public static boolean lentBroadcastDispatch(String command) {
        String key = lentDispatch;
        if (key == null) return false;
        if (!key.equals(Commands.trimOptionalPrefix(command))) {
            throw new IllegalStateException("a lent broadcast dispatched another command: " + command
                    + " (lent: " + key + ")");
        }
        return true;
    }

    /** Main: transitions a lend receipt OPEN -> LENT; false if the coordinator closed it first. */
    static boolean tryOpenLend(AtomicInteger lend) {
        return lend.compareAndSet(LEND_OPEN, LEND_LENT);
    }

    /**
     * Main: runs {@code body} with {@code owner}'s claim ledger temporarily naming Main while
     * {@code waiter} remains parked with {@code unitClaim} held. Restores the ledger and sets
     * {@code lend} to {@link #LEND_RETURNED} last, even on failure.
     */
    static void runUnderLentClaim(IslandRegistry.PIsland owner, Thread waiter,
                                  AtomicInteger lend, Runnable body) {
        if (owner == null || waiter == null || lend == null || body == null) {
            throw new NullPointerException();
        }
        if (lend.get() != LEND_LENT) {
            throw new IllegalStateException("ridden-tree lend of island#" + owner.id
                    + " entered without taking its receipt (state " + lend.get() + ")");
        }
        Throwable failure = null;
        boolean marked = false;
        boolean lent = false;
        String site = null;
        long siteNanos = 0L;
        long wallMillis = 0L;
        try {
            if (owner.retired || !owner.unitClaim.get() || owner.claimHolder != waiter
                    || waiter == Thread.currentThread() || owner.riddenLend != null
                    || MAIN_HELD.contains(owner)) {
                throw new IllegalStateException("ridden-tree lend found island#" + owner.id + "/gen"
                        + owner.gen + " without its parked coordinator's claim: " + claimForensics(owner));
            }
            site = owner.claimSite;
            siteNanos = owner.claimSiteNanos;
            wallMillis = owner.claimWallMillis;
            owner.riddenLend = lend;
            marked = true;
            owner.noteClaim("ridden lend");
            lent = true;
            MAIN_HELD.add(owner);
            body.run();
        } catch (Throwable thrown) {
            failure = thrown;
        } finally {
            if (lent) {
                try {
                    MAIN_HELD.remove(owner);
                    if (MAIN_HELD.contains(owner)) {
                        throw new IllegalStateException("ridden-tree lend of island#" + owner.id
                                + " left a second Main registration of the island");
                    }
                } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailure(failure, cleanup);
                }
                owner.claimSite = site;
                owner.claimSiteNanos = siteNanos;
                owner.claimWallMillis = wallMillis;
                owner.claimHolder = waiter;
            }
            if (marked) owner.riddenLend = null;
            lend.set(LEND_RETURNED);
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Coordinator exiting its park: closes OPEN -> CLOSED, or waits for RETURNED if Main won. */
    static void closeLend(AtomicInteger lend) {
        if (lend.compareAndSet(LEND_OPEN, LEND_CLOSED) || lend.get() != LEND_LENT) return;
        RIDDEN_LEND_UNWIND_WAITS.increment();
        long logged = System.nanoTime();
        while (lend.get() == LEND_LENT) {
            LockSupport.parkNanos(50_000L);
            if (System.nanoTime() - logged > 5_000_000_000L) {
                logged = System.nanoTime();
                LOGGER.error("[async-islands] a routed ridden-tree coordinator waits >5s for Main's "
                        + "hand-back of its lent claim");
            }
        }
    }

    private static void fabrolia$drainRoutedBatchEntered(boolean mayLease) {
        runLentRiddenBodies(Long.MAX_VALUE);
        ArrayList<RoutedCmd> done = new ArrayList<>();
        ArrayList<RoutedCmd> fenced = new ArrayList<>();
        RoutedCmd detached = null;
        Throwable batchFailure = null;
        boolean leased = false;
        try {
            long deferNow = System.nanoTime();
            boolean lendNow = mayLendNow();
            boolean look = false;
            RoutedCmd nextLook = null;
            Iterator<RoutedCmd> queued = ROUTED.iterator();
            while (queued.hasNext()) {
                RoutedCmd next = queued.next();
                if (next.owner() != null && next.waiter() != null
                        && PlayerTickOrder.deferRouted(next.inv(), next.ownerTime(), deferNow)) {
                    continue;
                }
                if (lendNow && lendsNow(next)) continue;
                // Only one LOOK per batch so each looking island gets its own lease.
                if (next.inv().modCall == ModCall.LOOK) {
                    if (look) {
                        if (nextLook == null) nextLook = next;
                        continue;
                    }
                    look = true;
                }
                queued.remove();
                detached = next;
                RoutedCmd owned = detached;
                RegionScheduler.commitSuccessIfHealthy(
                        () -> fenced.add(owned));
                detached = null;
            }
            if (!fenced.isEmpty()) {
                long q0 = System.nanoTime();
                boolean took = acquireRoutedFence(Long.MAX_VALUE);
                if (!took && (ACTIVE_FENCE != null
                        || requiresMainFence())) {
                    throw new IllegalStateException(
                            "unbounded routed-command fence returned without "
                                    + "ownership while async/global intent remained active");
                }
                inBatch = true;
                Throwable fencedFailure = null;
                try {
                    if (took) {
                        long quiesceNanos = System.nanoTime() - q0;
                        RegionScheduler.commitSuccessIfHealthy(
                                () -> QUIESCE_NANOS.add(quiesceNanos));
                    }
                    for (int i = 0, n = fenced.size(); i < n; i++) {
                        RoutedCmd command = fenced.get(i);
                        RegionScheduler.commitSuccessIfHealthy(
                                () -> done.add(command));
                        RegionScheduler.runSuccessBodyIfHealthy(
                                () -> execute(command));
                        BATCH_EXECUTED.increment();
                    }
                    IslandRegistry.PIsland lessee = took ? leaseCandidate(fenced, mayLease) : null;
                    if (lessee != null) {
                        leased = true;
                        runLease(lessee, done, lookMaxNanos / 2);
                    }
                } catch (Throwable bodyFailure) {
                    fencedFailure = publishFatalPreserving(bodyFailure);
                }
                inBatch = false;
                if (took) {
                    try {
                        releaseAllExcept();
                    } catch (Throwable cleanupFailure) {
                        fencedFailure = publishFatalPreserving(
                                FailStops.mergeFailure(fencedFailure, cleanupFailure));
                    }
                }
                if (fencedFailure != null) {
                    FailStops.<RuntimeException>rethrow(fencedFailure);
                }
            }
            var server = nextLook == null ? null : RegionScheduler.getServer();
            if (server != null) scheduleRoutedDrain(server, nextLook.fut(), true);
        } catch (Throwable failure) {
            batchFailure = publishFatalPreserving(failure);
        } finally {
            inBatch = false;
            // After frame release: a lessee at unit end waits for that release.
            if (leased) LEASE = null;
            // Complete futures after fence release, sharing the scheduler's success-vs-W cut.
            batchFailure = settleBatch(done, fenced, detached, batchFailure);
        }
        if (batchFailure != null) {
            batchFailure = publishFatalPreserving(batchFailure);
            RegionScheduler.throwWorkerFailureIfAny();
            FailStops.<RuntimeException>rethrow(batchFailure);
        }
    }

    private static void execute(RoutedCmd rc) {
        if (rc.inv.state != 0) {
            DUPLICATE_EXEC_ATTEMPTS.increment();
            throw new IllegalStateException(
                    "routed command invocation " + rc.inv.id
                            + " entered twice (state=" + rc.inv.state + ")");
        }
        settleBefore(rc);
        if (!rc.inv.enter()) return;
        if (ClockTrace.ENABLED) ClockTrace.routed(rc.ownerTime, rc.inv.sourceIslandId, rc.inv.command);
        if (rc.owner != null) PlayerTickOrder.observedAt(rc.inv, rc.ownerTime);
        // Only a parked island waiter routes block events to its unit; Main-side receipts use the shared set.
        IslandRegistry.PIsland routedOwner = rc.waiter != null ? rc.owner : null;
        IslandRegistry.PIsland outerRoutedOwner = IslandBlockEvents.enterRoutedBody(routedOwner);
        var packet = MainPacketBlockCorrections.suspend();
        var outerSlice = IslandScheduledTicks.CURRENT_SLICE.get();
        var outerMob = ModMobTurn.borrow(rc.waiter);
        try {
            IslandScheduledTicks.CURRENT_SLICE.set(rc.inv.scheduledSlice);
            rc.inv.result = IslandClock.callWithRoutedOwnerTime(rc.ownerTime, rc.beforeTick, rc.body) ? 1 : 0;
        } catch (Throwable t) {
            Throwable failure = publishFatalPreserving(t);
            rc.inv.failure = failure;
            RegionScheduler.throwWorkerFailureIfAny();
            FailStops.<RuntimeException>rethrow(failure);
        } finally {
            ModMobTurn.restore(outerMob);
            IslandScheduledTicks.CURRENT_SLICE.set(outerSlice);
            MainPacketBlockCorrections.restore(packet);
            IslandBlockEvents.exitRoutedBody(outerRoutedOwner);
        }
    }

    /**
     * Ends the Nether crossings of players, whom the islands already meet at the exit. Before a command block also
     * {@link #settleHandedOver}, scoped to work preceding its tick and island.
     */
    private static void settleBefore(RoutedCmd rc) {
        if (!fenceWindowHeld()) return;
        var packet = MainPacketBlockCorrections.suspend();
        try {
            NetherPortalPlayerAccess.drainMetadata();
            if (rc.owner == null || rc.ownerTime < 0L || !"command_block".equals(rc.inv.sourceKind)) return;
            HandedOver.runWaitingBefore(rc.ownerTime, rc.owner);
            RegionScheduler.drainMainOnlyBefore(rc.ownerTime, rc.owner);
            AdvancementBuffer.applyPreceding(from -> from.precedes(rc.ownerTime, rc.owner));
        } finally {
            MainPacketBlockCorrections.restore(packet);
        }
    }

    /** W is already selected; only failure terminalization may wake this waiter. */
    /** Completes the executed commands, or fails every accepted one; returns the failure. */
    private static Throwable settleBatch(List<RoutedCmd> done, List<RoutedCmd> fenced, RoutedCmd detached,
                                         Throwable failure) {
        if (failure == null) {
            try {
                for (int i = 0, n = done.size(); i < n; i++) completeExecuted(done.get(i));
            } catch (Throwable completionFailure) {
                failure = publishFatalPreserving(completionFailure);
            }
        }
        if (failure == null) return null;
        if (detached != null && !detached.fut.isDone()) failure = failAcceptedRouted(detached, failure);
        for (RoutedCmd command : done) {
            if (!command.fut.isDone()) failure = failAcceptedRouted(command, failure);
        }
        for (RoutedCmd command : fenced) {
            if (!command.fut.isDone()) failure = failAcceptedRouted(command, failure);
        }
        RoutedCmd pending;
        while ((pending = ROUTED.poll()) != null) failure = failAcceptedRouted(pending, failure);
        return failure;
    }

    private static Throwable failAcceptedRouted(RoutedCmd command, Throwable primary) {
        Throwable failure = publishFatalPreserving(primary);
        if (command.trackedBody instanceof RegionTaskFanIn.CancellableQueueEntry cancellable) {
            try {
                cancellable.cancelQueuedBeforeStartWithFailure(failure);
            } catch (Throwable cleanup) {
                failure = publishFatalPreserving(FailStops.mergeFailure(failure, cleanup));
            }
        }
        try {
            command.inv.failure = failure;
            command.inv.state = 2;
            if (!command.fut.completeFailureAfterFatal(failure)) {
                throw new IllegalStateException(
                        "fatal routed waiter raced completion for invocation "
                                + command.inv.id);
            }
        } catch (Throwable notificationFailure) {
            failure = publishFatalPreserving(
                    FailStops.mergeFailure(failure, notificationFailure));
        }
        return failure;
    }

    /**
     * Fence lease: Main keeps a routed batch's global frame open for one island (coupled command
     * island, mod call loop, or {@link ModCall#LOOK}) and serves its subsequent routed bodies of
     * the same unit without taking a new fence. Ends at unit end, idle/max timeout, queued other
     * work (except during a LOOK until its change), or failure.
     */
    static final boolean LEASE_ENABLED = CouplingGroups.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.d12.lease", "true"));
    static final long LEASE_IDLE_NANOS =
            Long.getLong("fabrolia.d12.leaseIdleMicros", 1_000L) * 1_000L;
    static final long LEASE_MAX_NANOS =
            Long.getLong("fabrolia.d12.leaseMaxMicros", 10_000L) * 1_000L;
    /** Non-final so tests can relax the look lease bounds on busy machines. */
    static long lookIdleNanos = 500_000L;
    static long lookMaxNanos = 2 * LEASE_MAX_NANOS;
    static final long LEASE_END_WAIT_NANOS = 500_000L;
    private static final long LEASE_SPIN_NANOS = 10_000L;
    private static final long MOD_CALL_SPIN_NANOS = 20_000L;

    static final LongAdder LEASES = new LongAdder();
    static final LongAdder LEASE_CMDS = new LongAdder();
    static final LongAdder LEASE_HOLD_NANOS = new LongAdder();
    static final LongAdder LEASE_WAIT_NANOS = new LongAdder();
    static final LongAdder LEASE_REFUSED = new LongAdder();
    static final LongAdder LEASE_END_UNIT = new LongAdder();
    static final LongAdder LEASE_END_IDLE = new LongAdder();
    static final LongAdder LEASE_END_MAX = new LongAdder();
    static final LongAdder LEASE_END_QUEUE = new LongAdder();
    static final LongAdder LEASE_END_FAIL = new LongAdder();
    static final LongAdder LEASE_END_WAIT_SUM_NANOS = new LongAdder();
    static final LongAdder LEASE_END_WAIT_TIMEOUTS = new LongAdder();
    static final LongAdder LEASE_COMPLETE_FENCE_SEEN = new LongAdder();
    /** Must stay 0: Main saw its frame as held while a lease was open and no leased body ran. */
    static final LongAdder LEASE_BELT = new LongAdder();

    static final int END_UNIT = 1;
    static final int END_IDLE = 2;
    static final int END_MAX = 3;
    static final int END_QUEUE = 4;
    static final int END_FAIL = 5;

    private static final class Lease {
        final IslandRegistry.PIsland owner;
        final GlobalFenceFrame frame;
        final Thread main;
        final long openedNanos = System.nanoTime();
        final LeaseSlot<RoutedCmd> slot = new LeaseSlot<>();
        final long spinNanos;
        /** After this duration the next look yields ({@link #looksOn}). */
        final long looksNanos;
        volatile long lastResumeNanos;
        volatile boolean bodyRunning;
        volatile boolean looked;
        /** Lessee-confined: true once a change happened since the last look. */
        boolean changed = true;

        Lease(IslandRegistry.PIsland owner, GlobalFenceFrame frame, Thread main, long spinNanos, long looksNanos) {
            this.owner = owner;
            this.frame = frame;
            this.main = main;
            this.spinNanos = spinNanos;
            this.looksNanos = looksNanos;
        }
    }

    /** Published by Main while it holds a leased frame; cleared after the frame's release. */
    private static volatile Lease LEASE;

    /** Returns the sole island eligible to lease the currently-held batch frame, or null. */
    private static IslandRegistry.PIsland leaseCandidate(ArrayList<RoutedCmd> fenced,
                                                         boolean mayLease) {
        if (!LEASE_ENABLED || fenced.isEmpty() || !MAIN_HELD.isEmpty()) return null;
        GlobalFenceFrame frame = ACTIVE_FENCE;
        if (frame == null || frame.owner != Thread.currentThread()
                || frame.phase != GlobalFencePhase.HELD || LEASE != null) {
            return null;
        }
        if (CommandState.mainWindowHeld() || inMainScheduledFunctionCallback()) return null;
        RoutedCmd look = lookOf(fenced);
        IslandRegistry.PIsland owner = (look == null ? fenced.get(0) : look).owner();
        if (owner == null || owner.retired || !parkedForFrame(owner, frame)) {
            return null;
        }
        if (look != null) return look.waiter() == owner.claimHolder ? owner : null;
        if (!ROUTED.isEmpty()) return null;
        boolean modCalls = true;
        for (int i = 0, n = fenced.size(); i < n; i++) {
            RoutedCmd command = fenced.get(i);
            if (command.owner() != owner || command.waiter() != owner.claimHolder
                    || command.trackedBody() != null) {
                return null;
            }
            modCalls &= command.inv().wantsLease;
        }
        return modCalls || mayLease && CouplingGroups.holdsAllCommandCells(owner) ? owner : null;
    }

    private static RoutedCmd lookOf(ArrayList<RoutedCmd> batch) {
        for (int i = 0, n = batch.size(); i < n; i++) {
            if (batch.get(i).inv().modCall == ModCall.LOOK) return batch.get(i);
        }
        return null;
    }

    /** Completes the batch inside the held frame and serves the lessee's routed bodies until end. */
    private static void runLease(IslandRegistry.PIsland owner, ArrayList<RoutedCmd> done, long looksNanos) {
        boolean modCalls = true;
        for (int i = 0, n = done.size(); i < n; i++) modCalls &= done.get(i).inv().wantsLease;
        Lease lease = new Lease(owner, ACTIVE_FENCE, Thread.currentThread(), modCalls ? MOD_CALL_SPIN_NANOS : 0L,
                looksNanos);
        if (lookOf(done) != null) {
            lease.looked = true;
            lease.changed = false;
        }
        LEASE = lease;
        LEASES.increment();
        Throwable failure = null;
        int reason = END_FAIL;
        try {
            for (int i = 0, n = done.size(); i < n; i++) {
                completeExecuted(done.get(i));
            }
            lease.lastResumeNanos = System.nanoTime();
            for (int i = 0, n = done.size(); i < n; i++) {
                LockSupport.unpark(done.get(i).waiter());
            }
            done.clear();
            reason = serveLease(lease);
        } catch (Throwable thrown) {
            failure = publishFatalPreserving(thrown);
            reason = END_FAIL;
        } finally {
            RoutedCmd stranded = lease.slot.forceClose();
            if (stranded != null && !stranded.fut().isDone()) {
                failure = failAcceptedRouted(stranded, failure != null ? failure
                        : new IllegalStateException("fence lease ended with a posted routed command"));
            }
            LEASE_HOLD_NANOS.add(System.nanoTime() - lease.openedNanos);
            switch (reason) {
                case END_UNIT -> LEASE_END_UNIT.increment();
                case END_IDLE -> LEASE_END_IDLE.increment();
                case END_MAX -> LEASE_END_MAX.increment();
                case END_QUEUE -> LEASE_END_QUEUE.increment();
                default -> LEASE_END_FAIL.increment();
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Serves leased commands until the slot is closed and empty; returns the end reason. */
    private static int serveLease(Lease lease) {
        while (true) {
            RegionScheduler.throwWorkerFailureIfAny();
            RoutedCmd posted = lease.slot.posted();
            if (posted != null) {
                if (posted.waiter() != lease.owner.claimHolder
                        || !parkedForFrame(lease.owner, lease.frame)) {
                    throw new IllegalStateException("leased routed command lost its parked coordinator");
                }
                lease.bodyRunning = true;
                try {
                    RegionScheduler.runSuccessBodyIfHealthy(() -> execute(posted));
                } finally {
                    lease.bodyRunning = false;
                }
                // Empty the slot and check end bounds before resuming the lessee so a tight chain
                // cannot outrun the lease lifetime bound.
                lease.slot.served(posted);
                int reason;
                try {
                    LEASE_CMDS.increment();
                    long now = System.nanoTime();
                    reason = leaseEndReason(RegionScheduler.poolRunning(), !ROUTED.isEmpty(),
                            now, now, lease.openedNanos, lease.looked);
                    if (reason != 0) lease.slot.close();
                    lease.lastResumeNanos = now;
                    completeExecuted(posted);
                } catch (Throwable thrown) {
                    // The slot no longer holds this receipt for forceClose to find.
                    Throwable failure = publishFatalPreserving(thrown);
                    if (!posted.fut().isDone()) failure = failAcceptedRouted(posted, failure);
                    FailStops.<RuntimeException>rethrow(failure);
                    return END_FAIL;
                }
                LockSupport.unpark(posted.waiter());
                if (reason != 0) return reason;
                continue;
            }
            if (lease.slot.closed()) return END_UNIT;
            long now = System.nanoTime();
            int reason = leaseEndReason(RegionScheduler.poolRunning(), !ROUTED.isEmpty(), now,
                    lease.lastResumeNanos, lease.openedNanos, lease.looked);
            if (reason != 0) {
                if (lease.slot.close()) return reason;
                continue; // a submit or the lessee's own close won the race: serve or observe it
            }
            if (now - lease.lastResumeNanos < lease.spinNanos) Thread.onSpinWait();
            else LockSupport.parkNanos(20_000L);
        }
    }

    /** Pure end decision once the slot is empty and open; returns 0 to keep serving. */
    static int leaseEndReason(boolean poolRunning, boolean queued, long now, long lastResumeNanos,
                              long openedNanos, boolean looked) {
        return !poolRunning ? END_FAIL
                : looked ? now - lastResumeNanos >= lookIdleNanos ? END_IDLE
                        : now - openedNanos >= lookMaxNanos ? END_MAX : 0
                : queued ? END_QUEUE
                : now - lastResumeNanos >= LEASE_IDLE_NANOS ? END_IDLE
                : now - openedNanos >= LEASE_MAX_NANOS ? END_MAX
                : 0;
    }

    /** True while Main still holds a lease for {@code owner} to perform another cross-island look. */
    static boolean looksOn(IslandRegistry.PIsland owner) {
        Lease lease = LEASE;
        if (lease == null || lease.owner != owner || lease.slot.closed()) return false;
        long now = System.nanoTime();
        if (lease.changed && (!ROUTED.isEmpty() || now - lease.openedNanos >= lease.looksNanos)) {
            if (lease.slot.close()) LockSupport.unpark(lease.main);
            return false;
        }
        lease.changed = false;
        lease.looked = true;
        lease.lastResumeNanos = now;
        return !lease.slot.closed();
    }

    private static void completeExecuted(RoutedCmd d) {
        if (d.inv.failure != null || d.inv.state != 1 || d.fut.isDone()) {
            throw new IllegalStateException(
                    "routed command lost its healthy completion state for invocation " + d.inv.id);
        }
        boolean result = d.inv.result != 0;
        RegionScheduler.commitSuccessIfHealthy(() -> {
            d.inv.state = 2;
            d.fut.completeSuccessInHealthyCut(result);
        });
    }

    /** Posts one routed command into the open lease; returns null to fall back to the queued path. */
    private static Boolean submitToLease(Lease lease, IslandRegistry.PIsland owner, Invocation inv,
                                         BooleanSupplier body, String lane, LockCircle.Watch locks) {
        boolean looked = lease.looked;
        if (!looked && !ROUTED.isEmpty()) {
            LEASE_REFUSED.increment();
            return null;
        }
        var worker = (RegionWorkerThread) Thread.currentThread();
        RoutedResult fut = new RoutedResult();
        RoutedCmd command = new RoutedCmd(inv, body, fut, null, IslandClock.contextTime(),
                IslandClock.beforeTick() != 0L, owner, worker);
        // Publish the park before the slot CAS so every post lends its current physical claims.
        worker.parkedCommandFence = lease.frame;
        owner.waitingOnRoutedCommand = true;
        long w0 = System.nanoTime();
        try {
            if (!looked && w0 - lease.openedNanos >= LEASE_MAX_NANOS
                    || !RegionScheduler.callSuccessBooleanIfHealthy(() -> lease.slot.submit(command))) {
                LEASE_REFUSED.increment();
                return null;
            }
            ROUTED_GLOBAL.increment();
            LockSupport.unpark(lease.main);
            while (ACTIVE_FENCE == lease.frame && !fut.succeeded()) {
                if (locks != null && locks.closed() && locks.mainWaits()) throw lockedCall(locks);
                if (System.nanoTime() - w0 < LEASE_SPIN_NANOS) {
                    Thread.onSpinWait();
                } else {
                    LockSupport.parkNanos(50_000L);
                }
            }
        } catch (Throwable thrown) {
            // A started Main body must finish before unwind unless it waits on a lock this thread holds.
            Throwable failure = publishFatalPreserving(thrown);
            while (ACTIVE_FENCE == lease.frame
                    && !(locks != null && locks.closed() && locks.mainWaits())) {
                LockSupport.parkNanos(50_000L);
            }
            FailStops.<RuntimeException>rethrow(failure);
        } finally {
            worker.parkedCommandFence = null;
            owner.waitingOnRoutedCommand = false;
        }
        lease.changed = true;
        long waited = System.nanoTime() - w0;
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            ROUTE_WAIT_NANOS.add(waited);
            LEASE_WAIT_NANOS.add(waited);
        });
        return exactCommandResult(fut, inv, lane);
    }

    /** Closes {@code island}'s open lease at unit end and waits (bounded) for Main to release the frame. */
    public static void endLeaseAtUnitEnd(RegionizedServer rs, IslandRegistry.PIsland island) {
        Lease lease = LEASE;
        if (lease == null || lease.owner != island) return;
        if (lease.slot.close()) LockSupport.unpark(lease.main);
        long t0 = System.nanoTime();
        boolean released;
        while (!(released = ACTIVE_FENCE != lease.frame)) {
            if (System.nanoTime() - t0 >= LEASE_END_WAIT_NANOS) break;
            Thread.onSpinWait();
        }
        LEASE_END_WAIT_SUM_NANOS.add(System.nanoTime() - t0);
        if (!released) LEASE_END_WAIT_TIMEOUTS.increment();
        if (rs != null && rs.mainClaimsFenceActive()) LEASE_COMPLETE_FENCE_SEEN.increment();
    }

    /** Belt: Main sees its frame as held while a lease is open and no leased body runs. */
    private static void leaseBelt() {
        Lease lease = LEASE;
        if (lease != null && !lease.bodyRunning && !lease.slot.closed()
                && lease.main == Thread.currentThread()) {
            LEASE_BELT.increment();
        }
    }

    static String leaseDiagnostics() {
        return " d12Lease=" + LEASE_ENABLED
                + " d12Leases=" + LEASES.sum()
                + " d12LeaseCmds=" + LEASE_CMDS.sum()
                + " d12LeaseHoldUs=" + LEASE_HOLD_NANOS.sum() / 1_000
                + " d12LeaseWaitUs=" + LEASE_WAIT_NANOS.sum() / 1_000
                + " d12BoundedDrainFenceMisses=" + BOUNDED_FENCE_MISSES.sum()
                + " d12BoundedDrainDeadlineStops=" + BOUNDED_DEADLINE_STOPS.sum()
                + " d12BoundedDrainExecuted=" + BOUNDED_EXECUTED.sum()
                + " d12LeaseRefused=" + LEASE_REFUSED.sum()
                + " d12LeaseEndUnit=" + LEASE_END_UNIT.sum()
                + " d12LeaseEndIdle=" + LEASE_END_IDLE.sum()
                + " d12LeaseEndMax=" + LEASE_END_MAX.sum()
                + " d12LeaseEndQueue=" + LEASE_END_QUEUE.sum()
                + " d12LeaseEndFail=" + LEASE_END_FAIL.sum()
                + " d12LeaseEndWaitUs=" + LEASE_END_WAIT_SUM_NANOS.sum() / 1_000
                + " d12LeaseEndWaitTimeouts=" + LEASE_END_WAIT_TIMEOUTS.sum()
                + " d12LeaseCompleteFenceSeen=" + LEASE_COMPLETE_FENCE_SEEN.sum()
                + " d12LeaseBelt=" + LEASE_BELT.sum()
                + RegionScheduler.riddenDiagnostics()
                + " riddenFrames=" + RIDDEN_FRAMES.sum()
                + " riddenLeased=" + RIDDEN_LEASED.sum()
                + " riddenLend=" + RIDDEN_LEND
                + " riddenLent=" + RIDDEN_LENT.sum()
                + " bcastLent=" + BROADCAST_LENT.sum()
                + " bcastLendChanged=" + BROADCAST_LEND_CHANGED.sum()
                + " riddenLendFenced=" + RIDDEN_LEND_FENCED.sum()
                + " riddenLendLeased=" + RIDDEN_LEND_LEASED.sum()
                + " riddenLendHeld=" + RIDDEN_LEND_HELD.sum()
                + " riddenLendWindow=" + RIDDEN_LEND_WINDOW.sum()
                + " riddenLendUnwindWaits=" + RIDDEN_LEND_UNWIND_WAITS.sum()
                + " riddenLendUs=" + RIDDEN_LEND_NANOS.sum() / 1_000;
    }

    private enum GlobalFencePhase {
        ACQUIRING,
        HELD,
        RELEASING
    }

    /**
     * One global-fence acquisition and cleanup identity. Published before acquisition intent and
     * reaches HELD only after every level has an acquired/stably-parked island window, so a
     * same-thread callback during ACQUIRING cannot mistake intent for reentrant ownership.
     */
    private static final class GlobalFenceFrame {
        final Thread owner;
        final IslandRegistry.PIsland except;
        volatile GlobalFencePhase phase = GlobalFencePhase.ACQUIRING;
        final ArrayList<IslandRegistry.PIsland> claims = new ArrayList<>();
        final ArrayList<RegionizedServer> intentLevels = new ArrayList<>();
        final ArrayList<RegionizedServer> ownedLevels = new ArrayList<>();
        /** Wait ledger: frame creation, HELD edge, and caller key recorded there. */
        final long createdNanos = System.nanoTime();
        long heldNanos;
        String ledgerCaller;

        /** Only the routed batch's own fence may borrow a coordinator parked for its routed body;
         *  a unit parked for the player order lends to every fence. */
        final boolean routedBatch;
        /** A coordinator parked for this frame holds a lock another thread waits for
         *  ({@link #awaitRoutedFence}): Main gives an incomplete frame back and retries. */
        volatile boolean returnRequested;

        GlobalFenceFrame(Thread owner, IslandRegistry.PIsland except) {
            this(owner, except, false);
        }

        GlobalFenceFrame(Thread owner, IslandRegistry.PIsland except, boolean routedBatch) {
            this.owner = owner;
            this.except = except;
            this.routedBatch = routedBatch;
        }
    }

    /** Physical Main only: one-shot flag consumed by {@link #quiesceAllExcept(IslandRegistry.PIsland, long)}. */
    private static boolean routedBatchFenceRequest;

    private static boolean acquireRoutedFence(long deadline) {
        routedBatchFenceRequest = true;
        try {
            return quiesceAllExcept(null, deadline);
        } finally {
            routedBatchFenceRequest = false;
        }
    }

    /** Volatile so a foreign callback can never borrow Main's frame; frame lists are owner-confined. */
    private static volatile GlobalFenceFrame ACTIVE_FENCE;

    /** Main holds every island (HELD all-island frame) or serves a lease, so only a lessee runs. */
    static boolean mainHoldsIslands() {
        if (LEASE != null) return true;
        GlobalFenceFrame frame = ACTIVE_FENCE;
        return frame != null && frame.phase == GlobalFencePhase.HELD;
    }

    /** Single-island claims MAIN currently holds (Main-confined); nested fences treat these as quiescent. */
    private static final ArrayList<IslandRegistry.PIsland> MAIN_HELD = new ArrayList<>();

    /** Main-confined: true while Main holds any single-island claim. */
    static boolean mainHoldsAnyClaim() {
        return !MAIN_HELD.isEmpty();
    }

    /** Main took {@code owner}'s claim by hand: its fences and claims must not wait for it. No-op off Main. */
    public static void noteMainHeld(IslandRegistry.PIsland owner, boolean held) {
        var server = RegionScheduler.getServer();
        if (server == null || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) return;
        if (held) MAIN_HELD.add(owner);
        else MAIN_HELD.remove(owner);
    }

    /**
     * Thread-owned capability for scheduled-function timer callbacks at {@code TimerQueue.tick ->
     * TimerCallback.handle}, where no caller monitor is held so the function may take an unbounded
     * global fence. Restored in {@code finally}; thread-confined so unrelated publishers cannot borrow it.
     */
    private static final ThreadLocal<Boolean> MAIN_SCHEDULED_FUNCTION_CALLBACK =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    public static void runMainScheduledFunctionCallback(Runnable body) {
        var server = RegionScheduler.getServer();
        if (server != null
                && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            publishAndPropagate(new IllegalStateException(
                    "scheduled function timer callback entered off physical Main"));
            return;
        }
        boolean previous = MAIN_SCHEDULED_FUNCTION_CALLBACK.get();
        MAIN_SCHEDULED_FUNCTION_CALLBACK.set(Boolean.TRUE);
        try {
            body.run();
        } finally {
            if (previous) {
                MAIN_SCHEDULED_FUNCTION_CALLBACK.set(Boolean.TRUE);
            } else {
                MAIN_SCHEDULED_FUNCTION_CALLBACK.remove();
            }
        }
    }

    public static boolean inMainScheduledFunctionCallback() {
        return MAIN_SCHEDULED_FUNCTION_CALLBACK.get();
    }

    private static boolean pumpingChunks;

    /** Per-call ceilings of the claim-spin chunk pump ({@link #drainMainChunkServices}). */
    static final int FENCE_PUMP_MAX_TASKS = 256;
    static final long FENCE_PUMP_MAX_NANOS = 2_000_000L;

    /**
     * Services ticket requests and level chunk executors during Main claim spins so a worker parked on a
     * main-serviced chunk load while holding its island claim cannot ABBA-deadlock with Main.
     * Bounded by {@link #FENCE_PUMP_MAX_TASKS}/{@link #FENCE_PUMP_MAX_NANOS}; never pumps
     * {@code MinecraftServer.pollTask}. Server-thread-only because {@code pollTask} runs distance
     * manager updates.
     *
     * @return number of ticket and chunk-executor tasks run
     */
    public static int drainMainChunkServices() {
        var server = RegionScheduler.getServer();
        if (server == null || !server.isSameThread()) return 0;
        SharedTurn.giveWay();
        ModMobTurn.checkStall();
        Object wait = ForeignMainWork.enterWait();
        boolean outer = pumpingChunks;
        pumpingChunks = true;
        try {
            return pumpChunkExecutors(server.getAllLevels(), System.nanoTime());
        } finally {
            pumpingChunks = outer;
            ForeignMainWork.exit(wait);
        }
    }

    /** Bounded round-robin body of {@link #drainMainChunkServices}. */
    static int pumpChunkExecutors(Iterable<ServerLevel> levels, long startNanos) {
        int ran = 0;
        boolean progressed;
        do {
            progressed = RegionScheduler.pollMainTicketRequest();
            if (progressed && (++ran >= FENCE_PUMP_MAX_TASKS
                    || System.nanoTime() - startNanos >= FENCE_PUMP_MAX_NANOS)) return ran;
            for (ServerLevel lvl : levels) {
                if (RegionScheduler.callSuccessBooleanIfHealthy(
                        () -> lvl.getChunkSource().mainThreadProcessor.pollTask())) {
                    progressed = true;
                    if (++ran >= FENCE_PUMP_MAX_TASKS
                            || System.nanoTime() - startNanos >= FENCE_PUMP_MAX_NANOS) {
                        return ran;
                    }
                }
            }
        } while (progressed);
        return ran;
    }

    /** Fail immediately if entered off physical Main before touching Main-confined state. */
    private static void requireMain(String api) {
        var server = RegionScheduler.getServer();
        if (server != null && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            throw new IllegalStateException(api + " entered off physical Main by '"
                    + Thread.currentThread().getName() + "'");
        }
    }

    /** Guarded count for forensics of possibly-corrupt lists; returns -1 on a torn read. */
    private static int safeCount(ArrayList<IslandRegistry.PIsland> list,
                                 IslandRegistry.PIsland p) {
        try {
            int c = 0;
            for (int i = 0, n = list.size(); i < n; i++) {
                if (list.get(i) == p) c++;
            }
            return c;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static int safeGlobalFenceCount(IslandRegistry.PIsland island) {
        GlobalFenceFrame frame = ACTIVE_FENCE;
        return frame == null ? 0 : safeCount(frame.claims, island);
    }

    /** Retained-claim forensics: island identity/gen, claim ledger, list counts (>1 = corruption), holder stack. */
    public static String claimForensics(IslandRegistry.PIsland p) {
        StringBuilder sb = new StringBuilder(640);
        sb.append("island#").append(p.id).append("/gen").append(p.gen)
          .append(" retired=").append(p.retired)
          .append(" waitingOnRoutedCommand=").append(p.waitingOnRoutedCommand)
          .append(" interest[claim=").append(p.claimInterestAnnounced())
          .append(" status=").append(p.statusClaimWanted)
          .append(" mainSync=").append(p.mainSyncWanted)
          .append(" mainTracking=").append(p.mainTrackingWanted).append(']')
          .append(" mainHeldOccurrences=").append(safeCount(MAIN_HELD, p))
          .append(" fenceHeldOccurrences=").append(safeGlobalFenceCount(p))
          .append("\n    ledger: ").append(p.claimReport())
          .append("\n    holder live stack:").append(p.holderLiveStack(14));
        return sb.toString();
    }

    static final LongAdder MAIN_CLAIMS = new LongAdder();

    /** Blocking, batch-aware single-island claim from Main. Pair with {@link #mainRelease}. */
    public static void mainClaim(IslandRegistry.PIsland owner) {
        mainClaim(owner, "mainClaim", null);
    }

    /**
     * {@link #mainClaim(IslandRegistry.PIsland)} from another mod's code, which may hold a lock
     * the island waits for; {@code locks} ends the wait and the caller owns nothing.
     */
    static boolean mainClaim(IslandRegistry.PIsland owner, String site, LockCircle.Watch locks) {
        requireMain("mainClaim");
        CommandState.forbidInMainWindow("blocking mainClaim");
        if (mainHolds(owner) || mainFenceOwns(owner)) {
            // Non-reentrant; callers reachable from a fence pump must inherit via mainFenceOwns.
            throw new IllegalStateException("mainClaim re-entered island#" + owner.id
                    + "/gen" + owner.gen + " already held by Main: " + claimForensics(owner));
        }
        MAIN_CLAIMS.increment();
        owner.announceClaimInterest();
        long spinStart = 0L;
        long waitStart = 0L;
        boolean contended = false;
        int stuck = 0;
        try {
            while (claimWithLinked(owner, true, false) != null) {
                if (!contended) {
                    spinStart = System.nanoTime();
                    waitStart = spinStart;
                    contended = true;
                }
                boolean nested = pumpingChunks || ACTIVE_FENCE != null;
                if (nested && ModMobTurn.borrowClaim(owner)) break;
                if (hasRoutedPending() && (owner.hasRoutedWaiter() || owner.playerOrderPark() != null
                        || RemoteLinks.linked(owner) || !nested && ModMobTurn.waiting(owner))
                        && runnableRoutedQueued(System.nanoTime())) {
                    if (locks == null) drainRoutedBatch();
                    else drainRoutedBatchUntil(System.nanoTime() + LockCircle.Watch.FIRST_NANOS);
                }
                if (!RegionScheduler.poolRunning()) {
                    RegionScheduler.throwWorkerFailureIfAny();
                    publishAndPropagate(new IllegalStateException(
                            "mainClaim found a retained island claim after the worker "
                                    + "pool stopped: " + claimForensics(owner)));
                }
                if (System.nanoTime() - spinStart > 5_000_000_000L) {
                    spinStart = System.nanoTime();
                    LOGGER.error("[async-islands] mainClaim stuck {}x5s — retained-claim forensics: {}",
                            ++stuck, claimForensics(owner));
                    if (owner.retired) {
                        throw new IllegalStateException(
                                "mainClaim targeted retired island#" + owner.id
                                        + "/gen" + owner.gen + ": "
                                        + claimForensics(owner));
                    }
                }
                if (locks != null && locks.closed()) return false;
                drainMainChunkServices();
                LockSupport.parkNanos(20_000L);
            }
        } finally {
            owner.withdrawClaimInterest();
            if (contended) {
                long waited = System.nanoTime() - waitStart;
                if (locks == null) MainFallbackStats.CLAIM_WAITS.record(waited);
                else MainFallbackStats.CLAIM_WAITS.record(site, waited);
            }
        }
        // Release on throw before returning so the caller's try/finally arming cannot leak the claim.
        try {
            RegionScheduler.commitSuccessIfHealthy(() -> {
                if (owner.turnLender == null) owner.noteClaim(site);
                MAIN_HELD.add(owner);
            });
        } catch (Throwable t) {
            Throwable failure = publishFatalPreserving(t);
            failure = releaseMainClaim(owner, failure);
            FailStops.<RuntimeException>rethrow(
                    publishFatalPreserving(failure));
        }
        return true;
    }

    /** Non-blocking Main-scoped claim. Returns false without owning anything if unavailable. */
    public static boolean tryMainClaim(IslandRegistry.PIsland owner) {
        return tryMainClaim(owner, "tryMainClaim");
    }

    /** {@link #tryMainClaim(IslandRegistry.PIsland)} recording {@code site} in the claim ledger. */
    public static boolean tryMainClaim(IslandRegistry.PIsland owner, String site) {
        return tryMainClaim(owner, site, null);
    }

    static boolean tryMainClaim(IslandRegistry.PIsland owner, String site, Consumer<IslandRegistry.PIsland> onBusy) {
        requireMain("tryMainClaim");
        if (owner.retired || mainHolds(owner)) return false;
        var blocker = claimWithLinked(owner, false, onBusy != null);
        if (blocker != null) {
            if (onBusy != null) onBusy.accept(blocker);
            return false;
        }
        MAIN_CLAIMS.increment();
        try {
            RegionScheduler.commitSuccessIfHealthy(() -> {
                owner.noteClaim(site);
                MAIN_HELD.add(owner);
            });
        } catch (Throwable thrown) {
            Throwable failure = publishFatalPreserving(thrown);
            failure = releaseMainClaim(owner, failure);
            FailStops.<RuntimeException>rethrow(publishFatalPreserving(failure));
        }
        return true;
    }

    /** Null on success; otherwise return the blocking island without retaining any claim. */
    private static IslandRegistry.PIsland claimWithLinked(IslandRegistry.PIsland owner, boolean waits, boolean completing) {
        if (!owner.unitClaim.compareAndSet(false, true)) return owner;
        boolean admitted = false;
        try {
            var blocker = RemoteLinks.blocker(owner, waits, completing, other -> mainHolds(other) || mainFenceOwns(other));
            admitted = blocker == null;
            return blocker;
        } finally {
            if (!admitted) owner.releaseClaim();
        }
    }

    /** Exact Main-owned claim; a parked native-service requester lends no authority. */
    public static boolean mainHolds(IslandRegistry.PIsland owner) {
        // Container-window units never lend (routeEntityOrdinal); a lend only covers one island.
        return owner != null && owner.claimHolder == Thread.currentThread()
                && MAIN_HELD.contains(owner);
    }

    /**
     * True when this thread's global frame owns {@code owner} via a physical claim or a
     * still-parked coordinator's loan (also during ACQUIRING for pumped chunk callbacks).
     */
    public static boolean mainFenceOwns(IslandRegistry.PIsland owner) {
        GlobalFenceFrame frame = ACTIVE_FENCE;
        boolean owns = owner != null && frame != null
                && frame.owner == Thread.currentThread()
                && frame.phase != GlobalFencePhase.RELEASING
                && ((owner.claimHolder == Thread.currentThread() && frame.claims.contains(owner))
                    || parkedForFrame(owner, frame));
        if (owns) leaseBelt();
        return owns;
    }

    public static void mainRelease(IslandRegistry.PIsland owner) {
        Throwable failure = releaseMainClaim(owner, null);
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    /** Reentrancy-aware single-island claim; returns true iff this call acquired and must {@link #mainRelease}. */
    public static boolean mainClaimScoped(IslandRegistry.PIsland owner) {
        if (mainHolds(owner) || mainFenceOwns(owner)) {
            return false;
        }
        mainClaim(owner);
        return true;
    }

    /** OFF intent cannot revoke ownership of a still-entered autonomous unit. */
    public static boolean requiresMainFence() {
        for (RegionizedServer runtime : RegionScheduler.publishedLevels()) {
            if (requiresMainFence(runtime)) return true;
        }
        return false;
    }

    static boolean requiresMainFence(RegionizedServer runtime) {
        if (runtime.asyncActive) return true;
        var committedOwners = runtime.arrivalOwnerSnapshot();
        if (committedOwners != null && !committedOwners.isEmpty()) return true;
        for (IslandRegistry.PIsland island : runtime.islandRegistry.identitySnapshot()) {
            if (island.unitClaim.get()) return true;
        }
        return false;
    }

    /** Main thread only. Returns true if this call took the fence; nested HELD callers return false. */
    public static boolean quiesceAllExcept(IslandRegistry.PIsland except) {
        return quiesceAllExcept(except, Long.MAX_VALUE);
    }

    /**
     * Budgeted global fence. A unit that outlasts the budget is waited for unless it waits for a
     * lock of this thread ({@link LockCircle}), in which case everything taken is released and
     * false is returned (callers fail-stop). The routed batch gives up at its deadline and retries.
     */
    public static boolean quiesceAllExcept(IslandRegistry.PIsland except, long spinBudgetNanos) {
        requireMain("quiesceAllExcept");
        CommandState.forbidInMainWindow("all-island fence");
        // Consume before any landing mixin can pump a separate routed drain.
        boolean routedBatch = routedBatchFenceRequest;
        routedBatchFenceRequest = false;
        long deadline = routedBatch || spinBudgetNanos == Long.MAX_VALUE
                ? spinBudgetNanos : System.nanoTime() + spinBudgetNanos;
        GlobalFenceFrame frame = null;
        String seenCircle = null;
        try {
            if (except != null) {
                throw new IllegalArgumentException(
                        "global all-claims fence does not support an excluded island");
            }
            GlobalFenceFrame existing = ACTIVE_FENCE;
            if (existing != null) {
                if (existing.owner == Thread.currentThread()
                        && existing.phase == GlobalFencePhase.HELD && existing.except == except) {
                    return false;
                }
                throw new IllegalStateException(
                        "global fence reentered without an exact HELD owner receipt"
                                + " (phase=" + existing.phase + ")");
            }
            retry:
            while (true) {
                RegionScheduler.throwWorkerFailureIfAny();
                if (routedBatch && fenceBudgetExpired(deadline)) return false;
                ArrayList<RegionizedServer> levels =
                        new ArrayList<>(RegionScheduler.publishedLevels());
                boolean needsClaims = false;
                for (RegionizedServer rs : levels) {
                    if (!requiresMainFence(rs)) continue;
                    if (rs.mainHoldsAllClaims()) {
                        if (!rs.currentThreadHoldsLocalAllClaims()) {
                            throw new IllegalStateException(
                                    "global fence attempted to borrow a foreign/orphaned "
                                            + "all-claims owner for " + rs.level.dimension().identifier());
                        }
                    } else {
                        needsClaims = true;
                    }
                }
                if (!needsClaims) return false;

                frame = new GlobalFenceFrame(Thread.currentThread(), except, routedBatch);
                ACTIVE_FENCE = frame;
                for (RegionizedServer rs : levels) {
                    if (!requiresMainFence(rs) || rs.mainHoldsAllClaims()) continue;
                    frame.intentLevels.add(rs);
                    rs.installGlobalFenceIntent(frame);
                }
                for (int levelIndex = 0; levelIndex < frame.intentLevels.size(); levelIndex++) {
                    RegionizedServer rs = frame.intentLevels.get(levelIndex);
                    for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
                        if (mainHolds(island)) continue;
                        if (island.retired) {
                            throw new IllegalStateException(
                                    "global fence enumerated retired island#" + island.id
                                            + "/gen" + island.gen + ": " + claimForensics(island));
                        }
                        boolean claimed;
                        boolean drainRoutedFirst = false;
                        boolean returnFrame = false;
                        island.announceClaimInterest();
                        try {
                            long spinStarted = System.nanoTime();
                            int stuck = 0;
                            while (!(claimed = island.unitClaim.compareAndSet(false, true))
                                    && !commandWaiterParkedForGlobalFence(rs, island, frame)) {
                                if (!RegionScheduler.poolRunning()) {
                                    RegionScheduler.throwWorkerFailureIfAny();
                                    throw new IllegalStateException(
                                            "global fence found a retained island claim after the worker pool stopped: "
                                                    + claimForensics(island));
                                }
                                if (!frame.routedBatch && island.hasRoutedWaiter()
                                        && hasRoutedPending()) {
                                    // Mid-unit routed parks only lend to the routed batch's own fence;
                                    // release this frame and drain the routed batch first.
                                    drainRoutedFirst = true;
                                    break;
                                }
                                if (frame.returnRequested) {
                                    returnFrame = true;
                                    break;
                                }
                                if (fenceBudgetExpired(deadline)) {
                                    if (frame.routedBatch) return releaseExpiredFence(frame);
                                    String circle = LockCircle.throughCurrentThread();
                                    if (circle != null && circle.equals(seenCircle)) {
                                        LOGGER.error("[async-islands] fence can never be taken: {}; {}",
                                                circle, claimForensics(island));
                                        return releaseExpiredFence(frame);
                                    }
                                    seenCircle = circle;
                                    deadline = System.nanoTime() + (circle != null ? CIRCLE_CONFIRM_NANOS
                                            : Math.max(spinBudgetNanos, CIRCLE_CONFIRM_NANOS));
                                }
                                if (System.nanoTime() - spinStarted > 5_000_000_000L) {
                                    spinStarted = System.nanoTime();
                                    LOGGER.error("[async-islands] fence stuck {}x5s (L={}) — retained-claim forensics: {}",
                                            ++stuck, island.logicalTick, claimForensics(island));
                                    if (island.retired) {
                                        throw new IllegalStateException(
                                                "global fence waited on retired island#" + island.id
                                                        + "/gen" + island.gen + ": " + claimForensics(island));
                                    }
                                }
                                drainMainChunkServices();
                                RegionScheduler.throwWorkerFailureIfAny();
                                LockSupport.parkNanos(20_000L);
                            }
                        } finally {
                            island.withdrawClaimInterest();
                        }
                        if (returnFrame) {
                            GlobalFenceFrame returned = frame;
                            frame = null;
                            Throwable cleanup = releaseGlobalFenceFrame(returned, null);
                            if (cleanup != null) FailStops.<RuntimeException>rethrow(cleanup);
                            RegionScheduler.commitSuccessIfHealthy(() -> {});
                            LockSupport.parkNanos(200_000L);
                            continue retry;
                        }
                        if (drainRoutedFirst) {
                            GlobalFenceFrame released = frame;
                            frame = null;
                            Throwable cleanup = releaseGlobalFenceFrame(released, null);
                            if (cleanup != null) FailStops.<RuntimeException>rethrow(cleanup);
                            RegionScheduler.commitSuccessIfHealthy(() -> {});
                            if (deadline != Long.MAX_VALUE) {
                                drainRoutedBatchUntil(deadline);
                                if (fenceBudgetExpired(deadline)) {
                                    String circle = LockCircle.throughCurrentThread();
                                    if (circle != null && circle.equals(seenCircle)) return false;
                                    seenCircle = circle;
                                    deadline = System.nanoTime() + (circle != null ? CIRCLE_CONFIRM_NANOS
                                            : Math.max(spinBudgetNanos, CIRCLE_CONFIRM_NANOS));
                                }
                                continue retry;
                            }
                            drainRoutedBatch();
                            // Deferred bodies stay queued across one drain; keep draining while
                            // this frame is released so the islands they wait on can advance.
                            while (island.hasRoutedWaiter() && hasRoutedPending()
                                    && RegionScheduler.poolRunning()) {
                                RegionScheduler.throwWorkerFailureIfAny();
                                drainMainChunkServices();
                                LockSupport.parkNanos(20_000L);
                                drainRoutedBatch();
                            }
                            MainFallbackStats.FENCES.increment("retry after a parked routed body");
                            continue retry;
                        }
                        if (claimed) {
                            try {
                                island.noteClaim("fence");
                                frame.claims.add(island);
                            } catch (Throwable publicationFailure) {
                                Throwable failure = publishFatalPreserving(publicationFailure);
                                try {
                                    island.clearClaim();
                                } catch (Throwable cleanup) {
                                    failure = publishFatalPreserving(FailStops.mergeFailure(failure, cleanup));
                                }
                                try {
                                    island.releaseClaim();
                                } catch (Throwable cleanup) {
                                    failure = publishFatalPreserving(FailStops.mergeFailure(failure, cleanup));
                                }
                                FailStops.<RuntimeException>rethrow(failure);
                            }
                        }
                    }
                    frame.ownedLevels.add(rs);
                    rs.publishGlobalAllClaimsOwnership(frame);
                }
                if (routedBatch && fenceBudgetExpired(deadline)) return releaseExpiredFence(frame);
                GlobalFenceFrame acquiredFrame = frame;
                RegionScheduler.commitSuccessIfHealthy(
                        () -> acquiredFrame.phase = GlobalFencePhase.HELD);
                if (ClockTrace.ENABLED) ClockTrace.fence("held");
                acquiredFrame.heldNanos = System.nanoTime();
                acquiredFrame.ledgerCaller = MainFallbackStats.FENCE_WAITS.record(
                        acquiredFrame.heldNanos - acquiredFrame.createdNanos);
                return true;
            }
        } catch (Throwable primary) {
            Throwable failure = frame == null
                    ? publishFatalPreserving(primary) : releaseGlobalFenceFrame(frame, primary);
            try {
                RegionScheduler.publishFatalFailure(failure);
            } catch (Throwable publicationFailure) {
                failure = FailStops.mergeFailure(failure, publicationFailure);
            }
            RegionScheduler.throwWorkerFailureIfAny();
            FailStops.<RuntimeException>rethrow(failure);
            return false;
        }
    }

    /** Interval between the two readings that confirm a {@link LockCircle}. */
    private static final long CIRCLE_CONFIRM_NANOS = 500_000_000L;

    private static boolean fenceBudgetExpired(long deadline) {
        return deadline != Long.MAX_VALUE && System.nanoTime() - deadline >= 0L;
    }

    private static boolean releaseExpiredFence(GlobalFenceFrame frame) {
        Throwable cleanup = releaseGlobalFenceFrame(frame, null);
        if (cleanup != null) FailStops.<RuntimeException>rethrow(cleanup);
        RegionScheduler.commitSuccessIfHealthy(() -> {});
        MainFallbackStats.FENCE_WAITS.record(
                MainFallbackStats.currentCallerKey() + MainFallbackStats.BUDGET_EXPIRED,
                System.nanoTime() - frame.createdNanos);
        return false;
    }

    /** {@link #runConsoleCommands} inside vanilla's console-command drain; elsewhere {@code commands}. */
    public static Runnable consoleCommandsUnderOneFence(Object server, Runnable commands) {
        return () -> {
            if (ConsoleCommandFenceScope.inDedicatedConsoleInputs(server)) runConsoleCommands(commands);
            else commands.run();
        };
    }

    /** Runs all console commands of one tick under a single fence (matches vanilla: no tick between them). */
    private static void runConsoleCommands(Runnable commands) {
        if (!requiresMainFence() || fenceWindowHeld() || !quiesceAllExcept(null)) {
            commands.run(); // Each command still takes the fence that it needs.
            return;
        }
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        Throwable failure = null;
        try {
            settleHandedOver();
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(commands));
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        releaseAllExceptAndPropagate(failure);
        outcome.get();
    }

    /**
     * Applies island-deferred Main work (Nether crossings, pearl landings, stats, advancements, chunk tickets)
     * before a fenced console command or function at a clean Main point.
     */
    public static void settleHandedOver() {
        requireMain("settleHandedOver");
        if (!fenceWindowHeld()) return;
        NetherPortalPlayerAccess.drainMetadata();
        RegionScheduler.runSuccessBodyIfHealthy(RegionScheduler::drainMainSafeNow);
        AdvancementBuffer.applyDeferred();
        // A routed command can borrow a claim from a unit that precedes Main's chunk phase.
        if (!inRoutedBatch()) RegionScheduler.settleDeferredVisibility();
    }

    /** True while a published global frame is only intent (not HELD). */
    public static boolean globalFenceTransitionInProgress() {
        GlobalFenceFrame frame = ACTIVE_FENCE;
        return frame != null && frame.phase != GlobalFencePhase.HELD;
    }

    /** Exact-thread reentrancy signal; intent and foreign HELD frames return false. */
    public static boolean fenceWindowHeld() {
        GlobalFenceFrame frame = ACTIVE_FENCE;
        if (frame != null) {
            boolean held = frame.owner == Thread.currentThread()
                    && frame.phase == GlobalFencePhase.HELD;
            if (held) leaseBelt();
            return held;
        }
        boolean any = false;
        for (RegionizedServer rs : RegionScheduler.publishedLevels()) {
            if (!requiresMainFence(rs)) continue;
            if (!rs.currentThreadHoldsLocalAllClaims()) return false;
            any = true;
        }
        return any;
    }

    private static Throwable publishFatalPreserving(Throwable primary) {
        return RegionScheduler.publishFatalAndSelectWinner(primary);
    }

    private static Throwable releaseMainClaim(IslandRegistry.PIsland owner,
                                               Throwable primary) {
        Throwable failure = primary;
        if (failure == null) {
            try {
                MainPacketBlockCorrections.beforeRelease(owner);
            } catch (Throwable publication) {
                failure = publishFatalPreserving(publication);
            }
        }
        try {
            MAIN_HELD.remove(owner);
        } catch (Throwable cleanup) {
            failure = publishFatalPreserving(FailStops.mergeFailure(failure, cleanup));
        }
        if (owner.turnLender != null) {
            ModMobTurn.returnClaim(owner);
            return failure;
        }
        try {
            owner.clearClaim();
        } catch (Throwable cleanup) {
            failure = publishFatalPreserving(FailStops.mergeFailure(failure, cleanup));
        }
        try {
            owner.releaseClaim();
        } catch (Throwable cleanup) {
            failure = publishFatalPreserving(FailStops.mergeFailure(failure, cleanup));
        }
        if (failure == null) {
            try {
                TemporalControl.PACER.claimReleased(owner);
            } catch (Throwable cleanup) {
                failure = publishFatalPreserving(cleanup);
            }
        }
        return failure;
    }

    /**
     * Exhaustively releases one frame: revokes skip-claim ownership before releasing physical
     * claims, and clears acquisition intent only after all claims are free.
     */
    private static Throwable releaseGlobalFenceFrame(GlobalFenceFrame frame,
                                                       Throwable primary) {
        Throwable failure = primary != null && RegionScheduler.isActive()
                ? RegionScheduler.publishFatalAndSelectWinner(primary)
                : primary;
        if (frame == null) return failure;
        if (frame.owner != Thread.currentThread()) {
            return publishFatalPreserving(FailStops.mergeFailure(failure,
                    new IllegalStateException(
                            "global fence cleanup entered on a non-owner thread")));
        }

        GlobalFenceFrame active = ACTIVE_FENCE;
        if (active != frame) {
            // A bounded timeout can already have cleaned up before observing peer W in the cut.
            if (frame.phase == GlobalFencePhase.RELEASING
                    && frame.claims.isEmpty()
                    && frame.intentLevels.isEmpty()
                    && frame.ownedLevels.isEmpty()) {
                return failure;
            }
            return publishFatalPreserving(FailStops.mergeFailure(failure,
                    new IllegalStateException(
                            "global fence cleanup lost its active frame identity")));
        }

        boolean wasHeld = frame.phase == GlobalFencePhase.HELD;
        if (wasHeld && failure == null) {
            try {
                MainPacketBlockCorrections.beforeRelease(null);
            } catch (Throwable publication) {
                failure = publishFatalPreserving(publication);
            }
        }
        frame.phase = GlobalFencePhase.RELEASING;
        if (wasHeld && frame.ledgerCaller != null) {
            try {
                MainFallbackStats.FENCE_WAITS.recordHold(
                        frame.ledgerCaller, System.nanoTime() - frame.heldNanos);
            } catch (Throwable cleanup) {
                failure = publishFatalPreserving(FailStops.mergeFailure(failure, cleanup));
            }
        }

        int ownedCount = frame.ownedLevels.size();
        for (int i = 0; i < ownedCount; i++) {
            RegionizedServer runtime;
            try {
                runtime = frame.ownedLevels.get(i);
            } catch (Throwable cleanup) {
                failure = publishFatalPreserving(
                        FailStops.mergeFailure(failure, cleanup));
                continue;
            }
            try {
                runtime.clearGlobalAllClaimsOwnership(frame);
            } catch (Throwable cleanup) {
                failure = publishFatalPreserving(
                        FailStops.mergeFailure(failure, cleanup));
            }
        }
        try {
            frame.ownedLevels.clear();
        } catch (Throwable cleanup) {
            failure = publishFatalPreserving(FailStops.mergeFailure(failure, cleanup));
        }

        int claimCount = frame.claims.size();
        for (int i = 0; i < claimCount; i++) {
            IslandRegistry.PIsland island;
            try {
                island = frame.claims.get(i);
            } catch (Throwable cleanup) {
                failure = publishFatalPreserving(
                        FailStops.mergeFailure(failure, cleanup));
                continue;
            }
            try {
                island.clearClaim();
            } catch (Throwable cleanup) {
                failure = publishFatalPreserving(
                        FailStops.mergeFailure(failure, cleanup));
            }
            try {
                island.releaseClaim();
            } catch (Throwable cleanup) {
                failure = publishFatalPreserving(
                        FailStops.mergeFailure(failure, cleanup));
            }
        }
        try {
            frame.claims.clear();
        } catch (Throwable cleanup) {
            failure = publishFatalPreserving(FailStops.mergeFailure(failure, cleanup));
        }

        int intentCount = frame.intentLevels.size();
        for (int i = 0; i < intentCount; i++) {
            RegionizedServer runtime;
            try {
                runtime = frame.intentLevels.get(i);
            } catch (Throwable cleanup) {
                failure = publishFatalPreserving(
                        FailStops.mergeFailure(failure, cleanup));
                continue;
            }
            try {
                runtime.clearGlobalFenceIntent(frame);
            } catch (Throwable cleanup) {
                failure = publishFatalPreserving(
                        FailStops.mergeFailure(failure, cleanup));
            }
        }
        try {
            frame.intentLevels.clear();
        } catch (Throwable cleanup) {
            failure = publishFatalPreserving(FailStops.mergeFailure(failure, cleanup));
        }

        if (ACTIVE_FENCE == frame) {
            ACTIVE_FENCE = null;
            if (ClockTrace.ENABLED) ClockTrace.fence("released");
        } else {
            failure = publishFatalPreserving(FailStops.mergeFailure(failure,
                    new IllegalStateException(
                            "global fence cleanup encountered a replaced active frame")));
        }
        return failure;
    }

    /** Release the currently-held global frame, if any. */
    public static Throwable releaseAllExcept(Throwable primary) {
        GlobalFenceFrame frame = ACTIVE_FENCE;
        if (frame == null) {
            return primary != null && RegionScheduler.isActive()
                    ? RegionScheduler.publishFatalAndSelectWinner(primary)
                    : primary;
        }
        return releaseGlobalFenceFrame(frame, primary);
    }

    public static void releaseAllExcept() {
        Throwable failure = releaseAllExcept(null);
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Publish primary to the generation gate and rethrow first-wins. */
    public static void publishAndPropagate(Throwable primary) {
        if (primary == null) throw new NullPointerException("primary");
        Throwable failure = publishFatalPreserving(primary);
        RegionScheduler.throwWorkerFailureIfAny();
        FailStops.<RuntimeException>rethrow(failure);
    }

    /** Terminal fence exit: exhausts cleanup, checks the healthy cut, and rethrows first-wins failure. */
    public static void releaseAllExceptAndPropagate(Throwable primary) {
        Throwable failure = releaseAllExcept(primary);
        if (failure == null) {
            try {
                // Claim release is mandatory cleanup, not a success edge: check peer W.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = publishFatalPreserving(peerFailure);
            }
        }
        if (failure != null) publishAndPropagate(failure);
    }
}
