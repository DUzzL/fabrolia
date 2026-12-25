package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.axalotl.fabrolia.common.compat.SharedTurn;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BaseCommandBlock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * A8 — island command execution (docs/ASYNC-ISLANDS.md §12; vanilla redstone
 * and vanilla command semantics are the sole source of truth).
 *
 * <p>Model: every command execution is ONE logical invocation with
 * exactly-once semantics, with two execution shapes:
 *
 * <ul>
 *   <li><b>island-local</b> — the command is PROVEN to read and write only
 *       state owned by the source island (allowlisted root, no selectors,
 *       every coordinate resolves into the island's cells). It executes
 *       INLINE on the island thread, at the island's cadence, reading the
 *       island's logical clock. One shard, on the owner.</li>
 *   <li><b>routed</b> — everything else (selectors, cross-island or
 *       unresolvable coordinates, unknown roots, functions, modded commands).
 *       It executes exactly once on the SERVER thread under the routed batch's
 *       global fence. The source coordinator lends its claims while parked.
 *       One shard, on the serialized global domain; the source island's
 *       chain blocks until the result is known, so conditional chains,
 *       success counts and comparator outputs keep exact vanilla values.
 *       The synchronization is localized in time (one command) and never
 *       an ongoing server-wide barrier.</li>
 * </ul>
 *
 * <p>The {@link Invocation} ledger admits exactly one execution per routed
 * command. Selector commands retain vanilla's complete command-block envelope.
 *
 * <p>Main-context commands (console, players, datapack functions, RCON,
 * command-block minecarts on the main-sync lane) are fenced by the same
 * quiesce (CommandsMixin / ServerFunctionManagerMixin): with async islands
 * live they can no longer write into an in-flight island.
 */
public final class IslandCommands {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-A8");

    static {
        SyncItemPickup.borrowGuardsWhen(FabroliaLocks::mainRunsForIsland);
    }

    private IslandCommands() {}

    // ------------------------------------------------------------------
    // Invocation identity and exactly-once routed execution ledger
    // ------------------------------------------------------------------

    private static final AtomicLong NEXT_INVOCATION_ID = new AtomicLong(1);

    /** What a call of another mod needs around it, see {@link #routeModCall}. */
    enum ModCall {
        /** Nothing: the call is complete in itself. */
        ALONE,
        /**
         * The island is about to look at something that another island ticks. Main holds all islands until the
         * change that the look may lead to.
         */
        LOOK,
        /** That change. It runs only while Main still holds, because a new wait would make the look older. */
        SEEN
    }

    /** One logical command invocation. Identity is final; state is volatile.
     *  Exactly one execution is admitted per invocation. */
    public static final class Invocation {
        public final long id = NEXT_INVOCATION_ID.getAndIncrement();
        public final String sourceKind;         // "command_block" | "function" | "island_task"
        public final long sourceIslandId;       // -1 = global context
        public final String command;
        public volatile byte state;
        public volatile int result;
        public volatile Throwable failure;
        /** FIX11 c4 (C), Main only: nanoTime of this body's first deferral (0 = never deferred). */
        long deferSince;
        /** FIX11 c4 (C): 0 unknown, 1 the command can observe a player, 2 it cannot. */
        volatile byte observesPlayers;
        /** FIX11 c4 (C): 0 unknown, 1 the command can move or kill a player, 2 it cannot. */
        volatile byte movesPlayers;
        /**
         * FIX11 item 4: a ridden-tree body ({@link #routeEntityOrdinal}) that Main may run under
         * its parked island's lent claim alone ({@link #runLentRiddenBodies}). Written before the
         * body is queued, never changed after.
         */
        volatile boolean riddenLend;
        /**
         * Fence B1: a command-block body of plain {@code tellraw @a} text
         * ({@link PlayerObservation#plainBroadcast}) that Main may run under its parked island's
         * lent claim, as a ridden-tree body ({@link #runLentRiddenBodies}). Written before the body
         * is queued, never changed after.
         */
        volatile boolean broadcastLend;
        /** Fence B1, Main, before the lend: the block still holds the routed command text. */
        volatile BooleanSupplier lendGuard;
        /**
         * FIX11 item 4: the lend handshake of this receipt ({@link #LEND_OPEN} until Main lends it or
         * its coordinator leaves the park). Main moves it OPEN to LENT before it touches the claim
         * ledger and to RETURNED after the hand-back; a coordinator that leaves its park moves it
         * OPEN to CLOSED, or, when Main won, waits until RETURNED ({@link #closeLend}).
         */
        final java.util.concurrent.atomic.AtomicInteger lend = new java.util.concurrent.atomic.AtomicInteger();
        /**
         * A call of another mod ({@link #routeModCall}): its parked coordinator takes the call back
         * when a thread that Main needs waits for a lock of the coordinator ({@link LockCircle}).
         * Written before the body is queued, never changed after.
         */
        boolean returnable;
        /** Null for everything but a call of another mod. Written before the body is queued, never changed after. */
        ModCall modCall;
        /**
         * A {@link ModCall#LOOK}, or a call close behind the island's last one: Main keeps its fence for the next
         * ones ({@link #leaseCandidate}). Written before the body is queued, never changed after.
         */
        boolean wantsLease;
        /** The coordinator went on without this body; Main only completes the receipt. */
        private boolean takenBack;

        Invocation(String sourceKind, long islandId, String command) {
            this.sourceKind = sourceKind;
            this.sourceIslandId = islandId;
            this.command = command;
        }

        /** Main, as it enters the body: false when the coordinator took the call back. */
        private synchronized boolean enter() {
            state = 1;
            return !takenBack;
        }

        /** The parked coordinator: false once Main entered the body. */
        private synchronized boolean takeBack() {
            if (state != 0) return false;
            takenBack = true;
            return true;
        }
    }

    // ---- diagnostics (read by /fabrolia regions cmdstats) ----
    public static final LongAdder LOCAL_INLINE = new LongAdder();
    public static final LongAdder ROUTED_GLOBAL = new LongAdder();
    public static final LongAdder MAIN_FENCED = new LongAdder();
    public static final LongAdder FUNCTION_FENCED = new LongAdder();
    /** One fence taken around a TimerQueue tick with ≥2 due function callbacks. */
    public static final LongAdder SCHEDULED_WINDOWS = new LongAdder();
    static final LongAdder ROUTE_WAIT_NANOS = new LongAdder();
    static final LongAdder QUIESCE_NANOS = new LongAdder();
    /** Routed bodies executed by a batch (any caller); the landing gate counts its own share. */
    static final LongAdder BATCH_EXECUTED = new LongAdder();
    public static final LongAdder LOCAL_FN_INLINE = new LongAdder();
    public static final LongAdder TICK_FN_ISLAND_DISPATCH = new LongAdder();
    /** Calls of other mods that a parked coordinator took back ({@link #routeModCall}). */
    static final LongAdder MOD_CALLS_TAKEN_BACK = new LongAdder();
    /** Exactly-once proof counter: a second execution attempt for the same
     *  invocation must stay zero. */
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

    // ------------------------------------------------------------------
    // Classification — island-local proof
    // ------------------------------------------------------------------

    /** Roots whose effects are fully described by their coordinate arguments
     *  (no selectors, no global state). Everything else routes. */
    private static boolean isLocalRoot(String root) {
        return switch (root) {
            // clone's translated destination is not bounded by its three
            // coordinate arguments. Without a full footprint proof it routes.
            case "setblock", "fill", "summon", "data" -> true;
            default -> false;
        };
    }

    /**
     * True when {@code cmd} is PROVEN island-local for an island execution
     * context: allowlisted root, no selector anywhere, and every coordinate
     * triple the root's grammar defines resolves (absolutes and ~relatives
     * against the source position) into a region owned by {@code d}.
     * Any parse doubt returns false — the routed path is always correct.
     */
    static boolean isIslandLocal(String cmd, BlockPos src, RegionizedServer rs, EpochDomain d) {
        if (cmd.indexOf('@') >= 0) {
            return false;   // selectors reach arbitrary owners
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
                    // "summon <type>" = at source (local); with coords, prove them.
                    if (tok.length <= 2) return true;
                    return tok.length >= 5 && tripleLocal(tok, 2, src, rs, d);
                case "data":
                    // only block targets are provable: data <get|merge|modify|remove> block x y z ...
                    if (tok.length >= 6 && "block".equals(tok[2]) && dataReadsOnlyTarget(tok)) {
                        return tripleLocal(tok, 3, src, rs, d);
                    }
                    return false;
                default:
                    return false;
            }
        } catch (RuntimeException e) {
            return false;   // any grammar surprise → routed path
        }
    }

    /**
     * A {@code data} line whose only world access is its target block. Source
     * arguments after the target ({@code from}/{@code string} block, entity or
     * storage, and 26.3's {@code compute} with its own block/entity context) read
     * outside the proven triple. Any such keyword anywhere in the tail routes,
     * including one inside a literal value: false routing is always correct.
     */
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

    /** Runtime validation of a load-time locality proof against THIS call's
     *  source island: REL bodies need source±radius inside the island's
     *  cells; ABS bodies need their box owned by this island. */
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

    /** "function ns:path" (no macro args, no selectors) → the id token; else null. */
    private static String localFunctionId(String cmd) {
        String t = cmd.startsWith("/") ? cmd.substring(1) : cmd;
        String[] tok = t.trim().split("\\s+");
        if (tok.length != 2 || !"function".equals(tok[0])) return null;
        return tok[1].indexOf('#') < 0 ? tok[1] : null; // tags route (multi-fn)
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

    /** ~[offset] and plain absolutes; '^' (rotation-local) is not resolved
     *  here — NaN routes it. */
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

    // ------------------------------------------------------------------
    // Execution paths
    // ------------------------------------------------------------------

    /**
     * A command block executing from ITS island coordinator. Island-local →
     * inline (the caller is the owner thread; the vanilla body runs here, at
     * island cadence, on island time). Otherwise → exactly one execution on
      * the server thread under the routed batch's all-island fence; this island's
     * chain parks until the vanilla boolean result is known,
     * preserving conditional-chain and comparator semantics exactly.
     */
    public static boolean routeCommandBlock(BaseCommandBlock block, ServerLevel level, BooleanSupplier original) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) {
            return RegionScheduler.callSuccessBooleanIfHealthy(original);
        }
        RegionizedServer rs = RegionScheduler.publishedForLevel(level);
        if (rs == null || !requiresMainFence(rs)) {
            return RegionScheduler.callSuccessBooleanIfHealthy(original);
        }
        // Even the local proof below covers a whole island, not one helper's region.
        // Check before executing any part of the envelope or publishing a routed receipt.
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
        // Design 12: a command whose whole footprint is command state (fake-player scores,
        // command storage, named random sequences) plus blocks of this island runs inline under
        // the command-state write lock instead of the routed park and all-island fence.
        if (CommandState.ENABLED) {
            Boolean stateResult = CommandState.tryIslandInline(command, sourcePos, rs, d, proven);
            if (stateResult != null) return stateResult;
        }
        // A bounded kill or teleport of non-living entities in this island's core cells (also under
        // execute positioned / if|unless block) runs inline: the proof and the run-time selection
        // check are in EntityCommandProof.
        Boolean entityResult = EntityCommandProof.tryInline(command, sourceStack, level, rs, owner, proven);
        if (entityResult != null) return entityResult;
        // Phase 3 (metadata-gated): a /function whose registered scope PROVES
        // island-locality (and needs no runtime validation) executes inline on
        // the owner — the whole compiled/interpreted body at island cadence on
        // island time. No metadata (Scope.UNKNOWN) or any dynamic-behavior
        // flag → the fenced routed path below (safe compatibility path).
        String fnId = localFunctionId(command);
        if (fnId != null) {
            net.minecraft.resources.Identifier ident =
                    net.minecraft.resources.Identifier.tryParse(fnId);
            if (ident != null) {
                // The callback holds FunctionAnalyzer's fair read lease across
                // both proof and exact vanilla execution. A reload writer
                // therefore cannot replace the function between those edges.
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
        // Keep the complete BaseCommandBlock.performCommand envelope on Main.
        // Sharding its command text here bypasses the enable-command-block
        // gate, success callback and lastExecution update, and substitutes a
        // command result for the boolean controlling unconditional chains.
        // Routed: one shard, exactly once, on the serialized main batch. The
        // body reads this island's clock for vanilla's once-per-tick guard
        // (lastExecution) and `time query gametime`; see routeAndPark.
        Invocation inv = new Invocation("command_block", owner.id, command);
        // Fence B1: a plain message to every player runs on Main under this island's claim alone,
        // lent by the parked coordinator, instead of the all-island fence (runLentRiddenBodies).
        // It reads Main's player list and each player's chat setting (as the worker broadcasts do)
        // and writes the players' connections and this block.
        // A unit that holds a copper container window takes the fence, as for a ridden tree.
        // Deliberate timing deviation: other islands keep ticking, so the message can reach a
        // player between the packets of another island's tick (under the fence it landed
        // between whole island ticks). Every player still gets each such message once, and
        // messages that Main runs (lent or fenced) reach every player in the order Main ran them.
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

    /** Only this coordinator can stop all work under the source unit claim by parking.
     * In particular a dependency pump may have no current region while groups still run. */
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

    /**
     * An island coordinator (holding its unit claim) hands one body to the
     * serialized Main routed batch and parks until it completed: exactly one
     * execution on physical Main under the all-island fence (this island is
     * stable through its exact park acknowledgement). Used by the function
     * head's escalate-on-match lines.
     */
    static boolean routeFencedIslandBody(RegionizedServer rs, IslandRegistry.PIsland owner,
                                         String label, BooleanSupplier body) {
        if (owner == null || exclusiveCoordinatorIsland(rs.level) != owner) {
            throw new IllegalStateException(label + " requires its exclusive island coordinator");
        }
        Invocation inv = new Invocation("function", owner.id, label);
        return routeAndPark(rs, owner, inv, body, "routed function line");
    }

    /**
     * As {@link #routeFencedIslandBody}, for a call of another mod ({@link IslandMainCall}). Such a
     * call is no command of the tick's command phase, so it stands outside the player order, like a
     * ridden tree. The coordinator may hold locks of the mod or of vanilla around the call. A thread
     * that waits for one of them can keep Main from running the body for good; the coordinator then
     * takes the call back and goes on.
     *
     * @return false when the call was taken back, or for a {@link ModCall#SEEN} that Main no longer holds for:
     *         {@code body} did not run and never will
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
     * FIX11 26.4 (diagnosis from GitHub pull request #4): the vanilla tick of an entity tree that
     * carries a Main-owned player, run on Main at the tree's own place in its island's serial entity
     * pass. The coordinator parks at the visit, as for a routed function line, so the tree still
     * ticks before the island's later entities and its block entities (moving pistons) of the same
     * tick. The body runs inside this island's fence lease when one is open; otherwise Main runs
     * it under this island's claim alone, lent by the parked coordinator (FIX11 item 4,
     * {@link #runLentRiddenBodies}); where Main cannot lend (it holds a claim or a fence, or
     * {@code -Dfabrolia.riddenLend=false}) it runs under the all-island fence of the routed batch.
     *
     * <p>The body is classed like the tree's MAIN_SYNC tick it replaces: outside the player order
     * ({@link PlayerTickOrder}), so the island does not become an observer and the body is not
     * deferred behind other islands' player ticks.
     */
    static boolean routeEntityOrdinal(RegionizedServer rs, IslandRegistry.PIsland owner,
                                      BooleanSupplier body) {
        if (owner == null || exclusiveCoordinatorIsland(rs.level) != owner) {
            throw new IllegalStateException("routed entity tick requires its exclusive island coordinator");
        }
        Invocation inv = new Invocation("entity_tick", owner.id, "ridden tree");
        inv.observesPlayers = 2;
        inv.movesPlayers = 2;
        // A unit that reserved other islands for a copper container window keeps their claims on
        // this coordinator. A lend names Main as this island's claim holder, so a fence or claim
        // Main nests inside the body could not see those islands as parked with it. Such a unit
        // takes the routed batch's fence, which borrows the whole window from the parked
        // coordinator.
        boolean window = RIDDEN_LEND && holdsContainerWindow(rs, owner);
        if (window) RIDDEN_LEND_WINDOW.increment();
        inv.riddenLend = RIDDEN_LEND && !window;
        return routeAndPark(rs, owner, inv, () -> {
            noteRiddenFrame(owner);
            return body.getAsBoolean();
        }, "routed entity tick");
    }

    /**
     * FIX11 item 4: a ridden-tree body runs under its parked island's claim alone, lent to Main,
     * instead of under the all-island fence (on by default; {@code false} = c2/c3's fence path).
     * Fence B1: the same switch covers plain {@code tellraw @a} bodies ({@link Invocation#broadcastLend}).
     */
    static final boolean RIDDEN_LEND =
            !"false".equalsIgnoreCase(System.getProperty("fabrolia.riddenLend", "true"));
    /** FIX11 item 4: states of {@link Invocation#lend}. */
    static final int LEND_OPEN = 0, LEND_LENT = 1, LEND_RETURNED = 2, LEND_CLOSED = 3;
    /** FIX11 item 4: ridden-tree bodies run under a lent island claim. */
    static final LongAdder RIDDEN_LENT = new LongAdder();
    /** Fence B1: plain {@code tellraw @a} bodies run under a lent island claim. */
    static final LongAdder BROADCAST_LENT = new LongAdder();
    /** Fence B1: lendable broadcasts left to the fence because their block's command changed. */
    static final LongAdder BROADCAST_LEND_CHANGED = new LongAdder();
    /** FIX11 item 4: drains that left lendable bodies to the fence (Main held a fence, a lease or a claim). */
    static final LongAdder RIDDEN_LEND_FENCED = new LongAdder();
    static final LongAdder RIDDEN_LEND_LEASED = new LongAdder();
    static final LongAdder RIDDEN_LEND_HELD = new LongAdder();
    /** Ridden-tree bodies left to the fence because their unit held a copper container window. */
    static final LongAdder RIDDEN_LEND_WINDOW = new LongAdder();

    /** The running unit of {@code source} reserved another island for a copper container window. */
    private static boolean holdsContainerWindow(RegionizedServer rs, IslandRegistry.PIsland source) {
        var islands = rs.islandRegistry.identitySnapshot();
        for (int i = 0, n = islands.size(); i < n; i++) {
            if (islands.get(i).containerClaimSource == source) return true;
        }
        return false;
    }

    /** FIX11 item 4: coordinators that waited for Main's hand-back of a lent claim while unwinding. */
    static final LongAdder RIDDEN_LEND_UNWIND_WAITS = new LongAdder();
    /** FIX11 item 4: Main's time in lent bodies (claim hand-over to hand-back). */
    static final LongAdder RIDDEN_LEND_NANOS = new LongAdder();

    /** FIX11 26.4: ridden-tree bodies served inside a fence lease of their island. */
    static final LongAdder RIDDEN_LEASED = new LongAdder();
    /** FIX11 26.4: distinct global fence frames in which ridden-tree bodies ran. */
    static final LongAdder RIDDEN_FRAMES = new LongAdder();
    /** Main-confined: the frame of the last ridden-tree body. */
    private static GlobalFenceFrame lastRiddenFrame;

    /** Main, at the start of a ridden-tree body: counts its frame once and its lease use. */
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
        // The body may need the turn, and so may an island that Main's fence waits for.
        int turn = SharedTurn.pause();
        try {
            return parkForMain(rs, owner, inv, body, lane);
        } finally {
            SharedTurn.resume(turn);
        }
    }

    private static boolean parkForMain(RegionizedServer rs, IslandRegistry.PIsland owner,
                                       Invocation inv, BooleanSupplier body, String lane) {
        // FIX11 c2 (B1): a command-block run's write hold ends before this island parks for Main.
        CommandState.beforeIslandPark();
        // Design 12 p3: inside this island's own fence lease Main runs the body at once,
        // without a new all-island fence. A closed or absent lease falls through to the
        // queued path below.
        // FIX11 c4 (C): a routed body that can observe a player makes this island an observer
        // (also outside a command-block run); it takes no lease while players are behind.
        PlayerTickOrder.noteRouted(owner, inv);
        LockCircle.Watch locks = inv.returnable ? new LockCircle.Watch() : null;
        Lease lease = LEASE;
        if (lease != null && lease.owner == owner
                && !PlayerTickOrder.mustWaitForPlayers(inv, IslandClock.contextTime())) {
            Boolean leased = submitToLease(lease, owner, inv, body, lane, locks);
            if (leased != null) return leased;
        }
        if (inv.modCall == ModCall.SEEN) return false;
        RoutedResult fut = new RoutedResult();
        // The island tick this body belongs to: exactly what an inline body of
        // this coordinator reads from getGameTime (unitGameTime = L+1). Main
        // binds it around the body (IslandClock.callWithRoutedOwnerTime), so
        // vanilla's per-tick command-block guard dedupes per ISLAND tick and
        // `time query gametime` answers L. Keying them on W on Main dropped
        // every second execution whenever Main drained two island ticks of
        // the same block within one W tick (sprint, rate, Main jitter).
        long ownerTime = IslandClock.contextTime();
        RoutedCmd command = new RoutedCmd(inv, body, fut, null, ownerTime, IslandClock.beforeTick() != 0L,
                owner, Thread.currentThread());
        long w0;
        try {
            // Main can take the receipt as soon as it is queued, even if scheduling
            // its drain or publishing the counter fails on this thread.
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                ROUTED.add(command);
                if (ClockTrace.ENABLED) ClockTrace.routedQueued(ownerTime, inv.sourceIslandId, inv.command);
                var sv = RegionScheduler.getServer();
                if (sv != null) {
                    // A plain Main boundary: this batch may keep its fence as the island's lease.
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
                    // Main may hold the receipt already; it then completes it without the body.
                    ROUTED.remove(command);
                    MOD_CALLS_TAKEN_BACK.increment();
                    LOGGER.warn("[async-islands] {} {}: {}", inv.command, inv.modCall == ModCall.LOOK
                            ? "goes on without the hold" : "runs after this tick", locks.circle());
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
            // FIX11 item 4: one CAS decides between Main's lend and this coordinator's exit. A
            // coordinator that leaves first closes the receipt, so Main never lends it; when Main
            // won, the coordinator waits for the hand-back, so its unit's release never races
            // Main's restore of the claim ledger. On success the hand-back already happened before
            // Main completed the future.
            closeLend(inv.lend);
            owner.waitingOnRoutedCommand = false;
        }
        long routedWaitNanos = System.nanoTime() - w0;
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> ROUTE_WAIT_NANOS.add(routedWaitNanos));
        return exactCommandResult(fut, inv, lane);
    }

    /**
     * Exact worker/Main rendezvous at a command-result wait boundary. The
     * caller acknowledges the exact frame of the routed batch's own fence while
     * parked (a coordinator parked for its routed body lends to that fence only,
     * see {@link #commandWaiterParkedForGlobalFence}). Once the acknowledgement
     * is visible, it runs no command/world body until Main clears the same
     * frame's intent; Main therefore has a real stable substitute for this
     * coordinator's already-held unit claim.
     */
    private static boolean parkCommandWaiterForGlobalFence(
            RegionizedServer rs, IslandRegistry.PIsland owner, RoutedResult fut, LockCircle.Watch locks) {
        if (!(rs.globalFenceIntentReceipt() instanceof GlobalFenceFrame frame)
                || !frame.routedBatch) return false;
        awaitRoutedFence(rs, frame, owner, fut, locks);
        return true;
    }

    /**
     * This coordinator lends its unit claim and all extra copper claims as one
     * park. It does not unwind even on fatal failure until Main stops using
     * them. A successful receipt allows an early exit only into this exact
     * frame's lease, when Main is already done with the body.
     *
     * <p>With {@code locks} (a call of another mod): when another thread waits for a lock of this
     * coordinator, Main cannot finish the acquisition and is asked to give the frame back. When Main
     * itself waits for such a lock inside its frame, nobody can go on; only that case unwinds here,
     * with a failure that names the lock, instead of a server that hangs.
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
     * FIX11 c3 (C): parks the unit coordinator of {@code owner} (inside its unit, holding its claim,
     * between two phases) until {@code done} holds, {@code deadline} (nanoTime) passes, or Main
     * wants this island's claim outside a global fence (a single-island claim: returns at once).
     * While parked it acknowledges every global-fence frame ({@link RegionWorkerThread#parkedUnitFence}):
     * Main may then run fenced bodies (the routed commands of other islands, or any other fenced Main
     * body, since the unit stands at a phase boundary) while this unit is paused, and the unit never
     * leaves a frame it acknowledged before Main cleared that frame's intent, also past {@code deadline}.
     * {@code frames} counts the acknowledged frames.
     */
    static UnitPark parkUnitUntil(RegionizedServer rs, IslandRegistry.PIsland owner,
                                  java.util.function.BooleanSupplier done, long deadline,
                                  java.util.concurrent.atomic.LongAdder frames) {
        return parkUnitUntil(rs, owner, done, deadline, frames, null, true, null, null);
    }

    /**
     * FIX11 26.4 (item 2): owner question 9's rule applied to the player park. A gap between two
     * clock reads of the park outside a frame that is longer than {@link #threshold} is a stall of
     * the parked coordinator (a GC or safepoint pause stops every thread, Main and the observers
     * included; or the OS did not run the thread): the gap beyond the 20 us park moves the deadline
     * and is counted. A hard cap ({@link #capDeadline}, moved by frames like the deadline, since a
     * frame holds the island under Main's fence in any case) ends the park with stalls included.
     * Single-threaded: owned by one park.
     */
    static final class ParkStalls {
        /** The park between two clock reads outside a frame. */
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

        /** A clock read outside a frame: returns {@code due}, moved by the stall since the last read. */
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

        /** True (and recorded) once {@code now} passed the hard cap. */
        boolean capPassed(long now) {
            if (now - capDeadline <= 0) return false;
            capped = true;
            return true;
        }

        /** A frame ended at {@code now} after {@code frameNanos}: it moves the cap, and is no stall. */
        void frame(long frameNanos, long now) {
            capDeadline += frameNanos;
            last = now;
        }
    }

    /**
     * As above; {@code frameNanos[0]} (when given) receives the time spent inside acknowledged
     * frames, and each frame moves the deadline by its length: the bound is then the park's own
     * time outside frames (a frame holds the island under Main's fence in any case). The deadline
     * is checked in this loop every 20 us outside a frame.
     * With {@code yieldToMainClaim} false the park does not end when Main wants this island's
     * claim (FIX11 c4): Main's claim spin runs the routed batch the park waits for, and the park
     * stays bounded by {@code deadline}; {@code mainClaimSeen[0]} is set when Main wanted it.
     * With {@code stalls} (FIX11 26.4, item 2) a stall of the parked thread outside a frame moves
     * the deadline too, up to the hard cap ({@link ParkStalls}).
     */
    static UnitPark parkUnitUntil(RegionizedServer rs, IslandRegistry.PIsland owner,
                                  java.util.function.BooleanSupplier done, long deadline,
                                  java.util.concurrent.atomic.LongAdder frames, long[] frameNanos,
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
                // As for a command waiter: even a fatal unwind cannot return the lent claim while
                // Main is still inside a started body; its fence releases the intent on both exits.
                while (rs.globalFenceIntentMatches(receipt)) LockSupport.parkNanos(50_000L);
            } finally {
                worker.parkedUnitFence = null;
            }
            RegionScheduler.throwWorkerFailureIfAny();
            if (frameNanos != null) {
                long frame = System.nanoTime() - frame0;
                frameNanos[0] += frame;
                due += frame;
                // The frame's time is accounted here: not a stall.
                if (stalls != null) stalls.frame(frame, System.nanoTime());
            }
        }
    }

    /**
     * Main, in a global fence's claim spin: the claim of {@code owner} is held by a coordinator
     * that parked for exactly this frame, so its island (and every idle island its unit reserved
     * for a copper container window) is as stable as a claimed one. A coordinator parked inside a
     * phase for its routed body lends to that batch's own fence only: any other fenced Main body
     * would run between two stages of the island tick. A unit parked at a phase boundary (the
     * player order, before its entity phase: {@link #parkUnitUntil}) lends to every frame.
     */
    private static boolean commandWaiterParkedForGlobalFence(
            RegionizedServer rs, IslandRegistry.PIsland owner,
            GlobalFenceFrame frame) {
        IslandRegistry.PIsland source = owner.containerClaimSource;
        if (source == null) source = owner;
        if (rs == null || !rs.globalFenceIntentMatches(frame)
                || !(source.claimHolder instanceof RegionWorkerThread coordinator)
                || coordinator.currentDomain != source.domain || owner.claimHolder != coordinator
                || !source.unitClaim.get() || !owner.unitClaim.get()) {
            return false;
        }
        return coordinator.parkedUnitFence == frame
                || frame.routedBatch && coordinator.parkedCommandFence == frame;
    }

    /** {@link #commandWaiterParkedForGlobalFence} for an island whose level runtime the caller does not hold. */
    private static boolean parkedForFrame(IslandRegistry.PIsland owner, GlobalFenceFrame frame) {
        var level = owner.domainLevel();
        return level != null
                && commandWaiterParkedForGlobalFence(RegionScheduler.publishedForLevel(level), owner, frame);
    }

    /** Poll-only routed result. No completion callback or waiter is invoked from
     *  the scheduler lifecycle cut; the parked island already polls at 50us. */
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

    // ------------------------------------------------------------------
    // Clock-domain rebase for scheduled ticks (LevelTicksMixin.schedule)
    // ------------------------------------------------------------------

    /** Re-express a schedule request's trigger time in the TARGET CONTAINER's
     *  tagged clock domain (delay is clock-invariant: newTrigger = tagNow +
     *  (trigger − ctxNow)). Same-domain calls (the common case) return the
     *  tick untouched. */
    public static <T> net.minecraft.world.ticks.ScheduledTick<T> rebaseScheduledTick(
            net.minecraft.world.ticks.LevelTicks<T> scheduler,
            net.minecraft.world.ticks.ScheduledTick<T> tick) {
        RegionizedServer rs = RegionScheduler.forTicksInstance(scheduler);
        if (rs == null) {
            return tick;
        }
        // Task #31 rework: the CONTAINER's tagged domain is the authority for
        // what clock its triggers live in — never the current region owner.
        // A missing container means vanilla's own not-loaded warn/drop path
        // handles the call; we do not invent a domain for it.
        @SuppressWarnings("unchecked")
        LevelTicksIslandAccess<T> access = (LevelTicksIslandAccess<T>) scheduler;
        long chunkKey = net.minecraft.world.level.ChunkPos.pack(
                tick.pos().getX() >> 4, tick.pos().getZ() >> 4);
        Object cObj = access.fabrolia$allContainers().get(chunkKey);
        if (!(cObj instanceof net.minecraft.world.ticks.LevelChunkTicks<?> c)) {
            return tick;
        }
        // HOT-PATH short-circuit: scheduling from inside the container's own
        // domain (island runner into its own chunk, main into a wall chunk) —
        // the overwhelmingly common case — needs no resolution at all.
        long tagId = ((FabroliaTickDomain) (Object) c).fabrolia$domainIsland();
        long ctxId = -1;
        if (Thread.currentThread() instanceof RegionWorkerThread w) {
            EpochDomain cd = w.currentRegion != null ? w.currentRegion.domain : w.currentDomain;
            if (cd != null && cd.owner != null && cd.unitGameTime != 0) {
                ctxId = cd.owner.id;
            }
        }
        // Main can also run what belongs ahead of the tick it is in: that counts from the tick before.
        if (tagId == ctxId && (ctxId >= 0 || !rs.asyncActive || !IslandClock.mainBeforeTick())) {
            return tick;
        }
        if (!rs.asyncActive) {
            // SYNC INVARIANT (task #13): with async off the wall lane is the
            // only consumer — a non-WALL tag here is stale by definition
            // (async-era save loaded into a sync session). Shifting FRESH
            // wall-computed triggers by the dead island's frozen clock was
            // the 6gt QC trencher stall: delta = frozenL - advancingWall grew
            // without bound and collapsed every scheduled delay at exactly
            // the chunks the async-off toggle never rebased. Collapse the
            // container once, schedule unshifted — vanilla semantics.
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
        long ctxNow = rs.level.getGameTime() + IslandClock.beforeTick();  // redirected = caller clock
        long delta = tagNow - ctxNow;
        if (delta == 0) {
            return tick;
        }
        return new net.minecraft.world.ticks.ScheduledTick<>(
                tick.type(), tick.pos(), tick.triggerTick() + delta,
                tick.priority(), tick.subTickOrder());
    }

    // ------------------------------------------------------------------
    // The routed batch — the ONE main-side execution point.
    // ------------------------------------------------------------------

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
            // Caller validated PENDING immediately before entering the global
            // cut. Failure terminalization can only start after W wins that
            // same cut, so these are fixed publication writes, not a callback.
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

    /**
     * One accepted routed body. Every routed body executes under the
     * all-island fence; there is no fenceless lane. Even a selector-free
     * {@code scoreboard} command mutates shared, non-thread-safe vanilla state
     * (the {@code objectivesByCriteria} lists, {@code objectivesByName}, each
     * holder's {@code PlayerScores} map, display slots) that running islands
     * iterate concurrently, e.g. the A5 stat award's
     * {@code Scoreboard.forAllObjectives} on every player tick.
     */
    private record RoutedCmd(Invocation inv, BooleanSupplier body, RoutedResult fut,
                             Runnable trackedBody, long ownerTime, boolean beforeTick,
                             IslandRegistry.PIsland owner, Thread waiter) {
        /** A Main-side receipt or a body without a parked island waiter: never leased. */
        RoutedCmd(Invocation inv, BooleanSupplier body, RoutedResult fut,
                  Runnable trackedBody, long ownerTime) {
            this(inv, body, fut, trackedBody, ownerTime, false, null, null);
        }
    }

    private static final java.util.concurrent.ConcurrentLinkedQueue<RoutedCmd> ROUTED =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    public static boolean hasRoutedPending() {
        return !ROUTED.isEmpty();
    }

    /** Routed bodies executed so far (a drain that ran none left only deferred bodies queued). */
    public static long routedExecuted() {
        return BATCH_EXECUTED.sum();
    }

    /**
     * Failed-generation terminal sweep. Every entry here was accepted but its
     * command body has not started. Detach it without execution and complete
     * the exact waiter exceptionally so no island remains parked during crash.
     */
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

    /** No worker and no island is left: what Main still held when it failed belongs to nobody. */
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

    /**
     * Execute the ready routed bodies under one fence acknowledged by the
     * waiters, then complete their results after release. A claim spin can
     * inherit its own already-held claims but cannot grant a lease to a command.
     */
    public static void drainRoutedBatch() {
        drainRoutedBatch(false);
    }

    /**
     * {@code mayLease}: the caller is a plain Main boundary (the routed self-nudge task or the
     * post-tick drain) and holds nothing, so a batch of one island's commands may keep the fence
     * as that island's lease (Design 12 p3). Claim spins and save/topology quiesces pass false:
     * they lease only to calls of other mods ({@link #leaseCandidate}).
     */
    public static void drainRoutedBatch(boolean mayLease) {
        requireMain("drainRoutedBatch");
        // The typed Main control task leaves fence ownership to this batch.
        // Admit its drain against W without wrapping the receipt completion
        // in a second, externally owned gameplay fence.
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (!ROUTED.isEmpty()) {
                fabrolia$drainRoutedBatchEntered(mayLease);
            }
        });
    }

    /**
     * FIX11 c5 (item 5): a step of one of Main's bounded waits for the player order
     * ({@code PlayerTickOrder}, {@code AsyncIslandPlayerTicks}). Runs the queued routed bodies
     * that are not deferred, in queue order, within the wait's own bound: the fence is taken only
     * within the time left before {@code deadlineNanos} ({@link #quiesceAllExcept(IslandRegistry.PIsland, long)};
     * a miss takes nothing and leaves every body queued, counted), and a body starts only before
     * the deadline (the rest stay queued for Main's next drain, counted). A body that started
     * runs to its end, so the wait overshoots its bound by at most one routed body. No lease but for
     * a look of another mod ({@link ModCall#LOOK}): without the hold it is worth nothing, and Main may
     * wait here for the very island that looks.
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

    /** FIX11 c5 (item 5): bounded drains whose fence missed the time left ({@link #drainRoutedBatchUntil}). */
    static final LongAdder BOUNDED_FENCE_MISSES = new LongAdder();
    /** FIX11 c5 (item 5): bounded drains that left runnable bodies queued at their deadline. */
    static final LongAdder BOUNDED_DEADLINE_STOPS = new LongAdder();
    static final LongAdder BOUNDED_EXECUTED = new LongAdder();

    private static boolean runnableRoutedQueued(long now) {
        return runnableRoutedQueued(now, false);
    }

    /** {@code skipLendable}: a body Main would lend now ({@link #lendsNow}) does not count. */
    private static boolean runnableRoutedQueued(long now, boolean skipLendable) {
        for (RoutedCmd next : ROUTED) {
            if (skipLendable && lendsNow(next)) continue;
            // Arm a new deferral even if all bodies are deferred. A bounded
            // pump may be the only Main drain until this waiter makes progress.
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
        // FIX11 item 4: ridden-tree bodies first, each under its own island's lent claim.
        runLentRiddenBodies(deadline);
        now = System.nanoTime();
        // Lendable bodies queued after those lends wait for a lend, not for this fence.
        boolean lendNow = mayLendNow();
        if (now - deadline >= 0L || !runnableRoutedQueued(now, lendNow)) return;
        java.util.ArrayList<RoutedCmd> done = new java.util.ArrayList<>();
        RoutedCmd detached = null;
        Throwable batchFailure = null;
        boolean took = false;
        boolean leased = false;
        try {
            // The routed batch's own fence: it may borrow the claims of the coordinators parked
            // for these bodies.
            took = acquireRoutedFence(deadline);
            if (!took) {
                if (ACTIVE_FENCE != null) {
                    throw new IllegalStateException(
                            "bounded routed-command drain found an outer global frame");
                }
                if (requiresMainFence()) {
                    // The fence missed the time left: nothing taken, every body stays queued.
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
                java.util.Iterator<RoutedCmd> queued = ROUTED.iterator();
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
                    // Main can hold for one island only; the other one's look waits for the next step.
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
            // As in the unbounded batch: futures complete after the frame release, in the
            // scheduler's success-vs-W cut.
            if (batchFailure == null && !done.isEmpty()) {
                try {
                    for (int i = 0, n = done.size(); i < n; i++) {
                        RoutedCmd d = done.get(i);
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
                } catch (Throwable completionFailure) {
                    batchFailure = publishFatalPreserving(completionFailure);
                }
            }
            if (batchFailure != null) {
                if (detached != null && !detached.fut.isDone()) {
                    batchFailure = failAcceptedRouted(detached, batchFailure);
                }
                for (int i = 0, n = done.size(); i < n; i++) {
                    RoutedCmd completed = done.get(i);
                    if (!completed.fut.isDone()) {
                        batchFailure = failAcceptedRouted(completed, batchFailure);
                    }
                }
                RoutedCmd pending;
                while ((pending = ROUTED.poll()) != null) {
                    batchFailure = failAcceptedRouted(pending, batchFailure);
                }
            }
        }
        if (batchFailure != null) {
            batchFailure = publishFatalPreserving(batchFailure);
            RegionScheduler.throwWorkerFailureIfAny();
            FailStops.<RuntimeException>rethrow(batchFailure);
        }
    }

    /** True while the routed batch executes on Main under its shared writer
     *  fence. CommandsMixin must not reacquire or release that enclosing frame.
     *  Main-confined. */
    private static boolean inBatch;

    public static boolean inRoutedBatch() {
        return inBatch;
    }

    /** Publish an exact Main-fenced continuation; never run it inline in an outer claim. */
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

    /** {@code mayLease}: see {@link #drainRoutedBatch(boolean)}. */
    private static void scheduleRoutedDrain(MinecraftServer server, RoutedResult receipt, boolean mayLease) {
        server.schedule(new TickTask(server.getTickCount(), () -> {
            if (!receipt.isDone()) drainRoutedBatch(mayLease);
        }));
    }

    /**
     * FIX11 item 4: Main runs the queued ridden-tree bodies ({@link Invocation#riddenLend}) and
     * plain broadcasts (fence B1, {@link Invocation#broadcastLend}; only while their block still
     * holds the routed command), each under its own island's claim alone. The parked coordinator lends that claim: it queued the
     * body while it held its unit claim, and it runs nothing until the body's future completes
     * ({@link #routeAndPark}). For the body's length Main is the claim's recorded holder
     * ({@link #mainHolds} is true), as in a {@link #mainClaim}; c1's MAIN_SYNC tick of the same
     * tree ran under that single claim after the island's unit. The other islands keep running:
     * the body no longer waits for every running unit, which the all-island fence did.
     *
     * <p>Main lends only while it holds nothing else: no global fence (acquiring or held), no
     * lease, no single-island claim, no per-level all-claims window, and not inside a routed
     * batch. Otherwise the bodies stay queued for the batch's all-island fence (the c2 path),
     * counted per reason. Each future completes after its hand-back, so a resumed coordinator
     * never runs while the ledger names Main. A body starts only before {@code deadlineNanos}.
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
        // A coordinator can queue a lendable body while Main runs a lent one, after the weakly
        // consistent iterator passed the end of the queue. Left there, the body would run in the
        // batch under the all-island fence (uncounted), which borrows the park of an island stopped
        // inside its tick: another island's body then lands between two command blocks of one chain.
        // So a pass that lent scans the queue again; a broadcast whose block changed is counted once.
        java.util.ArrayList<RoutedCmd> changed = null;
        boolean lentAny = true;
        while (lentAny) {
            lentAny = false;
            java.util.Iterator<RoutedCmd> queued = ROUTED.iterator();
            while (queued.hasNext()) {
                RoutedCmd next = queued.next();
                if (!lendable(next.inv) || next.owner() == null || next.waiter() == null) continue;
                if (changed != null && containsSame(changed, next)) continue;
                if (deadlineNanos != Long.MAX_VALUE && System.nanoTime() >= deadlineNanos) return;
                // A claim wait in the previous body may have pumped a nested batch
                // and completed this entry after the weak iterator prefetched it.
                if (next.fut.isDone()) continue;
                // Fence B1: the block runs the command it holds when Main runs it. A different text is
                // not the proven broadcast; it stays queued for the fence.
                BooleanSupplier guard = next.inv.lendGuard;
                if (guard != null && !guard.getAsBoolean()) {
                    BROADCAST_LEND_CHANGED.increment();
                    if (changed == null) changed = new java.util.ArrayList<>();
                    changed.add(next);
                    continue;
                }
                // A receipt whose coordinator already left its park stays queued, as on the fence path.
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

    /** A ridden-tree body or a plain broadcast that Main may run under its island's lent claim. */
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

    /** Main would lend now: none of {@link #runLentRiddenBodies}' refusals applies. */
    private static boolean mayLendNow() {
        return RIDDEN_LEND && ACTIVE_FENCE == null && LEASE == null && !inBatch && MAIN_HELD.isEmpty()
                && !mainHoldsAnyLevel();
    }

    /**
     * A queued body that {@link #runLentRiddenBodies} would lend: lendable, its receipt open, its
     * block still holding the routed broadcast. A batch leaves it queued while {@link #mayLendNow}
     * holds; the drain its coordinator scheduled when it queued the body lends it.
     */
    private static boolean lendsNow(RoutedCmd next) {
        if (!lendable(next.inv) || next.owner() == null || next.waiter() == null || next.fut.isDone()
                || next.inv.lend.get() != LEND_OPEN) {
            return false;
        }
        BooleanSupplier guard = next.inv.lendGuard;
        return guard == null || guard.getAsBoolean();
    }

    private static boolean containsSame(java.util.ArrayList<RoutedCmd> list, RoutedCmd cmd) {
        for (int i = 0, n = list.size(); i < n; i++) {
            if (list.get(i) == cmd) return true;
        }
        return false;
    }

    /** Main holds a per-level all-claims window (a topology or save quiesce) on some level. */
    private static boolean mainHoldsAnyLevel() {
        for (RegionizedServer rs : RegionScheduler.publishedLevels()) {
            if (rs.mainHoldsAllClaims()) return true;
        }
        return false;
    }

    /**
     * Main side of one lend: {@link #runUnderLentClaim} around the command's body, which enters
     * the scheduler's success cut exactly as a fenced batch body does.
     */
    private static void lendAndExecute(RoutedCmd rc) {
        long t0 = System.nanoTime();
        if (lentDispatch != null) {
            throw new IllegalStateException("lent body of invocation " + rc.inv.id
                    + " started inside the lent broadcast " + lentDispatch);
        }
        // Fence B1: the broadcast's own dispatch passes CommandsMixin without the all-island fence.
        lentDispatch = rc.inv.broadcastLend ? Commands.trimOptionalPrefix(rc.inv.command) : null;
        try {
            runUnderLentClaim(rc.owner(), rc.waiter(), rc.inv.lend,
                    () -> RegionScheduler.runSuccessBodyIfHealthy(() -> execute(rc)));
        } finally {
            lentDispatch = null;
            RIDDEN_LEND_NANOS.add(System.nanoTime() - t0);
        }
    }

    /** Fence B1, Main-confined: the command text of the broadcast Main runs under a lent claim. */
    private static String lentDispatch;

    /**
     * Fence B1, CommandsMixin on Main: true when {@code command} is the plain broadcast Main runs
     * under its island's lent claim, so it dispatches without the all-island fence (its
     * coordinator stays parked and lends only its own claim). Inside that lend any other dispatch
     * fails: the body is one {@code tellraw}, which dispatches nothing else.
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

    /** FIX11 item 4, Main: takes the receipt for a lend (OPEN to LENT); false when its coordinator left first. */
    static boolean tryOpenLend(java.util.concurrent.atomic.AtomicInteger lend) {
        return lend.compareAndSet(LEND_OPEN, LEND_LENT);
    }

    /**
     * FIX11 item 4, Main: runs {@code body} with {@code owner}'s claim lent by {@code waiter}, for a
     * receipt Main already took ({@link #tryOpenLend}). Its waiter is the coordinator that holds the
     * island's unit claim and stays parked until that receipt's future completes; once the receipt
     * is LENT, a coordinator leaving its park waits for RETURNED ({@link #closeLend}), so the claim
     * cannot be released under the lend. For the body the ledger names Main ({@code claimHolder}
     * and {@code MAIN_HELD}, so {@link #mainHolds} is true); afterwards it names the coordinator
     * again with its own acquisition site and time. The claim flag stays set throughout and is
     * never released here. {@code PIsland.riddenLend} marks the island's open lend (one at a time).
     * The receipt becomes RETURNED last, also on a failure, which propagates after the hand-back;
     * the caller publishes it.
     */
    static void runUnderLentClaim(IslandRegistry.PIsland owner, Thread waiter,
                                  java.util.concurrent.atomic.AtomicInteger lend, Runnable body) {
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
                        // Nested claims of a held island are refused (mainHolds), so a second
                        // entry is a broken ledger, not something to clean up quietly.
                        throw new IllegalStateException("ridden-tree lend of island#" + owner.id
                                + " left a second Main registration of the island");
                    }
                } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailure(failure, cleanup);
                }
                // Hand-back: the coordinator still holds the claim flag; only the ledger moves.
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

    /**
     * FIX11 item 4, coordinator, when it leaves its park ({@link #routeAndPark}): closes an open
     * receipt (OPEN to CLOSED, so Main never lends it), or, when Main took it, waits until Main
     * handed the claim back. On the normal path the receipt is already RETURNED: no wait.
     */
    static void closeLend(java.util.concurrent.atomic.AtomicInteger lend) {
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
        // FIX11 item 4: ridden-tree bodies first, each under its own island's lent claim.
        runLentRiddenBodies(Long.MAX_VALUE);
        // Retain every detached obligation until its exact post-release completion.
        java.util.ArrayList<RoutedCmd> done = new java.util.ArrayList<>();
        java.util.ArrayList<RoutedCmd> fenced = new java.util.ArrayList<>();
        RoutedCmd detached = null;
        Throwable batchFailure = null;
        boolean leased = false;
        try {
            long deferNow = System.nanoTime();
            boolean lendNow = mayLendNow();
            boolean look = false;
            RoutedCmd nextLook = null;
            java.util.Iterator<RoutedCmd> queued = ROUTED.iterator();
            while (queued.hasNext()) {
                RoutedCmd next = queued.next();
                // FIX11 c4 (C): a body of an island's tick L that can observe a player stays queued
                // until the islands with players ran their doTick of L-1 (bounded, counted). Its
                // island stays parked; the other bodies run now.
                if (next.owner() != null && next.waiter() != null
                        && PlayerTickOrder.deferRouted(next.inv(), next.ownerTime(), deferNow)) {
                    continue;
                }
                // A lendable body queued after the lends above stays queued for a lend instead of
                // this batch's fence (see runLentRiddenBodies).
                if (lendNow && lendsNow(next)) continue;
                // Main can hold for one island only, so the other one's look gets a batch of its own.
                if (next.inv().modCall == ModCall.LOOK) {
                    if (look) {
                        if (nextLook == null) nextLook = next;
                        continue;
                    }
                    look = true;
                }
                queued.remove();
                detached = next;
                // Publish ledger ownership before entering any body. If
                // allocation fails, detached still names the exact receipt.
                // No body runs before the fence below is held.
                RoutedCmd owned = detached;
                RegionScheduler.commitSuccessIfHealthy(
                        () -> fenced.add(owned));
                detached = null;
            }
            if (!fenced.isEmpty()) {
                long q0 = System.nanoTime();
                // The routed batch's own fence (see the bounded drain).
                boolean took = acquireRoutedFence(Long.MAX_VALUE);
                if (!took && (ACTIVE_FENCE != null
                        || requiresMainFence())) {
                    // An existing global frame is not borrowable here: completing
                    // this batch's futures would resume its parked coordinators
                    // inside that outer frame. The sole no-claims success shape is
                    // ON→OFF collapse after the last async level went inactive;
                    // the accepted waiter is still parked, but there is no
                    // autonomous island left for the exact body to race.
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
                    // Design 12 p3: keep this frame as the routing island's lease. Its
                    // futures complete inside the frame and Main serves its later routed
                    // commands without a new fence; the frame is released below as always.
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
            // The drain that its island scheduled may be the one that ran this batch.
            var server = nextLook == null ? null : RegionScheduler.getServer();
            if (server != null) scheduleRoutedDrain(server, nextLook.fut(), true);
        } catch (Throwable failure) {
            batchFailure = publishFatalPreserving(failure);
        } finally {
            inBatch = false;
            // After the frame release: a lessee at its unit end waits for exactly that release.
            if (leased) LEASE = null;
            // Fence release (when async remained live) is mandatory and already
            // complete. Normal DONE/future publication now shares the scheduler's
            // success-vs-W cut: if any peer selected W, none of these earlier
            // locally-normal commands may resume a waiter with success.
            if (batchFailure == null && !done.isEmpty()) {
                try {
                    for (int i = 0, n = done.size(); i < n; i++) {
                        RoutedCmd d = done.get(i);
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
                } catch (Throwable completionFailure) {
                    batchFailure = publishFatalPreserving(completionFailure);
                }
            }
            if (batchFailure != null) {
                if (detached != null && !detached.fut.isDone()) {
                    batchFailure = failAcceptedRouted(detached, batchFailure);
                }
                for (int i = 0, n = done.size(); i < n; i++) {
                    RoutedCmd completed = done.get(i);
                    if (!completed.fut.isDone()) {
                        batchFailure = failAcceptedRouted(completed, batchFailure);
                    }
                }
                for (int i = 0, n = fenced.size(); i < n; i++) {
                    RoutedCmd pending = fenced.get(i);
                    if (!pending.fut.isDone()) {
                        batchFailure = failAcceptedRouted(pending, batchFailure);
                    }
                }
                RoutedCmd pending;
                while ((pending = ROUTED.poll()) != null) {
                    batchFailure = failAcceptedRouted(pending, batchFailure);
                }
            }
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
        // FIX11 d12: the body's block events for its island's own positions join that island's
        // unit (IslandBlockEvents.enterRoutedBody). Only a body whose island waiter is parked
        // for it; a Main-side receipt (owner and waiter null) keeps the shared-set path.
        IslandRegistry.PIsland routedOwner = rc.waiter != null ? rc.owner : null;
        IslandRegistry.PIsland outerRoutedOwner = IslandBlockEvents.enterRoutedBody(routedOwner);
        // A packet can pump the command it is waiting for. Its block journal does not own that body.
        var packet = MainPacketBlockCorrections.suspend();
        try {
            rc.inv.result = IslandClock.callWithRoutedOwnerTime(rc.ownerTime, rc.beforeTick, rc.body) ? 1 : 0;
        } catch (Throwable t) {
            Throwable failure = publishFatalPreserving(t);
            rc.inv.failure = failure;
            RegionScheduler.throwWorkerFailureIfAny();
            FailStops.<RuntimeException>rethrow(failure);
        } finally {
            MainPacketBlockCorrections.restore(packet);
            IslandBlockEvents.exitRoutedBody(outerRoutedOwner);
        }
    }

    /**
     * {@link #settleHandedOver} for a command block: only what vanilla did before it. Main ran the block of tick t
     * under the fence that the end of the islands' tick t - 1 had just let through, and the pearl that landed there
     * then took the player back from where the {@code /tp} had sent them.
     */
    private static void settleBefore(RoutedCmd rc) {
        if (rc.owner == null || rc.ownerTime < 0L || !"command_block".equals(rc.inv.sourceKind) || !fenceWindowHeld()) {
            return;
        }
        // The block journal of a packet that pumps this command does not own that work either.
        var packet = MainPacketBlockCorrections.suspend();
        try {
            HandedOver.runWaitingBefore(rc.ownerTime, rc.owner);
            RegionScheduler.drainMainOnlyBefore(rc.ownerTime, rc.owner);
            com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBuffer.applyPreceding(
                    from -> from.precedes(rc.ownerTime, rc.owner));
        } finally {
            MainPacketBlockCorrections.restore(packet);
        }
    }

    /** W is already selected; only failure terminalization may wake this waiter. */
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

    // ------------------------------------------------------------------
    // Design 12 p3: fence lease of the coupled command island
    // ------------------------------------------------------------------

    /**
     * Without the lease every routed command of the merged command island parks it for a whole
     * all-island fence, one command per fence (the serial park). With it, Main keeps the frame of
     * a batch that came from that island alone, completes the futures inside the frame and runs
     * the island's later routed commands of the same unit at once, without a new fence. Every
     * other island stays at its unit boundary. Main runs nothing but those bodies while the lease
     * is open, and runs each only while the lessee waits for it, so no Main-side reader of the
     * frame can see the running lessee as quiescent.
     *
     * <p>Bounds: the lease ends at the lessee's unit end, after {@link #LEASE_IDLE_NANOS} without
     * a routed command, after {@link #LEASE_MAX_NANOS}, as soon as {@code ROUTED} holds an entry,
     * or on failure. Afterwards routed commands take the queued path again (fallback = p2).
     *
     * <p>A mod that calls beyond its island in a loop, such as one that builds a structure in the
     * area of another island, gets the lease as well. It needs one round trip per call instead of a
     * fence, and Main, which cannot end a rebuild, save or claim before that unit ends, stands
     * still for the loop as in vanilla and not for minutes.
     *
     * <p>A mod that looks at something of another island before it changes it gets the lease for the look
     * ({@link ModCall#LOOK}). It then lasts until the change, whatever else waits, but ends
     * {@link #lookIdleNanos} after the last look or change and after {@link #lookMaxNanos}. From half of that on,
     * or from the end of the wait in which Main gave it ({@link #drainRoutedBatchUntil}), the next look gives way.
     */
    static final boolean LEASE_ENABLED = CouplingGroups.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.d12.lease", "true"));
    static final long LEASE_IDLE_NANOS =
            Long.getLong("fabrolia.d12.leaseIdleMicros", 1_000L) * 1_000L;
    static final long LEASE_MAX_NANOS =
            Long.getLong("fabrolia.d12.leaseMaxMicros", 10_000L) * 1_000L;
    /**
     * A machine writes a slot within microseconds after it looked at it. A look without a change costs this much.
     * Not final, as the next one, for the tests: they must not meet it on a busy machine.
     */
    static long lookIdleNanos = 500_000L;
    static long lookMaxNanos = 2 * LEASE_MAX_NANOS;
    static final long LEASE_END_WAIT_NANOS = 500_000L;
    /** The lessee spins this long for its body before it parks (Main unparks it). */
    private static final long LEASE_SPIN_NANOS = 10_000L;
    /** A mod's loop makes its next call within microseconds; waking Main up takes far longer than the call. */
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
        /** Main spins this long for the lessee's next command before it parks. */
        final long spinNanos;
        /** After this time the next look gives way ({@link #looksOn}). */
        final long looksNanos;
        volatile long lastResumeNanos;
        volatile boolean bodyRunning;
        /** The island looked at something ({@link ModCall#LOOK}): what it does next relies on that. */
        volatile boolean looked;
        /** The lessee alone: it made a change since its last look. */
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

    /**
     * Main, inside the fenced batch: the island every command of {@code fenced} came from, when
     * that island may lease this frame; null otherwise (the batch releases as in p2).
     *
     * <p>Calls of other mods in quick succession ({@link Invocation#wantsLease}) may lease in every
     * drain. The wait around a claim spin or quiesce ends only with the unit that makes them. A look
     * leases also when others wait or are in the same batch: it is worth nothing without the lease.
     */
    private static IslandRegistry.PIsland leaseCandidate(java.util.ArrayList<RoutedCmd> fenced,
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

    private static RoutedCmd lookOf(java.util.ArrayList<RoutedCmd> batch) {
        for (int i = 0, n = batch.size(); i < n; i++) {
            if (batch.get(i).inv().modCall == ModCall.LOOK) return batch.get(i);
        }
        return null;
    }

    /**
     * Main, inside the held frame after the batch bodies ran: complete the batch, then serve the
     * lessee's routed commands until the lease ends. The caller releases the frame afterwards
     * and clears {@link #LEASE} after that release.
     */
    private static void runLease(IslandRegistry.PIsland owner, java.util.ArrayList<RoutedCmd> done, long looksNanos) {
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
            // The batch completes inside the frame: the lessee resumes while every other island
            // stays at its boundary.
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

    /** The lease loop. Returns the end reason once the slot is closed and empty. */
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
                // Empty the slot, then decide whether it may accept a successor
                // before completing this result. A fast chain cannot hide the
                // lease's lifetime bound by immediately filling the slot again.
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
            // Unparked by a submit or the lessee's unit end.
            if (now - lease.lastResumeNanos < lease.spinNanos) Thread.onSpinWait();
            else LockSupport.parkNanos(20_000L);
        }
    }

    /**
     * FIX11: the end decision of the lease loop once the slot is empty and open, 0 to keep
     * serving. A stopped pool ends it first (fail end), then a queued routed entry (queue end),
     * then the idle and the maximum bound. A lease with a look waits for the change instead: the next
     * look gives way to a queued entry ({@link #looksOn}). Pure, so the fail end is unit-tested.
     */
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

    /**
     * The unit's coordinator, before it looks at something of another island: true while Main holds all islands
     * for it, which then lasts until the change. After a change the others come first when they wait.
     */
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

    /** The healthy completion of an executed routed command (same cut as the batch's). */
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

    /**
     * The lessee: post one routed command into its open lease and wait for its result. Null when
     * the lease is closed or a queued entry must not be overtaken; the caller then takes the
     * queued path. What follows a look relies on it, so nothing is let in between.
     * {@code locks}: as in {@link #awaitRoutedFence}; Main waits for no other island
     * here, so only its own wait for a lock of this thread can last.
     */
    private static Boolean submitToLease(Lease lease, IslandRegistry.PIsland owner, Invocation inv,
                                         BooleanSupplier body, String lane, LockCircle.Watch locks) {
        boolean looked = lease.looked;
        if (!looked && !ROUTED.isEmpty()) {
            // A Main task receipt of this island or another island's command is queued. It runs
            // first; Main ends the lease when it sees the queue.
            LEASE_REFUSED.increment();
            return null;
        }
        var worker = (RegionWorkerThread) Thread.currentThread();
        RoutedResult fut = new RoutedResult();
        RoutedCmd command = new RoutedCmd(inv, body, fut, null, IslandClock.contextTime(),
                IslandClock.beforeTick() != 0L, owner, worker);
        // Publish the park before the slot CAS. The lease belongs to the unit,
        // not its original carrier; every post lends its current physical claims.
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
            // The slot CAS can win before a fatal observed by its caller.
            // Even in this case a started Main body must finish before unwind,
            // unless it waits for a lock that only the unwind gives back.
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

    /**
     * Island unit thread, at the end of its unit body (also on HOLD or failure), before the tail
     * checks and the completion read the fence state: close this island's lease and wait, bounded,
     * until Main has released the frame. On timeout the unit completes with the fence still
     * visible (no chaining this tick, as during any fence acquisition).
     */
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

    // ------------------------------------------------------------------
    // Global fences (main context) — every level's islands, minus an
    // optional survivor whose coordinator is known-parked.
    // ------------------------------------------------------------------

    private enum GlobalFencePhase {
        ACQUIRING,
        HELD,
        RELEASING
    }

    /** One exact global-fence acquisition and cleanup identity.  The frame is
     * published before acquisition intent, owns every side-effect ledger, and
     * reaches HELD only after every level has an acquired/stably-parked island
     * window.  A same-thread callback reached while ACQUIRING therefore cannot
     * mistake an intent marker for reentrant ownership. */
    private static final class GlobalFenceFrame {
        final Thread owner;
        final IslandRegistry.PIsland except;
        volatile GlobalFencePhase phase = GlobalFencePhase.ACQUIRING;
        final java.util.ArrayList<IslandRegistry.PIsland> claims =
                new java.util.ArrayList<>();
        final java.util.ArrayList<RegionizedServer> intentLevels =
                new java.util.ArrayList<>();
        final java.util.ArrayList<RegionizedServer> ownedLevels =
                new java.util.ArrayList<>();
        /** Wait ledger: frame creation, the HELD edge and the caller key recorded there. */
        final long createdNanos = System.nanoTime();
        long heldNanos;
        String ledgerCaller;

        /** Only the routed batch's own fence may borrow the claim of a coordinator parked for its
         *  routed body; a unit parked for the player order lends to every fence. */
        final boolean routedBatch;
        /** A coordinator parked for this frame holds a lock that another thread waits for
         *  ({@link #awaitRoutedFence}): Main gives an incomplete frame back and tries again. */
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

    /** Physical Main only: the next global fence is the routed batch's own (one-shot, consumed
     *  by {@link #quiesceAllExcept(IslandRegistry.PIsland, long)} before the landing mixin runs). */
    private static boolean routedBatchFenceRequest;

    private static boolean acquireRoutedFence(long deadline) {
        routedBatchFenceRequest = true;
        try {
            return quiesceAllExcept(null, deadline);
        } finally {
            routedBatchFenceRequest = false;
        }
    }

    /** Volatile so a foreign callback can never borrow Main's frame.  Frame
     * lists themselves remain confined to the exact owner. */
    private static volatile GlobalFenceFrame ACTIVE_FENCE;

    /**
     * FIX11 c2 (review M2): Main holds every island (a HELD all-island frame) or serves a lease, so
     * only a lessee runs. An island waiting for another one then waits for Main, not for it.
     */
    static boolean mainHoldsIslands() {
        if (LEASE != null) return true;
        GlobalFenceFrame frame = ACTIVE_FENCE;
        return frame != null && frame.phase == GlobalFencePhase.HELD;
    }

    /** Single-island claims MAIN currently holds (interaction handlers,
     *  entity-section/raid/fight/player-save wraps). Main-confined. A nested
     *  command fence treats these as already-quiescent instead of spinning on
     *  main's own claim (sign-click → command dispatch deadlock class). */
    private static final java.util.ArrayList<IslandRegistry.PIsland> MAIN_HELD =
            new java.util.ArrayList<>();

    /** Main-confined: true while Main holds any single-island claim. */
    static boolean mainHoldsAnyClaim() {
        return !MAIN_HELD.isEmpty();
    }

    /**
     * Thread-owned capability for the two vanilla scheduled-function callback
     * types at their exact {@code TimerQueue.tick -> TimerCallback.handle}
     * callsite. The queue has already removed the due entry and holds no caller
     * monitor there, so the current function may wait for its exact global
     * fence instead of treating ordinary island work longer than the bounded
     * nested-call budget as a fatal ownership miss.
     *
     * <p>The previous value is restored in {@code finally}, so a nested call or
     * a throwing vanilla body cannot leak the classification into a later
     * callback. The body is neither caught nor replayed here. Thread ownership
     * prevents an unrelated publisher from borrowing Main's capability.</p>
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

    /**
     * Per-call ceiling of the claim-spin chunk pump ({@link #drainMainChunkServices}):
     * vanilla's {@code managedBlock} drains the executor to empty, but a claim spin
     * must also keep re-testing the claim and the worker-failure flag, so the drain
     * stops after {@value} tasks or {@link #FENCE_PUMP_MAX_NANOS}, whichever first.
     * 256 tasks comfortably outruns the per-iteration production rate of downgrade
     * callbacks on a unit's chunks while bounding one iteration to a few ms.
     */
    static final int FENCE_PUMP_MAX_TASKS = 256;
    /** Wall-clock companion of {@link #FENCE_PUMP_MAX_TASKS}: 2 ms. */
    static final long FENCE_PUMP_MAX_NANOS = 2_000_000L;

    /**
     * DEADLOCK FIX (carpet-bots dump 2026-07-13): a unit coordinator may hold
     * its island claim while PARKED on a MAIN-SERVICED chunk load (vault
     * comparator update / border hopper reaching into an unloaded neighbor —
     * any worker getChunk enqueues onto the level's mainThreadProcessor and
     * waits). Every MAIN-side claim spin must therefore keep servicing those
     * executors or fence-vs-chunk-load is an ABBA deadlock (main spun in the
     * tick-tag fence while worker-18 parked in awaitMainThreadResult holding
     * the claim main wanted). Main thread only.
     *
     * <p>PUMP RATE (live hang 2026-09-27): the executor is drained like vanilla
     * {@code managedBlock} — {@code pollTask()} until it returns false — rather
     * than exactly ONE task per spin iteration. With thousands of c2me holder
     * downgrade callbacks queued ahead of a worker's bridged load, one task per
     * 20 µs park made the fence wait seconds for a load the worker holds the
     * claim on. Bounded by {@link #FENCE_PUMP_MAX_TASKS}/{@link #FENCE_PUMP_MAX_NANOS}
     * so the caller's claim test, failure check and park still run promptly;
     * levels are served round-robin, one task per level per round, so a busy
     * level cannot starve the others inside one call. {@code MinecraftServer
     * .pollTask} is never pumped here (that runs whole-server main work).
     *
     * @return number of chunk-executor tasks run
     */
    public static int drainMainChunkServices() {
        var server = RegionScheduler.getServer();
        // TICKET-SAFETY (2026-07-13): pollTask runs runDistanceManagerUpdates
        // first — ticket ticking is server-thread-only (vanilla invariant;
        // VMP enforces it with a CME that kicks the triggering player). Any
        // future off-main caller of a claim spin gets a no-op, never a drain.
        if (server == null || !server.isSameThread()) return 0;
        SharedTurn.giveWay();
        Object wait = ForeignMainWork.enterWait();
        try {
            return pumpChunkExecutors(server.getAllLevels(), System.nanoTime());
        } finally {
            ForeignMainWork.exit(wait);
        }
    }

    /** The bounded round-robin body of {@link #drainMainChunkServices}. */
    static int pumpChunkExecutors(Iterable<net.minecraft.server.level.ServerLevel> levels,
                                  long startNanos) {
        int ran = 0;
        boolean progressed;
        do {
            progressed = false;
            for (net.minecraft.server.level.ServerLevel lvl : levels) {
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

    /**
     * Main's claims, its fence and the routed batch are plain structures of the server thread. A call
     * from any other thread fails here, before it changes one of them.
     */
    private static void requireMain(String api) {
        var server = RegionScheduler.getServer();
        if (server != null && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            throw new IllegalStateException(api + " entered off physical Main by '"
                    + Thread.currentThread().getName() + "'");
        }
    }

    /** Guarded reads for forensics of possibly-corrupt lists — a report must
     *  never throw. @return occurrence count, or -1 on a torn read. */
    private static int safeCount(java.util.ArrayList<IslandRegistry.PIsland> list,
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

    /** Full retained-claim forensics block (task #25 operator spec): island
     *  identity + generation, the claim ledger (acquisition site, holder
     *  thread identity/aliveness/state, wall acquisition time, age), the
     *  reentrancy-ledger membership counts (a count above 1 is list
     *  corruption), and the holder's LIVE stack. The claim is binary by
     *  design (no depth counter): MAIN_HELD occurrence IS main's nesting
     *  record, global-frame occurrence the fence's. */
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

    /** Main claim counter (read by async island player lifecycle wiring tests). */
    static final java.util.concurrent.atomic.LongAdder MAIN_CLAIMS = new java.util.concurrent.atomic.LongAdder();

    /** Blocking, batch-aware single-island claim from MAIN. Pair with
     *  {@link #mainRelease}.
     *
     *  <p>MAIN-CONFINED (task #25, the 2026-07-23 05:58/08:05 production
     *  wedges): MAIN_HELD and the routed-batch machinery reachable from this
     *  spin are main-thread structures. The historical off-main caller — the
     *  interaction wraps entered on the Netty event loop BEFORE vanilla's
     *  ensureRunningOnSameThread requeue — now passes through in the mixin;
     *  any other off-main entry fails ({@link #requireMain}). */
    public static void mainClaim(IslandRegistry.PIsland owner) {
        mainClaim(owner, "mainClaim", null);
    }

    /**
     * {@link #mainClaim(IslandRegistry.PIsland)} inside the code of another mod, which may hold a lock that the
     * island waits for. Then {@code locks} ends the wait, and the caller owns nothing.
     *
     * @param site names the claim in its ledger and, with {@code locks}, in the statistics of Main's waits
     */
    static boolean mainClaim(IslandRegistry.PIsland owner, String site, LockCircle.Watch locks) {
        requireMain("mainClaim");
        CommandState.forbidInMainWindow("blocking mainClaim");
        if (mainHolds(owner) || mainFenceOwns(owner)) {
            // The claim is not reentrant: this CAS can never succeed, so the
            // spin below would park Main until the watchdog kills the server.
            // Callers reachable from a fence acquisition pump must inherit via
            // mainFenceOwns instead (2026-10-30 RaiderLoadClaim wedge).
            throw new IllegalStateException("mainClaim re-entered island#" + owner.id
                    + "/gen" + owner.gen + " already held by Main: " + claimForensics(owner));
        }
        MAIN_CLAIMS.increment();
        owner.announceClaimInterest(); // rate/sprint chaining + pacer yield to us
        long spinStart = 0L;
        long waitStart = 0L;
        boolean contended = false;
        int stuck = 0;
        try {
            while (!claimWithLinked(owner, true)) {
                if (!contended) {
                    spinStart = System.nanoTime();
                    waitStart = spinStart;
                    contended = true;
                }
                if (hasRoutedPending() && (owner.hasRoutedWaiter() || owner.playerOrderPark() != null
                        || RemoteLinks.linked(owner))
                        && runnableRoutedQueued(System.nanoTime())) {
                    // A routed park, or FIX11 c4: parked for the player order, the unit waits for
                    // other islands' routed commands; run the ones that are due, then keep
                    // servicing chunks below.
                    drainRoutedBatch();
                }
                if (!RegionScheduler.poolRunning()) {
                    // Pool liveness is not ownership. A retained flag may still
                    // be in mandatory cleanup or belong to a foreign serializer;
                    // returning void here makes every caller enter its body as if
                    // this method had acquired and registered the claim.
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
        // ACQUIRED. Publication must be leak-proof: every caller arms its
        // release try/finally only AFTER this method returns, so any throw
        // between the winning CAS and that arming retained the claim forever
        // (the 08:05/05:58 all-workers-idle wedge class). noteClaim is pure
        // field writes; MAIN_HELD.add can only throw once the main-confinement
        // contract is already broken — release and rethrow, never leak.
        try {
            RegionScheduler.commitSuccessIfHealthy(() -> {
                owner.noteClaim(site);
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

    /**
     * Acquire one new Main-scoped claim without pumping or waiting. Callers
     * which can inherit a scope check {@link #mainHolds} first. A false result
     * owns nothing and must leave the complete callback body unentered.
     */
    public static boolean tryMainClaim(IslandRegistry.PIsland owner) {
        return tryMainClaim(owner, "tryMainClaim");
    }

    /** {@link #tryMainClaim(IslandRegistry.PIsland)} recording {@code site} in the claim ledger. */
    public static boolean tryMainClaim(IslandRegistry.PIsland owner, String site) {
        requireMain("tryMainClaim");
        if (owner.retired || mainHolds(owner) || !claimWithLinked(owner, false)) {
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

    /**
     * The bare claim of Main. It also covers the storage of islands that a mod connects with
     * this one, so none of them may be running ({@link RemoteLinks}). False owns nothing.
     */
    private static boolean claimWithLinked(IslandRegistry.PIsland owner, boolean waits) {
        if (!owner.unitClaim.compareAndSet(false, true)) return false;
        boolean admitted = false;
        try {
            // A chunk callback inside a fence that is still being taken may own the others already.
            admitted = RemoteLinks.admits(owner, waits, other -> mainHolds(other) || mainFenceOwns(other));
        } finally {
            if (!admitted) owner.unitClaim.set(false);
        }
        return admitted;
    }

    /** Exact Main-owned claim; a parked native-service requester lends no authority. */
    public static boolean mainHolds(IslandRegistry.PIsland owner) {
        // A unit that holds a copper container window never lends its ridden body
        // (routeEntityOrdinal): such a body runs under the routed batch's fence, which
        // borrows the whole window from the parked coordinator. A lend therefore never
        // covers another island's claim.
        return owner != null && owner.claimHolder == Thread.currentThread()
                && MAIN_HELD.contains(owner);
    }

    /**
     * This thread's exact global frame owns {@code owner}, by a physical claim
     * or a still-parked coordinator's loan. Acquiring frames are not yet all-island
     * authority, but a chunk callback pumped by acquisition can inherit a claim
     * already stable for that frame rather than wait on Main's own fence.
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

    /** Reentrancy-aware main-side claim for short coherent reads (chunk-packet
     *  builds): no-op when main already holds this island (interaction wrap /
     *  save hooks — the state is already quiescent for us). @return true iff
     *  THIS call took the claim and the caller must {@link #mainRelease}. */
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
    /** Main thread only. @return true if this call took the fence (nested
     *  callers see the exact HELD owner receipt and skip). */
    public static boolean quiesceAllExcept(IslandRegistry.PIsland except) {
        return quiesceAllExcept(except, Long.MAX_VALUE);
    }

    /** Budgeted fence of a caller that may hold a monitor (another mod's command, a nested
     *  dispatch, a JSON-RPC method). A unit that outlasts the budget is waited for, as vanilla
     *  waits for a long tick, unless it waits for a lock of this thread ({@link LockCircle}):
     *  only then release everything taken and report a pre-body ownership miss. The callers
     *  fail-stop on that receipt; they never acknowledge, defer, replay, or skip the vanilla
     *  invocation. The routed batch gives up at its deadline and tries again later. */
    public static boolean quiesceAllExcept(IslandRegistry.PIsland except, long spinBudgetNanos) {
        requireMain("quiesceAllExcept");
        CommandState.forbidInMainWindow("all-island fence");
        // Consume before the landing mixin can pump a separate routed drain.
        // A routed acquisition receives that drain's absolute deadline, not
        // a fresh spin budget after preflight or a nested landing.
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
                java.util.ArrayList<RegionizedServer> levels =
                        new java.util.ArrayList<>(RegionScheduler.publishedLevels());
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
                                    // The coordinator parks in the middle of its unit for a
                                    // routed body. Its park is a claim substitute for that
                                    // body's own fence only: any other fenced Main body would
                                    // run between two stages of the island tick (players
                                    // between their early and late half), where vanilla runs
                                    // nothing. Leave the spin; the frame is given back below.
                                    // With no routed body left to run, the coordinator is
                                    // about to resume: the ordinary wait covers that. A unit
                                    // parked for the player order (at a phase boundary) lends
                                    // its claim to every frame instead: the predicate above.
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
                            // The coordinator takes its call back now and runs on.
                            GlobalFenceFrame returned = frame;
                            frame = null;
                            Throwable cleanup = releaseGlobalFenceFrame(returned, null);
                            if (cleanup != null) FailStops.<RuntimeException>rethrow(cleanup);
                            RegionScheduler.commitSuccessIfHealthy(() -> {});
                            LockSupport.parkNanos(200_000L);
                            continue retry;
                        }
                        if (drainRoutedFirst) {
                            // Run the routed batch so the parked unit can finish, then
                            // acquire again. The drain is unbounded by design and does not
                            // count against a fence budget.
                            long drainStarted = System.nanoTime();
                            GlobalFenceFrame released = frame;
                            frame = null;
                            Throwable cleanup = releaseGlobalFenceFrame(released, null);
                            if (cleanup != null) FailStops.<RuntimeException>rethrow(cleanup);
                            RegionScheduler.commitSuccessIfHealthy(() -> {});
                            drainRoutedBatch();
                            // FIX11: a body the player order defers (PlayerTickOrder.deferRouted)
                            // stays queued over that drain. The frame is given back, so the
                            // islands it waits for run their players; drain again as the bodies
                            // become due (bounded by the deferral's own bound), instead of taking
                            // and returning a frame per attempt.
                            while (island.hasRoutedWaiter() && hasRoutedPending()
                                    && RegionScheduler.poolRunning()) {
                                RegionScheduler.throwWorkerFailureIfAny();
                                drainMainChunkServices();
                                LockSupport.parkNanos(20_000L);
                                drainRoutedBatch();
                            }
                            // Shown by /fabrolia regions debug fallbacks: how often a fence
                            // met an island parked in the middle of its unit.
                            MainFallbackStats.FENCES.increment("retry after a parked routed body");
                            if (deadline != Long.MAX_VALUE) deadline += System.nanoTime() - drainStarted;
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
                                    island.unitClaim.set(false);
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

    /** Between the two readings that prove a {@link LockCircle}. */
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

    /** {@link #runConsoleCommands} inside vanilla's own drain of the console commands; elsewhere {@code commands}. */
    public static Runnable consoleCommandsUnderOneFence(Object server, Runnable commands) {
        return () -> {
            if (ConsoleCommandFenceScope.inDedicatedConsoleInputs(server)) runConsoleCommands(commands);
            else commands.run();
        };
    }

    /**
     * Runs all console commands of one tick under one fence. In vanilla nothing ticks between two of them. With a
     * fence for each command an island behind Main ran its next tick in between, and Main waited for it every time.
     */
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
     * Applies what the islands left to Main before it fenced them: a pearl's landing, the statistic or the
     * advancement of a distant player, a chunk ticket. In vanilla that happened inside their ticks. A console
     * command runs at the end of a tick and a function at the start of the next one, so a {@code /tp}, an
     * {@code /advancement revoke} or a {@code /scoreboard} has to come after it.
     *
     * <p>Only for a command or function that starts at a clean point of Main: inside the call of another mod, this
     * work could change a list that the caller walks through.
     */
    public static void settleHandedOver() {
        requireMain("settleHandedOver");
        if (!fenceWindowHeld()) return;
        RegionScheduler.runSuccessBodyIfHealthy(RegionScheduler::drainMainSafeNow);
        com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBuffer.applyDeferred();
    }

    /**
     * True while a published global frame is only intent, not ownership.
     * Main callbacks which still own their queue entry must defer rather than
     * enter a command/function body against this incomplete capability.
     */
    public static boolean globalFenceTransitionInProgress() {
        GlobalFenceFrame frame = ACTIVE_FENCE;
        return frame != null && frame.phase != GlobalFencePhase.HELD;
    }

    /** Exact-thread reentrancy signal. Acquisition intent and a foreign HELD
     *  frame are both false. A set of outer per-level quiesces is accepted only
     *  when every async level is locally owned by this exact thread. */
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

    /** Publish immediately so no waiter can run a successor before Main sees
     * the first failure. Publication cleanup may be suppressed, never replace
     * the primary which made this generation divergent. */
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
        try {
            owner.clearClaim();
        } catch (Throwable cleanup) {
            failure = publishFatalPreserving(FailStops.mergeFailure(failure, cleanup));
        }
        try {
            owner.unitClaim.set(false);
        } catch (Throwable cleanup) {
            failure = publishFatalPreserving(FailStops.mergeFailure(failure, cleanup));
        }
        if (failure == null) {
            // A pacer attempt refused on this held claim fires at release, not
            // up to one claim-retry period later.
            try {
                TemporalControl.PACER.claimReleased(owner);
            } catch (Throwable cleanup) {
                failure = publishFatalPreserving(cleanup);
            }
        }
        return failure;
    }

    /** Exhaustively release one exact frame.  Skip-claim authority is revoked
     * before the first physical claim; acquisition intent remains until every
     * claim is free, preventing a new autonomous successor in the release gap. */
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
            // A bounded timeout may finish cleanup, then have its post-cleanup
            // success cut observe peer W and enter the outer catch. That second
            // pass has no remaining resource to release.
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
                island.unitClaim.set(false);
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

    /** Release the exact currently-held global frame, if any. */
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

    /** Publish the exact primary to the generation gate and rethrow first-wins. */
    public static void publishAndPropagate(Throwable primary) {
        if (primary == null) throw new NullPointerException("primary");
        Throwable failure = publishFatalPreserving(primary);
        RegionScheduler.throwWorkerFailureIfAny();
        FailStops.<RuntimeException>rethrow(failure);
    }

    /**
     * Terminal fence exit for an exact body.  Passing {@code null} means the
     * body completed normally; otherwise cleanup is exhausted, attached behind
     * that exact primary, and the physical-Main fatal gate is armed before the
     * same first-wins Throwable is rethrown.
     */
    public static void releaseAllExceptAndPropagate(Throwable primary) {
        Throwable failure = releaseAllExcept(primary);
        if (failure == null) {
            try {
                // Claim release is mandatory cleanup, not a success edge. A
                // peer W which won while that cleanup ran must still prevent
                // this fenced command/advancement body from returning normally.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = publishFatalPreserving(peerFailure);
            }
        }
        if (failure != null) publishAndPropagate(failure);
    }
}
