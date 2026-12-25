package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBuffer;
import com.mojang.brigadier.RedirectModifier;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.execution.ChainModifiers;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.CustomModifierExecutor;
import net.minecraft.commands.execution.EntryAction;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.execution.tasks.BuildContexts;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Per-tick datapack roots executed per ownership partition instead of on Main
 * under a global quiesce (docs/ASYNC-ISLANDS.md §12, "Datapacks on island heads").
 *
 * <p>Main publishes a snapshot of ARMED roots each tick: the partitioned
 * {@code #minecraft:tick} roots (after {@code #load} ran) while the tick rate
 * runs normally, and the partitioned 1t self-rearming loops whose TimerQueue
 * callback fired. Every island unit runs the armed roots once per island tick
 * at its function head, for the entities whose {@link FunctionPassMark} it
 * claims; Main runs them for the global remainder at vanilla's function point.
 * Lines whose body is not owner-local escalate on match: the first match of a
 * head hands the rest of that head (with the matches already evaluated) to
 * fenced Main in ONE routed body, still restricted to the head's members. So does
 * a line that granted a reward Main has to give: vanilla gives it before the next line.
 * In a whole tick ({@link #beginTickFunctions}) Main runs every root itself.
 */
public final class IslandFunctionHead {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Functions");

    /**
     * Armed roots of exactly one plan generation; {@code steps} = their lines, tick roots first; {@code resting} =
     * {@link #resting(List)} of them.
     */
    record Armed(FunctionPlan plan, List<FunctionPlan.RootPlan> tickRoots,
                 List<FunctionPlan.RootPlan> loops, boolean mayEscalate, List<Step> steps,
                 Predicate<Entity> resting) {
        Armed(FunctionPlan plan, List<FunctionPlan.RootPlan> tickRoots,
              List<FunctionPlan.RootPlan> loops) {
            this(plan, tickRoots, loops, IslandFunctionHead.steps(tickRoots, loops));
        }

        private Armed(FunctionPlan plan, List<FunctionPlan.RootPlan> tickRoots,
                      List<FunctionPlan.RootPlan> loops, List<Step> steps) {
            this(plan, tickRoots, loops, mayEscalate(tickRoots) || mayEscalate(loops), steps,
                    IslandFunctionHead.resting(steps));
        }

        boolean isEmpty() {
            return tickRoots.isEmpty() && loops.isEmpty();
        }

        /** Some line may need the global fence: ESCALATE, or fake-player inputs to precheck. */
        private static boolean mayEscalate(List<FunctionPlan.RootPlan> roots) {
            for (FunctionPlan.RootPlan root : roots) {
                for (FunctionPlan.LinePlan line : root.lines()) {
                    if (line.kind() == FunctionPlan.LineKind.ESCALATE
                            || (line.kind() == FunctionPlan.LineKind.PARTITION
                                && !line.fakeReads().isEmpty())) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /** One root line to run in a head, in vanilla order. */
    record Step(FunctionPlan.RootPlan root, FunctionPlan.LinePlan line) {}

    private static volatile Armed ARMED = new Armed(FunctionPlan.EMPTY, List.of(), List.of());

    /** Currently armed loops (heads read this snapshot). */
    static List<FunctionPlan.RootPlan> armedLoops() {
        return ARMED.loops();
    }

    /** Main-confined: loops fired by the TimerQueue tick in progress. */
    private static final ArrayList<FunctionPlan.RootPlan> FIRED = new ArrayList<>(4);
    private static FunctionPlan firedPlan;
    /** Main-confined: server tick whose TimerQueue tick completed. */
    private static long timerTickDone = Long.MIN_VALUE;

    /** Island head pass ids are positive; Main uses -(tick + 1). */
    private static final AtomicLong NEXT_ISLAND_PASS = new AtomicLong(1);

    private IslandFunctionHead() {}

    static long mainPassId(MinecraftServer server) {
        return -((long) server.getTickCount()) - 1L;
    }

    // ------------------------------------------------------------------
    // Arming (physical Main)
    // ------------------------------------------------------------------

    /** Main-confined: the server tick whose functions all run on Main ({@link #beginTickFunctions}). */
    private static long wholeTick = Long.MIN_VALUE;

    /** What the server's timer queue has to answer. */
    public interface Timers {
        /** Whether a function that must not overtake the tick functions of the islands is due at {@code time}. */
        boolean fabrolia$orderedFunctionDue(FunctionPlan plan, long time);
    }

    /**
     * Head of the tick tag. Main runs the timers of a tick before any island starts it, and so before the islands'
     * tick functions. When one of those timers changes what a tick function looks at (it resets the score that the
     * function has to find first), all functions of this tick run on Main in vanilla's order: the tag, then the
     * timers. The heads of this tick find nobody left to run them for.
     *
     * @return whether they do
     */
    public static boolean beginTickFunctions(FunctionPlan plan, MinecraftServer server) {
        born = null;
        boolean whole = plan.anyPartitionedTickRoot()
                && ((Timers) server.getScheduledEvents())
                        .fabrolia$orderedFunctionDue(plan, server.overworld().getGameTime() + 1L);
        wholeTick = whole ? server.getTickCount() : Long.MIN_VALUE;
        return whole;
    }

    public static boolean wholeTick(MinecraftServer server) {
        return wholeTick == server.getTickCount();
    }

    /** The tag ran: in a whole tick nobody owes its functions any more, else Main those of the removed players. */
    public static void endTickFunctions(FunctionPlan plan, MinecraftServer server) {
        removedPlayers.clear();
        if (!wholeTick(server)) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player.isRemoved()) removedPlayers.add(player);
            }
            return;
        }
        long pass = mainPassId(server);
        Predicate<Entity> resting = resting(steps(plan.tickRoots, List.copyOf(plan.loops.values())));
        runFencedOnMain(() -> {
            for (ServerLevel level : server.getAllLevels()) {
                level.entityTickList.forEach(e -> ((FunctionPassMark) e).fabrolia$claimFunctionPass(pass));
                if (resting == null) continue;
                RestingEntities.forEach(level, e -> {
                    if (resting.test(e)) ((FunctionPassMark) e).fabrolia$claimRestingPass(pass);
                });
            }
        });
        born = new ArrayList<>();
    }

    /**
     * Main-confined: the players that the tag of this tick found on the player list although their entity is in no
     * level any more ({@link FunctionPartition#removedPlayer}).
     */
    private static final ArrayList<ServerPlayer> removedPlayers = new ArrayList<>(1);

    /** Before the listener tick of {@code player}, under Main's claim of the island it stands in. */
    static void runRemovedPlayerPass(ServerPlayer player) {
        if (removedPlayers.isEmpty() || !removedPlayers.remove(player) || !player.isRemoved()) return;
        Armed armed = ARMED;
        if (armed.isEmpty() || FunctionAnalyzer.plan() != armed.plan()) return;
        entityTicked((FunctionPassMark) player);
        FunctionPartition partition =
                FunctionPartition.removedPlayer(player, RegionScheduler.mainClaimOwnerOf(player));
        runPassOnMain(armed.plan(), armed.steps(), openLate(partition), player.level().getServer());
    }

    /**
     * Main-confined: what selectors can find since the last look, null while nobody asks. A summon is only the usual
     * case; a mob that changed the dimension and a chunk that has just become visible count as well.
     */
    private static ArrayList<Entity> born;

    /** An entity enters its level's lookup (any thread). */
    public static void entityVisible(ServerLevel level, Entity entity) {
        FunctionPartition running = IslandFunctionScope.current();
        if (running != null) running.bornHere(entity);
        ArrayList<Entity> list = born;
        if (list != null && RegionalPlayerEntityTicksV2.isPhysicalServerThread(level.getServer())) list.add(entity);
    }

    /**
     * End of the tick tag: arm the partitioned #tick roots (or nothing). Runs
     * after the tag so a reload's {@code #load} precedes every island's first
     * pass of the new generation.
     */
    public static void publishTickRoots(FunctionPlan plan, boolean arm) {
        if (!arm) {
            ARMED = new Armed(plan, List.of(), List.of());
            return;
        }
        ArrayList<FunctionPlan.RootPlan> roots = new ArrayList<>(plan.tickRoots.size());
        for (FunctionPlan.RootPlan r : plan.tickRoots) if (r.partitioned()) roots.add(r);
        Armed previous = ARMED;
        List<FunctionPlan.RootPlan> loops = previous.plan() == plan ? previous.loops() : List.of();
        ARMED = new Armed(plan, List.copyOf(roots), loops);
    }

    /** Main-confined: inside the server TimerQueue tick. */
    private static boolean timerTickOpen;
    /** Main-confined: a remainder pass of this timer tick took the fence and keeps it. */
    private static boolean timerStickyFence;

    /**
     * Start of the server TimerQueue tick.
     *
     * @return whether this call opened the sticky-fence scope (false when nested
     *         in an open one); only the opener calls {@link #closeTimerTickFence}
     */
    public static boolean beginTimerTick() {
        FIRED.clear();
        firedPlan = null;
        if (timerTickOpen) return false;
        timerTickOpen = true;
        return true;
    }

    /**
     * Whether this timer tick took a sticky remainder fence; clears the marker
     * and the open scope. The caller then owns exactly one
     * {@link IslandCommands#releaseAllExcept} for a {@code true} result.
     */
    public static boolean closeTimerTickFence() {
        boolean held = timerStickyFence;
        timerStickyFence = false;
        timerTickOpen = false;
        return held;
    }

    /** End of the server TimerQueue tick: exactly the loops that fired are armed. */
    public static void endTimerTick(MinecraftServer server) {
        FunctionPlan plan = FunctionAnalyzer.plan();
        List<FunctionPlan.RootPlan> loops = firedPlan == plan ? List.copyOf(FIRED) : List.of();
        Armed previous = ARMED;
        List<FunctionPlan.RootPlan> tick = previous.plan() == plan ? previous.tickRoots() : List.of();
        ARMED = new Armed(plan, tick, loops);
        FIRED.clear();
        firedPlan = null;
        timerTickDone = server.getTickCount();
        mainPass = null;
        if (born != null && wholeTick(server)) {
            // Vanilla's tick functions meet what a timer summons in the next tick.
            for (Entity e : born) ((FunctionPassMark) e).fabrolia$claimFunctionPass(mainPassId(server));
            born = null;
        }
    }

    /** Main-confined: the loop a {@code remove} just disarmed (a replace-schedule re-adds it). */
    private static FunctionPlan.RootPlan lastDisarmed;

    /** {@code /schedule clear} (or any Main removal) of an armed loop disarms it now. */
    public static void timerEventRemoved(String id) {
        Armed armed = ARMED;
        lastDisarmed = null;
        if (rearming || armed.loops().isEmpty()) return;
        ArrayList<FunctionPlan.RootPlan> loops = new ArrayList<>(armed.loops());
        for (FunctionPlan.RootPlan r : armed.loops()) {
            if (r.id().toString().equals(id)) lastDisarmed = r;
        }
        if (loops.removeIf(r -> r.id().toString().equals(id))) {
            ARMED = new Armed(armed.plan(), armed.tickRoots(), List.copyOf(loops));
        }
    }

    /**
     * Main {@code schedule} of a loop right after its removal (vanilla
     * {@code schedule … replace} = remove + schedule): the loop stays armed.
     */
    public static void timerEventScheduled(String id) {
        FunctionPlan.RootPlan root = lastDisarmed;
        lastDisarmed = null;
        if (root == null || rearming || !root.id().toString().equals(id)) return;
        Armed armed = ARMED;
        if (armed.plan() != FunctionAnalyzer.plan() || armed.loops().contains(root)) return;
        ArrayList<FunctionPlan.RootPlan> loops = new ArrayList<>(armed.loops());
        loops.add(root);
        ARMED = new Armed(armed.plan(), armed.tickRoots(), List.copyOf(loops));
    }

    /** Entity tick boundary ({@link FunctionPassMark}). */
    public static void entityTicked(FunctionPassMark entity) {
        entity.fabrolia$functionPassTick();
    }

    /**
     * A due {@code FunctionCallback} of a partitioned loop (physical Main,
     * inside TimerQueue.tick). Instead of executing the function under a
     * fence: the exact re-arm line runs through vanilla (TimerQueue is Main
     * state; {@code schedule … replace} semantics), the loop is armed for the
     * island heads, and Main runs its remainder partition. In a whole tick Main
     * runs the loop itself, for all entities.
     *
     * @return false when the callback must take vanilla's path
     */
    public static boolean dispatchLoopCallback(MinecraftServer server, Identifier id) {
        if (!IslandCommands.requiresMainFence()) return false;
        FunctionPlan plan = FunctionAnalyzer.plan();
        FunctionPlan.RootPlan root = plan.partitionedLoop(id);
        if (root == null) return false;
        CommandFunction<CommandSourceStack> current = server.getFunctions().get(id).orElse(null);
        if (current != root.function()) return false;
        if (firedPlan != plan) {
            FIRED.clear();
            firedPlan = plan;
        }
        if (!FIRED.contains(root)) FIRED.add(root);
        if (wholeTick(server)) return false;
        CommandSourceStack source = server.getFunctions().getGameLoopSender();
        for (FunctionPlan.LinePlan line : root.lines()) {
            if (line.kind() == FunctionPlan.LineKind.REARM) runRearm(line, source);
        }
        runMainPartition(root, server);
        return true;
    }

    /** True when {@code id} is a loop the TimerQueue dispatch re-arms without a fence. */
    public static boolean islandLoop(MinecraftServer server, Identifier id) {
        if (!IslandCommands.requiresMainFence()) return false;
        FunctionPlan.RootPlan root = FunctionAnalyzer.plan().partitionedLoop(id);
        return root != null && server.getFunctions().get(id).orElse(null) == root.function();
    }

    /** Partitioned/escalating lines of the tick roots, then of the loops, in order. */
    private static List<Step> steps(List<FunctionPlan.RootPlan> tickRoots, List<FunctionPlan.RootPlan> loops) {
        ArrayList<Step> out = new ArrayList<>();
        addSteps(out, tickRoots);
        addSteps(out, loops);
        return List.copyOf(out);
    }

    /**
     * Which of the {@link RestingEntities} lines can ask for: null when every line fans out over players, which
     * never rest. The types alone decide it here, the selectors themselves look at each line's turn.
     */
    private static Predicate<Entity> resting(List<Step> steps) {
        ArrayList<EntitySelector> selectors = new ArrayList<>();
        for (Step step : steps) {
            if (step.line().fanOut().includesEntities()) selectors.add(step.line().fanOut());
        }
        if (selectors.isEmpty()) return null;
        return e -> {
            for (EntitySelector selector : selectors) {
                if (selector.type.tryCast(e) != null) return true;
            }
            return false;
        };
    }

    private static void addSteps(ArrayList<Step> out, List<FunctionPlan.RootPlan> roots) {
        for (FunctionPlan.RootPlan root : roots) {
            for (FunctionPlan.LinePlan line : root.lines()) {
                if (line.kind() == FunctionPlan.LineKind.PARTITION
                        || line.kind() == FunctionPlan.LineKind.ESCALATE) {
                    out.add(new Step(root, line));
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Island head (coordinator, under the unit claim)
    // ------------------------------------------------------------------

    static void runIslandHead(RegionizedServer rs, IslandRegistry.PIsland island) {
        Armed armed = ARMED;
        if (armed.isEmpty() || FunctionAnalyzer.plan() != armed.plan()) return;
        List<Step> steps = armed.steps();
        if (steps.isEmpty()) return;
        MinecraftServer server = rs.level.getServer();
        FunctionPartition partition = FunctionPartition.island(rs, island, armed.resting());
        FunctionPartition.Pass pass = openLate(partition);
        if (pass.isEmpty()) return;
        CommandSourceStack source = server.getFunctions().getGameLoopSender();
        // FIX11 c2 (review B1): one read-side hold for the whole pass. A command-state writer (an
        // inline command block, the Main window) lands before or after the pass, never between two
        // of its lines; vanilla runs each function whole. Each line's own read re-enters it. The
        // hold ends before the escalation parks for Main.
        long held0 = System.nanoTime();
        Escalation esc = CommandState.readValue(() -> runPassLines(armed.plan(), steps, source, pass, server));
        if (CommandState.ENABLED) CommandState.notePassHold(System.nanoTime() - held0);
        if (esc == null || esc == Escalation.STALE) {
            if (esc == null) RegionScheduler.throwWorkerFailureIfAny();
            return;
        }
        // FIX11 c3 (C): the escalated lines run on Main and can observe players (PlayerTickOrder).
        PlayerTickOrder.noteObserver(island);
        IslandCommands.routeFencedIslandBody(rs, island, "function head from " + esc.label(), () -> {
            IslandFunctionScope.runUnscoped(() -> runRemainderFenced(
                    armed.plan(), steps, esc.from(), esc.matches(), esc.aborted(), pass, server));
            return true;
        });
        RegionScheduler.throwWorkerFailureIfAny();
    }

    /** The pass of an island's head, of an entity tree that Main ticks or of a removed player. */
    private static FunctionPartition.Pass openLate(FunctionPartition partition) {
        FunctionPartition.Pass pass = partition.open(NEXT_ISLAND_PASS.getAndIncrement(), false);
        pass.late = true;
        return pass;
    }

    /**
     * Runs {@code body}, a part of {@code step} (null: of none), with the game time vanilla has there: it runs
     * the {@code #minecraft:tick} functions before the level advances it, and the timer queue's loops after that.
     */
    private static <R> R atItsTime(FunctionPartition.Pass pass, Step step, MinecraftServer server, Supplier<R> body) {
        return pass.late && step != null && step.root().role() == FunctionPlan.Role.TICK
                ? IslandClock.callBeforeTick(server, body) : body.get();
    }

    /**
     * The first line of a pass that must run fenced on Main, with the state the remainder needs. {@code matches} is
     * null when only the rewards of the line before it send the pass there.
     */
    record Escalation(int from, List<List<Entity>> matches, FunctionPlan.RootPlan aborted, String label) {
        /** The library was swapped during the pass: nothing more runs. */
        static final Escalation STALE = new Escalation(-1, null, null, null);
    }

    /** The lines of one pass up to the first escalation (null: the pass ran whole). */
    static Escalation runPassLines(FunctionPlan plan, List<Step> steps, CommandSourceStack source,
                                   FunctionPartition.Pass pass, MinecraftServer server) {
        FunctionPlan.RootPlan aborted = null;
        for (int i = 0; i < steps.size(); i++) {
            // The library swap holds the global fence while islands are live:
            // a head never straddles it, but a parked one may observe it.
            if (FunctionAnalyzer.plan() != plan) return Escalation.STALE;
            Step step = steps.get(i);
            if (step.root() == aborted) continue;
            List<List<Entity>> matches = null;
            try {
                matches = atItsTime(pass, step, server, () -> partitionStep(step.line(), source, pass, server));
            } catch (RuntimeException failure) {
                functionFailure(step.root(), failure);
                aborted = step.root();
            }
            pass.adoptBorn();
            if (pass.partition.takeOwedRewards() || matches != null) {
                return new Escalation(matches != null ? i : i + 1, matches, aborted,
                        step.root().id() + ":" + step.line().sourceLine());
            }
        }
        return null;
    }

    /**
     * One step of a non-fenced pass: PARTITION lines run in place (owner-local
     * scope); returns the fan-out matches when the line must run fenced on
     * Main instead (an ESCALATE match, or a PARTITION line whose fake-player
     * inputs do not exist yet — vanilla would create them), null otherwise.
     */
    private static List<List<Entity>> partitionStep(FunctionPlan.LinePlan line, CommandSourceStack source,
                                                    FunctionPartition.Pass pass, MinecraftServer server) {
        // Design 12: the fake-score pre-check and the line it admits read command state as one
        // step against inline command-state writers (CommandState).
        return CommandState.readValue(() -> partitionStepRead(line, source, pass, server));
    }

    private static List<List<Entity>> partitionStepRead(FunctionPlan.LinePlan line, CommandSourceStack source,
                                                        FunctionPartition.Pass pass, MinecraftServer server) {
        if (line.kind() == FunctionPlan.LineKind.PARTITION
                && fakeScoresPresent(line, server.getScoreboard())) {
            IslandFunctionScope.run(pass.partition, () -> runLine(line, source, fanOutOf(pass)));
            return null;
        }
        Object[] result = new Object[1];
        IslandFunctionScope.run(pass.partition, () -> result[0] = evaluateFanOut(line, source, pass));
        @SuppressWarnings("unchecked")
        List<List<Entity>> matches = (List<List<Entity>>) result[0];
        for (List<Entity> m : matches) if (!m.isEmpty()) return matches;
        return null;
    }

    /**
     * Fenced Main: the rewards that the pass has granted, the escalated line with
     * the matches its partition already evaluated (one evaluation: random predicates
     * are not re-rolled; null: none yet), then the rest of that head's steps over
     * the same members and those that each line adds to the world.
     */
    private static void runRemainderFenced(FunctionPlan plan, List<Step> steps, int from,
                                           List<List<Entity>> firstMatches,
                                           FunctionPlan.RootPlan aborted,
                                           FunctionPartition.Pass pass, MinecraftServer server) {
        if (FunctionAnalyzer.plan() != plan) {
            return;
        }
        CommandSourceStack source = server.getFunctions().getGameLoopSender();
        FunctionPlan.RootPlan abortedRoot = aborted;
        pass.fenced = true;
        ArrayList<Entity> outer = born;
        born = new ArrayList<>();
        try {
            // The line before the first one here has granted them.
            atItsTime(pass, from > 0 ? steps.get(from - 1) : null, server, () -> {
                AdvancementBuffer.applyHere();
                return null;
            });
            pass.adopt(born);
            born.clear();
            for (int j = from; j < steps.size(); j++) {
                Step step = steps.get(j);
                if (step.root() == abortedRoot) continue;
                FanOut members = j == from && firstMatches != null
                        ? fixedFanOut(firstMatches, pass.partition.holdsRemoved()) : fanOutOf(pass);
                try {
                    atItsTime(pass, step, server, () -> {
                        runLine(step.line(), source, members);
                        return null;
                    });
                } catch (RuntimeException failure) {
                    functionFailure(step.root(), failure);
                    abortedRoot = step.root();
                }
                pass.adopt(born);
                born.clear();
            }
        } finally {
            born = outer;
        }
    }

    // ------------------------------------------------------------------
    // Main remainder partition (physical Main)
    // ------------------------------------------------------------------

    /** Main's share of an island root, at the vanilla function point. */
    public static void runMainPartition(FunctionPlan.RootPlan root, MinecraftServer server) {
        Predicate<Entity> resting = resting(steps(List.of(root), List.of()));
        runMainPass(List.of(root), FunctionPartition.main(server, resting), mainPassId(server), true, server);
    }

    /**
     * Async OFF flip of {@code level} (islands quiescent: the flip ran under
     * every island claim of the level, {@code RegionizedServer
     * .switchToWallUnderQuiesce}, and no later unit of this level enters a body):
     * entities that ticked on retired islands after their last island head owe this tick's pass,
     * which Main skipped for them at the tick tag. Loops are included only when
     * this tick's TimerQueue already ran (otherwise its Main remainder covers
     * the now non-async level).
     */
    public static void catchUpRetiredIslands(ServerLevel level) {
        MinecraftServer server = level.getServer();
        Armed armed = ARMED;
        if (armed.isEmpty() || FunctionAnalyzer.plan() != armed.plan()) return;
        ArrayList<FunctionPlan.RootPlan> roots = new ArrayList<>(armed.tickRoots());
        if (timerTickDone == server.getTickCount()) roots.addAll(armed.loops());
        if (roots.isEmpty()) return;
        runMainPass(roots, FunctionPartition.mainLevel(server, level), mainPassId(server), false, server);
    }

    /** Main-confined: the last pass of the functions that Main runs one by one in a tick. */
    private static FunctionPartition.Pass mainPass;

    private static void runMainPass(List<FunctionPlan.RootPlan> roots, FunctionPartition.MainPartition partition,
                                    long passId, boolean acceptSame, MinecraftServer server) {
        // Claim first: an entity claimed here cannot be passed by an island
        // head until its next tick. Members that live in an async level (lazy
        // index moves can put an island-ticked entity into a global region;
        // the OFF catch-up runs before the rebuild retires the old topology) run
        // under the global fence, so no body overlaps an island tick.
        FunctionPartition.Pass pass = partition.open(passId, acceptSame);
        if (acceptSame) {
            if (mainPass != null) pass.rejoin(mainPass);
            mainPass = pass;
        }
        if (pass.isEmpty()) return;
        boolean fence = IslandCommands.requiresMainFence() && !IslandCommands.fenceWindowHeld()
                && partition.hasAsyncLevelMember(pass);
        if (!fence) {
            runMainPassMembers(roots, pass, server);
            return;
        }
        if (com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBatchScope.active()) {
            // Tick-head window (#tick tag): one sticky fence for every remainder
            // pass of the tag instead of one quiesce per root; the window's end
            // releases it. Root order and bodies are unchanged.
            com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBatchScope
                    .ensureFunctionRemainderFence();
            RegionScheduler.runSuccessBodyIfHealthy(() -> runMainPassMembers(roots, pass, server));
            return;
        }
        if (timerTickOpen) {
            // Server TimerQueue tick: the first remainder pass that needs the
            // fence keeps it until the end of this queue tick, so further loops
            // and callbacks of the same tick run inline under it.
            if (!IslandCommands.quiesceAllExcept(null)) {
                if (IslandCommands.requiresMainFence() && !IslandCommands.fenceWindowHeld()) {
                    IslandCommands.publishAndPropagate(new IllegalStateException(
                            "could not fence the Main function remainder pass"));
                    return;
                }
                runMainPassMembers(roots, pass, server);
                return;
            }
            // Armed before the body: the timer tick's end owns the release.
            timerStickyFence = true;
            IslandCommands.settleHandedOver();
            RegionScheduler.runSuccessBodyIfHealthy(() -> runMainPassMembers(roots, pass, server));
            return;
        }
        if (!IslandCommands.quiesceAllExcept(null)) {
            if (IslandCommands.requiresMainFence() && !IslandCommands.fenceWindowHeld()) {
                IslandCommands.publishAndPropagate(new IllegalStateException(
                        "could not fence the Main function remainder pass"));
                return;
            }
            runMainPassMembers(roots, pass, server);
            return;
        }
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> runMainPassMembers(roots, pass, server));
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        IslandCommands.releaseAllExceptAndPropagate(failure);
    }

    private static void runMainPassMembers(List<FunctionPlan.RootPlan> roots,
                                           FunctionPartition.Pass pass, MinecraftServer server) {
        runPassOnMain(FunctionAnalyzer.plan(), steps(roots, List.of()), pass, server);
    }

    /**
     * A pass on Main: line by line with its own members, and all that follows an escalate match under the fence, so
     * that neither a tick nor the members' next pass overtakes it. With the fence held already, all of it.
     */
    private static void runPassOnMain(FunctionPlan plan, List<Step> steps, FunctionPartition.Pass pass,
                                      MinecraftServer server) {
        if (IslandCommands.fenceWindowHeld()) {
            IslandFunctionScope.runUnscoped(() -> runRemainderFenced(plan, steps, 0, null, null, pass, server));
            return;
        }
        Escalation esc = runPassLines(plan, steps, server.getFunctions().getGameLoopSender(), pass, server);
        if (esc == null || esc == Escalation.STALE) return;
        runFencedOnMain(() -> runRemainderFenced(plan, steps, esc.from(), esc.matches(), esc.aborted(), pass, server));
    }

    // ------------------------------------------------------------------
    // Main-sync entities (physical Main, inside the MAIN_SYNC body)
    // ------------------------------------------------------------------

    /**
     * An entity tree whose tick physical Main runs (MAIN_SYNC lane, under its
     * island's claim or in the global lane) and of which some member no pass
     * took since its last tick: run the armed roots for those members now,
     * before the tick body. Covers Main-owned players (an island head never
     * runs them: strict C1), players riding a Main-ticked vehicle, and entities
     * whose queued Main tick lagged behind their island's next head.
     * Owner-local lines run here; an escalate match runs the rest of this pass
     * inline under the global fence (islands Main holds count as quiescent).
     */
    public static void runMainSyncEntityPass(Entity root, IslandRegistry.PIsland heldIsland,
                                             MinecraftServer server) {
        Armed armed = ARMED;
        if (armed.isEmpty() || FunctionAnalyzer.plan() != armed.plan()) return;
        // Cheap common case first: the island head already took every member.
        if (!treeOwed(root)) return;
        FunctionPartition partition = FunctionPartition.mainSyncTree(root, heldIsland);
        FunctionPartition.Pass pass = openLate(partition);
        if (pass.isEmpty()) return;
        runPassOnMain(armed.plan(), armed.steps(), pass, server);
    }

    /**
     * Whether the MAIN_SYNC body of {@code root} would run a function pass that
     * may need the global fence (entity-phase pumps postpone such bodies).
     */
    public static boolean mainSyncPassMayEscalate(Entity root) {
        Armed armed = ARMED;
        return armed.mayEscalate() && !armed.isEmpty()
                && FunctionAnalyzer.plan() == armed.plan() && treeOwed(root);
    }

    /** Some member of {@code root}'s tree owes a pass (no allocation for a lone entity). */
    private static boolean treeOwed(Entity root) {
        if (((FunctionPassMark) root).fabrolia$functionPassOwed()) return true;
        if (root.getPassengers().isEmpty()) return false;
        for (Entity e : root.getPassengers()) {
            if (treeOwed(e)) return true;
        }
        return false;
    }

    private static void runFencedOnMain(Runnable body) {
        if (!IslandCommands.requiresMainFence() || IslandCommands.fenceWindowHeld()) {
            IslandFunctionScope.runUnscoped(body);
            return;
        }
        if (!IslandCommands.quiesceAllExcept(null)) {
            if (IslandCommands.requiresMainFence() && !IslandCommands.fenceWindowHeld()) {
                IslandCommands.publishAndPropagate(new IllegalStateException(
                        "could not fence an escalated function line"));
            }
            IslandFunctionScope.runUnscoped(body);
            return;
        }
        // The caller logs a line that throws and goes on, as vanilla does with the function.
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> outcome.run(() -> IslandFunctionScope.runUnscoped(body)));
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        IslandCommands.releaseAllExceptAndPropagate(failure);
        outcome.get();
    }

    // ------------------------------------------------------------------
    // One line of one pass
    // ------------------------------------------------------------------

    /** The fan-out selection of one line, per prefix source. */
    @FunctionalInterface
    public interface FanOut {
        List<Entity> select(int prefixSource, FunctionPlan.LinePlan line, CommandSourceStack source)
                throws CommandSyntaxException;
    }

    public static FanOut fanOutOf(FunctionPartition.Pass pass) {
        return (index, line, source) -> pass.select(line.fanOut(), source);
    }

    /** Matches already evaluated by the partition, replayed by prefix-source index. */
    public static FanOut fixedFanOut(List<List<Entity>> matches) {
        return fixedFanOut(matches, false);
    }

    private static FanOut fixedFanOut(List<List<Entity>> matches, boolean removedToo) {
        return (index, line, source) -> {
            if (index >= matches.size()) {
                throw new IllegalStateException("escalated line " + line.text()
                        + " produced more prefix sources than its partition evaluated");
            }
            List<Entity> out = new ArrayList<>(matches.get(index).size());
            for (Entity e : matches.get(index)) if (removedToo || !e.isRemoved()) out.add(e);
            return out;
        };
    }

    /** Fake-player scores the line reads already exist and name no online player. */
    static boolean fakeScoresPresent(FunctionPlan.LinePlan line, Scoreboard scoreboard) {
        for (FunctionEffects.FakeScore fake : line.fakeReads()) {
            Objective objective = scoreboard.getObjective(fake.objective());
            if (objective == null) return false;
            if (FunctionPlayerSnapshot.isOnlinePlayerName(fake.holder())) return false;
            if (scoreboard.getPlayerScoreInfo(ScoreHolder.forNameOnly(fake.holder()), objective) == null) {
                return false;
            }
        }
        return true;
    }

    /** The line's fan-out over this pass, per prefix source (evaluated once). */
    public static List<List<Entity>> evaluateFanOut(FunctionPlan.LinePlan line, CommandSourceStack root,
                                                    FunctionPartition.Pass pass) {
        ArrayList<List<Entity>> out = new ArrayList<>();
        execute(root, (context, frame) -> {
            List<CommandSourceStack> sources = prefixSources(line, root, context, new ChainModifiers[1]);
            if (sources == null) return;
            for (CommandSourceStack s : sources) {
                try {
                    out.add(pass.select(line.fanOut(), s));
                } catch (CommandSyntaxException e) {
                    // The execution reports it; a failing selector selects nothing.
                    out.add(List.of());
                }
            }
        });
        return out;
    }

    /** Sources after the prefix stages (before the fan-out); null = stop. */
    private static List<CommandSourceStack> prefixSources(FunctionPlan.LinePlan line,
                                                          CommandSourceStack root,
                                                          ExecutionContext<CommandSourceStack> context,
                                                          ChainModifiers[] modifiersOut) {
        ChainModifiers modifiers = ChainModifiers.DEFAULT;
        ContextChain<CommandSourceStack> stage = line.chain();
        List<CommandSourceStack> sources = List.of(root);
        for (int i = 0; i < line.fanOutStage(); i++) {
            CommandContext<CommandSourceStack> c = stage.getTopContext();
            if (c.isForked()) modifiers = modifiers.setForked();
            sources = runModifier(c, sources, modifiers, root, context, context.forkLimit());
            if (sources == null) return null;
            stage = stage.nextStage();
        }
        modifiersOut[0] = modifiers;
        return sources;
    }

    /**
     * Vanilla {@code BuildContexts.execute} for one root line with the fan-out
     * stage evaluated by {@code fanOut}: prefix modifiers with the game-loop
     * source, then {@code execute as} semantics ({@code source.withEntity(e)}
     * per selected entity, forked), then the rest of the exact parsed chain as
     * a vanilla continuation.
     */
    public static void runLine(FunctionPlan.LinePlan line, CommandSourceStack root, FanOut fanOut) {
        execute(root, (context, frame) -> runLineEntered(line, root, fanOut, context, frame));
    }

    private static void runLineEntered(FunctionPlan.LinePlan line, CommandSourceStack root, FanOut fanOut,
                                       ExecutionContext<CommandSourceStack> context, Frame frame) {
        ChainModifiers[] modifiersOut = new ChainModifiers[1];
        List<CommandSourceStack> sources = prefixSources(line, root, context, modifiersOut);
        if (sources == null) return;
        ChainModifiers modifiers = modifiersOut[0];
        ContextChain<CommandSourceStack> stage = line.chain();
        for (int i = 0; i < line.fanOutStage(); i++) stage = stage.nextStage();
        CommandContext<CommandSourceStack> fan = stage.getTopContext();
        if (fan.isForked()) modifiers = modifiers.setForked();
        context.incrementCost();
        int forkLimit = context.forkLimit();
        ArrayList<CommandSourceStack> next = new ArrayList<>();
        boolean forked = modifiers.isForked();
        for (int index = 0; index < sources.size(); index++) {
            CommandSourceStack s = sources.get(index);
            try {
                List<Entity> selected = fanOut.select(index, line, s);
                if (next.size() + selected.size() >= forkLimit) {
                    root.handleError(BuildContexts.ERROR_FORK_LIMIT_REACHED.create(forkLimit),
                            forked, context.tracer());
                    return;
                }
                for (Entity e : selected) next.add(s.withEntity(e));
            } catch (CommandSyntaxException e) {
                s.handleError(e, forked, context.tracer());
                if (!forked) return;
            }
        }
        if (next.isEmpty()) return;
        new BuildContexts.Continuation<>(line.text(), stage.nextStage(), modifiers, root, next)
                .execute(context, frame);
    }

    /** {@code BuildContexts.execute}'s per-stage modifier step; null = stop. */
    private static List<CommandSourceStack> runModifier(
            CommandContext<CommandSourceStack> c, List<CommandSourceStack> sources,
            ChainModifiers modifiers, CommandSourceStack root,
            ExecutionContext<CommandSourceStack> context, int forkLimit) {
        RedirectModifier<CommandSourceStack> modifier = c.getRedirectModifier();
        if (modifier instanceof CustomModifierExecutor<?>) {
            // The planner classifies these GLOBAL; reaching here is a plan bug.
            throw new IllegalStateException("custom modifier before a function fan-out: " + c.getInput());
        }
        if (modifier == null) return sources;
        context.incrementCost();
        boolean forked = modifiers.isForked();
        ArrayList<CommandSourceStack> next = new ArrayList<>();
        for (CommandSourceStack s : sources) {
            try {
                var produced = ContextChain.runModifier(c, s, (ctx, ok, r) -> { }, forked);
                if (next.size() + produced.size() >= forkLimit) {
                    root.handleError(BuildContexts.ERROR_FORK_LIMIT_REACHED.create(forkLimit),
                            forked, context.tracer());
                    return null;
                }
                next.addAll(produced);
            } catch (CommandSyntaxException e) {
                s.handleError(e, forked, context.tracer());
                if (!forked) return null;
            }
        }
        return next.isEmpty() ? null : next;
    }

    /** A root line runs in a function frame (vanilla CallFunction depth 1). */
    private static void execute(CommandSourceStack root, EntryAction<CommandSourceStack> action) {
        Commands.executeCommandInContext(root, context -> context.queueNext(new CommandQueueEntry<>(
                new Frame(1, CommandResultCallback.EMPTY, context.frameControlForDepth(1)), action)));
    }

    /** The loop's own {@code schedule function <self> 1t} through vanilla. */
    static void runRearm(FunctionPlan.LinePlan line, CommandSourceStack source) {
        rearming = true;
        try {
            execute(source, line.entry().bind(source));
        } finally {
            rearming = false;
        }
    }

    /** Main-confined: the loop's own {@code schedule … replace} removal is not a disarm. */
    private static boolean rearming;

    /**
     * Vanilla {@code ServerFunctionManager.execute} logs and drops a failing
     * function. A guard violation already published the generation's fatal,
     * which wins here.
     */
    private static void functionFailure(FunctionPlan.RootPlan root, RuntimeException failure) {
        RegionScheduler.throwWorkerFailureIfAny();
        LOGGER.warn("Failed to execute function {}", root.id(), failure);
    }
}
