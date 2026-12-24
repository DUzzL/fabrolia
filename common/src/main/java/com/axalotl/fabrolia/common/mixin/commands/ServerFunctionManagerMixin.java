package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBatchScope;
import com.axalotl.fabrolia.common.regions.CommandState;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.FunctionAnalyzer;
import com.axalotl.fabrolia.common.regions.FunctionLibraryAnalysisAccess;
import com.axalotl.fabrolia.common.regions.FunctionPartition;
import com.axalotl.fabrolia.common.regions.FunctionTickTagAccess;
import com.axalotl.fabrolia.common.regions.IslandFunctionHead;
import com.axalotl.fabrolia.common.regions.IslandFunctionScope;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A8 — one fence per datapack FUNCTION execution (tick tag, /function,
 * schedules): the whole function body runs under a single quiesce window
 * instead of one per contained command (performPrefixedCommand's fence skips
 * via the fenceWindowHeld reentrancy check). Vanilla's single invocation is
 * preserved in the current call; no function copy is moved to another tick.
 *
 * <p><b>Bounded fence (2026-07-17 deadlock redesign):</b> main may reach this
 * wrap holding vanilla monitors (an advancement reward function fired from
 * inside a synchronized trigger was the production three-way deadlock:
 * main → unit claim → entity barrier → worker → trigger monitor → main).
 * A nested/monitor-bearing invocation gets one bounded quiesce attempt; an
 * ownership miss is fatal because returning and replaying the function later
 * would let its current caller continue without the vanilla body. Tick-tag and
 * scheduled-event dispatch start at proven clean Main points and therefore
 * wait unboundedly for the fence instead of dropping or coalescing a logical
 * invocation. The deferred advancement batch is another proven clean Main
 * point: its entity barrier and trigger/advancement monitors have completed
 * before the serial reward body is entered.
 *
 * <p><b>Per-tick roots on island heads:</b> {@code #minecraft:tick} roots the
 * active {@code FunctionPlan} partitions are armed here for the island heads;
 * Main runs only their remainder partition, without a fence, and only
 * Main-resident roots ask the tick-head window for the global fence. On a
 * region worker (C3) only plan-proven owner-local bodies run, inside their
 * partition's ownership guards; anything else is a fail-stop.
 */
@Mixin(ServerFunctionManager.class)
public abstract class ServerFunctionManagerMixin implements FunctionTickTagAccess {

    // Seconds, not 50 ms (audit D-01): a unit running past the budget fail-stopped
    // the server for an ordinary command (OP sign click, mod server.execute, a
    // nested managedBlock drain) under load, with production units at 37-100 ms.
    // The quiesce pumps Main's chunk services while it waits, as mainClaim does;
    // a real deadlock against a foreign monitor still ends in the fail-stop, well
    // before the vanilla watchdog.
    @org.spongepowered.asm.mixin.Unique
    private static final long FENCE_TRY_NANOS = 5_000_000_000L;

    @org.spongepowered.asm.mixin.Unique
    private boolean fabrolia$inTickTag;

    @Override
    public boolean fabrolia$inTickTag() {
        return fabrolia$inTickTag;
    }

    /** True while the {@code #minecraft:tick} tag itself (not {@code #load}) executes. */
    @org.spongepowered.asm.mixin.Unique
    private boolean fabrolia$inTickFunctionsTag;

    @org.spongepowered.asm.mixin.Shadow @org.spongepowered.asm.mixin.Final
    private MinecraftServer server;
    @org.spongepowered.asm.mixin.Shadow
    private java.util.List<CommandFunction<CommandSourceStack>> ticking;
    @org.spongepowered.asm.mixin.Shadow
    private boolean postReload;

    /** Initial boot installs an already-sealed candidate library and its plan. */
    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$activateInitialFunctionAnalysis(
            MinecraftServer server, ServerFunctionLibrary library, CallbackInfo ci) {
        FunctionAnalyzer.Prepared prepared =
                ((FunctionLibraryAnalysisAccess) library).fabrolia$preparedFunctionAnalysis();
        FunctionAnalyzer.activateInitial(prepared,
                FunctionAnalyzer.plan(prepared, library, server));
        fabrolia$resolveRewardFunctions(server);
    }

    /**
     * Vanilla's {@code CacheableFunction} resolves lazily through plain fields;
     * island owners award concurrently, so every reward function of the active
     * advancements is resolved here, on Main, before islands can award (boot,
     * or inside the fenced library swap).
     */
    @org.spongepowered.asm.mixin.Unique
    private void fabrolia$resolveRewardFunctions(MinecraftServer server) {
        ServerFunctionManager self = (ServerFunctionManager) (Object) this;
        for (net.minecraft.advancements.AdvancementHolder holder
                : server.getAdvancements().getAllAdvancements()) {
            holder.value().rewards().function().ifPresent(f -> f.get(self));
        }
    }

    /**
     * Reload's library swap and metadata activation are one fair write-side
     * transaction. The Prepared snapshot was fully allocated by the reload
     * listener and the plan is resolved against the new generation's tags and
     * registries before the write lock. With async islands live the swap also
     * holds the global fence: no island head is inside a function pass of the
     * old generation while its library is replaced.
     */
    @WrapMethod(method = "replaceLibrary", require = 1, allow = 1)
    private void fabrolia$replaceLibraryAndAnalysis(
            ServerFunctionLibrary library, Operation<Void> original) {
        FunctionAnalyzer.Prepared prepared =
                ((FunctionLibraryAnalysisAccess) library)
                        .fabrolia$preparedFunctionAnalysis();
        com.axalotl.fabrolia.common.regions.FunctionPlan plan =
                FunctionAnalyzer.plan(prepared, library, this.server);
        if (!IslandCommands.requiresMainFence() || IslandCommands.fenceWindowHeld()) {
            FunctionAnalyzer.replaceAndActivate(prepared, plan,
                    () -> { original.call(library); fabrolia$resolveRewardFunctions(this.server); });
            return;
        }
        if (!IslandCommands.quiesceAllExcept(null)) {
            if (IslandCommands.requiresMainFence() && !IslandCommands.fenceWindowHeld()) {
                IslandCommands.publishAndPropagate(new IllegalStateException(
                        "could not fence the function library replacement"));
                return;
            }
            FunctionAnalyzer.replaceAndActivate(prepared, plan,
                    () -> { original.call(library); fabrolia$resolveRewardFunctions(this.server); });
            return;
        }
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> FunctionAnalyzer.replaceAndActivate(
                    prepared, plan, () -> {
                        original.call(library);
                        fabrolia$resolveRewardFunctions(this.server);
                    }));
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        IslandCommands.releaseAllExceptAndPropagate(failure);
    }

    /** Tick-tag window marker (main-confined): execute() calls inside tick()
     *  start from a clean Main stack and may wait for an unbounded fence.
     *  Also the once-per-tick advancement window: frameless main awards,
     *  worker-side direct mutations and the island worker lane apply here
     *  (tick head, no monitors held) under ONE sticky fence which the tick
     *  functions then share instead of each quiescing every island again. */
    @WrapMethod(method = "tick")
    private void fabrolia$markTickTag(Operation<Void> original) {
        if (com.axalotl.fabrolia.common.regions.ClockTrace.ENABLED) {
            com.axalotl.fabrolia.common.regions.ClockTrace.mainEdge("head");
        }
        boolean[] window = new boolean[1];
        Throwable failure = null;
        try {
            // The window drain clears its scheduled marker before applying the
            // drained batch. Its own leading health read cannot linearize that
            // mutation against a peer W, so admit the complete drain here.
            // Mirrors vanilla tick(): functions run only while the tick rate
            // runs normally; the load tag runs once after a reload. Partitioned
            // #tick roots are island-head work (armed after the tag, so a
            // reload's #load precedes their first island pass), so only
            // Main-resident roots ask the window for the global fence.
            boolean runs = this.server.tickRateManager().runsNormally();
            boolean islands = IslandCommands.requiresMainFence();
            com.axalotl.fabrolia.common.regions.FunctionPlan plan = FunctionAnalyzer.plan();
            var tagProof = runs && islands && !this.postReload && CommandState.FUNCTIONS_ENABLED
                    ? plan.commandStateTickTag(this.ticking) : null;
            boolean functionsQueued = runs && (this.postReload
                    || (tagProof == null && fabrolia$mainResidentTicking(plan, islands)));
            boolean mainRoots = runs && islands && fabrolia$anyMainResidentRoot(plan);
            // FIX11 c4 (C): vanilla runs the #tick roots after every player's doTick of the last
            // tick. When a Main-resident root can observe a player, wait (bounded) for the player
            // islands. Not inside a success body: its causal token would make the wait's drains
            // skip; a failure lands in the catch below like the window's.
            com.axalotl.fabrolia.common.regions.PlayerTickOrder.beforeMainHead(this.server,
                    mainRoots && fabrolia$mainRootObservesPlayers(plan));
            // FIX11 c2 (B): the Main-resident roots (and a reload's #load) run before every block
            // tick of this tick in vanilla: their fence or window lands as a head write.
            com.axalotl.fabrolia.common.regions.OrderIds.functionTickBegins(
                    runs && islands && (this.postReload || mainRoots));
            RegionScheduler.runSuccessBodyIfHealthy(() -> window[0] =
                    com.axalotl.fabrolia.common.parallelised.advancement
                            .AdvancementBuffer.beginTickHeadWindow(functionsQueued));
            fabrolia$inTickTag = true;
            boolean grouped = window[0] && tagProof != null && !IslandCommands.fenceWindowHeld()
                    && IslandCommands.requiresMainFence();
            var executionPlan = FunctionAnalyzer.plan();
            Runnable tickTag = () -> original.call();
            if (grouped && !CommandState.tryMainTickTag(tagProof,
                    () -> !this.postReload
                            && FunctionAnalyzer.plan().commandStateTickTag(this.ticking) == tagProof,
                    tickTag)) {
                // Refused claims/lock/bounds or a reload pumped while acquiring:
                // fence before entering tick(), so vanilla obtains the current
                // load and tick tags, never a captured stale collection.
                AdvancementBatchScope.ensureFunctionRemainderFence();
                executionPlan = FunctionAnalyzer.plan();
                grouped = false;
            }
            if (!grouped) {
                // Both venues make the same atomic admission, even on an empty advancement FIFO.
                RegionScheduler.runSuccessBodyIfHealthy(tickTag);
            }
            IslandFunctionHead.publishTickRoots(executionPlan,
                    runs && islands && !this.postReload && FunctionAnalyzer.plan() == executionPlan);
        } catch (Throwable thrown) {
            // tick() is an entered vanilla function body. Publish before
            // restoring the main-confined tick-tag marker.
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        fabrolia$inTickTag = false;
        if (window[0]) {
            // Mandatory pair: settles function-raised cascades in the held
            // window and releases the sticky fence exactly once.
            failure = com.axalotl.fabrolia.common.parallelised.advancement
                    .AdvancementBuffer.endTickHeadWindow(failure);
        }
        com.axalotl.fabrolia.common.regions.OrderIds.functionTickEnds();
        if (failure == null) {
            try {
                // Marker restoration is mandatory cleanup outside the body's
                // permit. Refuse a normal return if peer W won during that tail.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    /** FIX11 c2 (B): whether a #tick root of this tick runs on Main (not an island head root). */
    @org.spongepowered.asm.mixin.Unique
    private boolean fabrolia$anyMainResidentRoot(com.axalotl.fabrolia.common.regions.FunctionPlan plan) {
        for (CommandFunction<CommandSourceStack> f : this.ticking) {
            if (plan.partitionedTickRoot(f) == null) return true;
        }
        return false;
    }

    /** FIX11 c4 (C): whether a Main-resident #tick root of this tick can observe a player. */
    @org.spongepowered.asm.mixin.Unique
    private boolean fabrolia$mainRootObservesPlayers(com.axalotl.fabrolia.common.regions.FunctionPlan plan) {
        for (CommandFunction<CommandSourceStack> f : this.ticking) {
            if (plan.partitionedTickRoot(f) == null
                    && com.axalotl.fabrolia.common.regions.PlayerTickOrder.rootObservesPlayers(plan, f)) {
                return true;
            }
        }
        return false;
    }

    /** Whether any #tick function of this tick still runs as a whole on Main. */
    @org.spongepowered.asm.mixin.Unique
    private boolean fabrolia$mainResidentTicking(
            com.axalotl.fabrolia.common.regions.FunctionPlan plan, boolean islands) {
        int resident = 0;
        boolean allCommandState = true;
        for (CommandFunction<CommandSourceStack> f : this.ticking) {
            if (!islands) return true;
            if (plan.partitionedTickRoot(f) != null) continue;
            resident++;
            if (!plan.commandStateOk(f)) allCommandState = false;
        }
        // A singleton can use execute's existing command-state window. Multiple
        // roots need the whole-tag proof and one shared window, not per-root
        // windows that allow a command island to run between two roots.
        if (resident == 1 && allCommandState
                && com.axalotl.fabrolia.common.regions.CommandState.FUNCTIONS_ENABLED) {
            return false;
        }
        return resident > 0;
    }

    @WrapMethod(method = "executeTagFunctions", require = 1, allow = 1)
    private void fabrolia$markTickFunctionsTag(
            java.util.Collection<CommandFunction<CommandSourceStack>> functions,
            net.minecraft.resources.Identifier tag, Operation<Void> original) {
        boolean previous = fabrolia$inTickFunctionsTag;
        fabrolia$inTickFunctionsTag = net.minecraft.resources.Identifier.withDefaultNamespace("tick").equals(tag);
        try {
            original.call(functions, tag);
        } finally {
            fabrolia$inTickFunctionsTag = previous;
        }
    }

    /**
     * The tick tag's own dispatch of each root. A partitioned root is island
     * head work: Main runs only its remainder partition, unfenced, at this
     * exact vanilla position between the Main-resident roots.
     * 26.4: {@code execute} is static, so the invoke carries no receiver.
     */
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(
            method = "executeTagFunctions",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/ServerFunctionManager;execute("
                            + "Lnet/minecraft/commands/functions/CommandFunction;"
                            + "Lnet/minecraft/commands/CommandSourceStack;)V"),
            require = 1,
            allow = 1)
    private void fabrolia$partitionTickRoot(CommandFunction<CommandSourceStack> function,
                                            CommandSourceStack sender, Operation<Void> original) {
        if (fabrolia$inTickFunctionsTag && IslandCommands.requiresMainFence()) {
            com.axalotl.fabrolia.common.regions.FunctionPlan.RootPlan root =
                    FunctionAnalyzer.plan().partitionedTickRoot(function);
            if (root != null) {
                IslandFunctionHead.runMainPartition(root, this.server);
                return;
            }
        }
        original.call(function, sender);
    }

    /**
     * 26.4 made {@code execute} static (it never read manager state in 26.3
     * either). The server's single manager stands in for the former receiver:
     * the exact-object proof and the tick-tag marker read it, as before.
     */
    @WrapMethod(method = "execute")
    private static void fabrolia$fenceFunction(CommandFunction<CommandSourceStack> function,
                                               CommandSourceStack source, Operation<Void> original) {
        MinecraftServer server = source.getServer();
        if (com.axalotl.fabrolia.common.regions.ForeignThreadHandoff.isForeign(server)) {
            // A mod's own thread: function fences and command-state claims are the server thread's.
            com.axalotl.fabrolia.common.regions.ForeignThreadHandoff.runOnMain(server, "function " + function.id(),
                    () -> net.minecraft.server.ServerFunctionManager.execute(function, source));
            return;
        }
        if (Thread.currentThread() instanceof RegionWorkerThread) {
            // C3 (also for C2 owner-local rewards): a worker runs only a body the
            // exact active plan proves owner-local, under the live-generation
            // lease and inside its partition's ownership guards. Anything else
            // would run unfenced next to live islands: fail-stop.
            boolean ran = FunctionAnalyzer.withExactOwnerLocalProof(
                    server.getFunctions(), function, proven -> {
                        if (!proven) return false;
                        FunctionPartition partition =
                                IslandFunctionScope.partitionOfCurrentWorker(server);
                        IslandFunctionScope.run(partition, () -> RegionScheduler
                                .runSuccessBodyIfHealthy(() -> original.call(function, source)));
                        return true;
                    });
            if (!ran) {
                IslandCommands.publishAndPropagate(new IllegalStateException(
                        "function " + function.id() + " executed on region worker "
                                + Thread.currentThread().getName()
                                + " is not proven owner-local by the active function plan"));
            }
            return;
        }
        boolean grouped = CommandState.mainTickTagWindowHeld();
        if (grouped && !CommandState.tickTagFunctionAllowed(FunctionAnalyzer.plan().commandState(function))) {
            // A reentrant dispatch need not be part of the preflighted tag. It
            // must prove its own footprint, even if an owner-local reward could
            // otherwise run it. Do not try to fence while holding the write side.
            IslandCommands.publishAndPropagate(new IllegalStateException("function "
                    + function.id() + " dispatched inside the shared tick-tag window without a safe proof"));
            return;
        }
        // C2 on physical Main: the advancement reward routing point proved this
        // exact call owner-local (exact plan object, generation lease) and runs it
        // inside the scope of a partition owning the player; no fence.
        if (com.axalotl.fabrolia.common.parallelised.advancement.AdvancementRewardRouting
                .isOwnerLocalReward(function, source)) {
            if (IslandFunctionScope.current() == null) {
                IslandCommands.publishAndPropagate(new IllegalStateException("owner-local reward "
                        + function.id() + " reached execute outside its ownership scope"));
                return;
            }
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> original.call(function, source));
            return;
        }
        if (IslandFunctionScope.current() != null) {
            // Inside an owner-local pass vanilla only queues this body into the
            // pass's ExecutionContext: it would run under the pass's guards
            // without a proof. The routing point never sends work here.
            IslandCommands.publishAndPropagate(new IllegalStateException("function "
                    + function.id() + " dispatched inside an owner-local pass without an owner-local proof"));
            return;
        }
        if (!IslandCommands.requiresMainFence()) {
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> original.call(function, source));
            return;
        }
        // During shutdown the handoff queue no longer accepts work, but
        // islands can still be live. Never acquire (or fail) Main's fence
        // on behalf of the unadmitted foreign call.
        if (!server.isSameThread()) {
            throw new java.util.concurrent.RejectedExecutionException(
                    "server unavailable for foreign function admission");
        }
        // Reentrancy: a nested dispatch inside an already-held window (a
        // function called by a fenced function/command) is already quiescent
        // and runs inline in the same invocation.
        if (IslandCommands.fenceWindowHeld()) {
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> original.call(function, source));
            return;
        }
        // FIX11: a dispatch nested in a command-state window (it holds the write side and the
        // command islands' claims) runs in place only when the active plan proves the function
        // command state. Anything else would need the fence, which must not be taken while
        // island readers can block on the write side.
        if (grouped || CommandState.mainWindowHeld()) {
            if (!grouped && !FunctionAnalyzer.plan().commandStateOk(function)) {
                IslandCommands.publishAndPropagate(new IllegalStateException("function "
                        + function.id() + " dispatched inside a command-state window is not command state"));
                return;
            }
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> original.call(function, source));
            return;
        }
        // Prepare every fallible receipt before acquiring the global fence.
        // Once quiesce succeeds, the cleanup envelope starts immediately.
        boolean sticky = com.axalotl.fabrolia.common.parallelised.advancement
                .AdvancementBatchScope.rewardFunctionActive();
        // FIX11 (D12 plan step 3): a function whose whole call closure is command state runs in
        // the command-state window (landing, command-island claims, write side; each step
        // bounded) instead of the all-island fence. False: nothing ran, the fence follows.
        if (!sticky && com.axalotl.fabrolia.common.regions.CommandState.tryMainFunction(
                FunctionAnalyzer.plan().commandState(function),
                () -> original.call(function, source))) {
            return;
        }
        boolean[] stickyArmed = new boolean[1];
        Throwable failure = null;
        boolean cleanMainRoot = ((FunctionTickTagAccess) server.getFunctions()).fabrolia$inTickTag()
                || IslandCommands.inMainScheduledFunctionCallback()
                || sticky;
        boolean took = cleanMainRoot
                ? IslandCommands.quiesceAllExcept(null)
                : IslandCommands.quiesceAllExcept(null, FENCE_TRY_NANOS);
        if (!took) {
            IslandCommands.publishAndPropagate(new IllegalStateException(
                    "could not fence the exact function body: " + function.id()));
            return;
        }
        // task #22: inside an advancement batch scope, the FIRST function
        // keeps the window (sticky) — nested/subsequent functions and the
        // deferred lane run in the held window; the batch end releases once.
        try {
            if (sticky) {
                // Arm the outer batch cleanup before any success metric/body.
                // Keep the local receipt visible even if W wins at the permit's
                // terminal edge, so this method never double-owns the release.
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    com.axalotl.fabrolia.common.parallelised.advancement
                            .AdvancementBatchScope.noteStickyFence();
                    stickyArmed[0] = true;
                });
            }
            RegionScheduler.commitSuccessIfHealthy(IslandCommands.FUNCTION_FENCED::increment);
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> original.call(function, source));
        } catch (Throwable thrown) {
            // The exact function body has entered. The fence (sticky or
            // local) stays held until the shared first-wins fatal is visible.
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        if (stickyArmed[0]) {
            if (failure != null) IslandCommands.publishAndPropagate(failure);
        } else {
            IslandCommands.releaseAllExceptAndPropagate(failure);
        }
    }

}
