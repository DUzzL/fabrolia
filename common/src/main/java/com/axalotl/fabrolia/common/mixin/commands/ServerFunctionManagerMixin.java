package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBatchScope;
import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementRewardRouting;
import com.axalotl.fabrolia.common.regions.ClockTrace;
import com.axalotl.fabrolia.common.regions.CommandState;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.ForeignThreadHandoff;
import com.axalotl.fabrolia.common.regions.FunctionAnalyzer;
import com.axalotl.fabrolia.common.regions.FunctionLibraryAnalysisAccess;
import com.axalotl.fabrolia.common.regions.FunctionPartition;
import com.axalotl.fabrolia.common.regions.FunctionPlan;
import com.axalotl.fabrolia.common.regions.FunctionTickTagAccess;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandFunctionHead;
import com.axalotl.fabrolia.common.regions.IslandFunctionScope;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.OrderIds;
import com.axalotl.fabrolia.common.regions.PlayerTickOrder;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;
import java.util.List;

/**
 * Takes one global fence per datapack function execution so contained commands skip via
 * {@code fenceWindowHeld}. Clean Main entry points (tick tag, scheduled callbacks, deferred
 * advancement batch) wait unboundedly; nested/monitor-bearing callers take a bounded fence and
 * fail-stop on deadlock. Partitioned {@code #minecraft:tick} roots run on island heads while Main
 * runs only their remainder unfenced; workers run only plan-proven owner-local bodies (or route
 * mod calls to Main via {@link IslandMainCall}).
 */
@Mixin(ServerFunctionManager.class)
public abstract class ServerFunctionManagerMixin implements FunctionTickTagAccess {

    // Past this budget the fence checks for deadlock against a monitor Main holds and fails-stop
    // before the vanilla watchdog; quiesce pumps Main's chunk services while waiting.
    @Unique
    private static final long FENCE_TRY_NANOS = 5_000_000_000L;

    @Unique
    private boolean fabrolia$inTickTag;

    @Override
    public boolean fabrolia$inTickTag() {
        return fabrolia$inTickTag;
    }

    /** True while {@code #minecraft:tick} (not {@code #load}) executes. */
    @Unique
    private boolean fabrolia$inTickFunctionsTag;

    @Shadow @Final
    private MinecraftServer server;
    @Shadow
    private List<CommandFunction<CommandSourceStack>> ticking;
    @Shadow
    private boolean postReload;
    @Shadow
    private ServerFunctionLibrary library;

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
     * Eagerly resolves {@code CacheableFunction} on Main (boot and fenced reload swap) because
     * vanilla resolves it lazily through plain fields while island owners award concurrently.
     */
    @Unique
    private void fabrolia$resolveRewardFunctions(MinecraftServer server) {
        ServerFunctionManager self = (ServerFunctionManager) (Object) this;
        for (AdvancementHolder holder : server.getAdvancements().getAllAdvancements()) {
            holder.value().rewards().function().ifPresent(f -> f.get(self));
        }
    }

    /**
     * Swaps library and analysis plan atomically under the write lock (and the global fence when
     * async islands are live so no island head reads the old generation mid-swap).
     */
    @WrapMethod(method = "replaceLibrary", require = 1, allow = 1)
    private void fabrolia$replaceLibraryAndAnalysis(
            ServerFunctionLibrary library, Operation<Void> original) {
        fabrolia$activateLibrary(library, () -> {
            original.call(library);
            fabrolia$resolveRewardFunctions(this.server);
        });
    }

    @Unique
    private void fabrolia$activateLibrary(ServerFunctionLibrary library, Runnable vanillaReplace) {
        FunctionAnalyzer.Prepared prepared =
                ((FunctionLibraryAnalysisAccess) library)
                        .fabrolia$preparedFunctionAnalysis();
        FunctionPlan plan = FunctionAnalyzer.plan(prepared, library, this.server);
        if (!IslandCommands.requiresMainFence() || IslandCommands.fenceWindowHeld()) {
            FunctionAnalyzer.replaceAndActivate(prepared, plan, vanillaReplace);
            return;
        }
        if (!IslandCommands.quiesceAllExcept(null)) {
            if (IslandCommands.requiresMainFence() && !IslandCommands.fenceWindowHeld()) {
                IslandCommands.publishAndPropagate(new IllegalStateException(
                        "could not fence the function library replacement"));
                return;
            }
            FunctionAnalyzer.replaceAndActivate(prepared, plan, vanillaReplace);
            return;
        }
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> FunctionAnalyzer.replaceAndActivate(prepared, plan, vanillaReplace));
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        IslandCommands.releaseAllExceptAndPropagate(failure);
    }

    /**
     * Marks the tick-tag window (unbounded fence) and opens the once-per-tick advancement head
     * window under one sticky fence shared with any Main-resident tick functions.
     */
    @WrapMethod(method = "tick")
    private void fabrolia$markTickTag(Operation<Void> original) {
        if (ClockTrace.ENABLED) ClockTrace.mainEdge("head");
        boolean[] window = new boolean[1];
        Throwable failure = null;
        try {
            boolean runs = this.server.tickRateManager().runsNormally();
            boolean islands = IslandCommands.requiresMainFence();
            if (runs && FunctionAnalyzer.replanNeeded() && this.library != null) {
                fabrolia$activateLibrary(this.library, () -> {});
            }
            FunctionPlan plan = FunctionAnalyzer.plan();
            boolean whole = runs && islands && IslandFunctionHead.beginTickFunctions(plan, this.server);
            boolean functionsQueued = runs
                    && (this.postReload || whole || fabrolia$mainResidentTicking(plan, islands));
            boolean mainRoots = runs && islands && (whole || fabrolia$anyMainResidentRoot(plan));
            // Wait (bounded) for player islands before a Main-resident root that can observe players;
            // outside a success body so its wait drains are not skipped by a causal token.
            PlayerTickOrder.beforeMainHead(this.server,
                    mainRoots && fabrolia$mainRootObservesPlayers(plan));
            OrderIds.functionTickBegins(runs && islands && (this.postReload || mainRoots));
            RegionScheduler.runSuccessBodyIfHealthy(() -> window[0] =
                    com.axalotl.fabrolia.common.parallelised.advancement
                            .AdvancementBuffer.beginTickHeadWindow(functionsQueued));
            fabrolia$inTickTag = true;
            // Admit the tick-tag body independently of an empty advancement-drain fast path.
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                original.call();
                IslandFunctionHead.endTickFunctions(plan, this.server);
            });
            IslandFunctionHead.publishTickRoots(plan, runs && islands && !this.postReload);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        fabrolia$inTickTag = false;
        if (window[0]) {
            failure = com.axalotl.fabrolia.common.parallelised.advancement
                    .AdvancementBuffer.endTickHeadWindow(failure);
        }
        OrderIds.functionTickEnds();
        if (failure == null) {
            try {
                // Refuse a normal return if a peer worker published a fatal during cleanup.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    @Unique
    private boolean fabrolia$anyMainResidentRoot(FunctionPlan plan) {
        for (CommandFunction<CommandSourceStack> f : this.ticking) {
            if (plan.partitionedTickRoot(f) == null) return true;
        }
        return false;
    }

    @Unique
    private boolean fabrolia$mainRootObservesPlayers(FunctionPlan plan) {
        for (CommandFunction<CommandSourceStack> f : this.ticking) {
            if ((plan.partitionedTickRoot(f) == null || IslandFunctionHead.wholeTick(this.server))
                    && PlayerTickOrder.rootObservesPlayers(plan, f)) {
                return true;
            }
        }
        return false;
    }

    @Unique
    private boolean fabrolia$mainResidentTicking(FunctionPlan plan, boolean islands) {
        int resident = 0;
        boolean allCommandState = true;
        for (CommandFunction<CommandSourceStack> f : this.ticking) {
            if (!islands) return true;
            if (plan.partitionedTickRoot(f) != null) continue;
            resident++;
            if (!plan.commandStateOk(f)) allCommandState = false;
        }
        // A single command-state root uses its own command-state window; two or more keep the
        // sticky fence so no command island runs between roots.
        if (resident == 1 && allCommandState && CommandState.FUNCTIONS_ENABLED) {
            return false;
        }
        return resident > 0;
    }

    @WrapMethod(method = "executeTagFunctions", require = 1, allow = 1)
    private void fabrolia$markTickFunctionsTag(
            Collection<CommandFunction<CommandSourceStack>> functions,
            Identifier tag, Operation<Void> original) {
        boolean previous = fabrolia$inTickFunctionsTag;
        fabrolia$inTickFunctionsTag = Identifier.withDefaultNamespace("tick").equals(tag);
        try {
            original.call(functions, tag);
        } finally {
            fabrolia$inTickFunctionsTag = previous;
        }
    }

    /** Runs only Main's remainder partition for partitioned {@code #tick} roots (unless wholeTick). */
    @WrapOperation(
            method = "executeTagFunctions",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/ServerFunctionManager;execute("
                            + "Lnet/minecraft/commands/functions/CommandFunction;"
                            + "Lnet/minecraft/commands/CommandSourceStack;)V"),
            require = 1,
            allow = 1)
    private void fabrolia$partitionTickRoot(CommandFunction<CommandSourceStack> function,
                                            CommandSourceStack sender, Operation<Void> original) {
        // Vanilla clears postReload before #load. If it is set again, #load replaced the
        // generation whose roots this tick can publish. Run the new tag here in full.
        if (fabrolia$inTickFunctionsTag && !this.postReload && IslandCommands.requiresMainFence()) {
            FunctionPlan.RootPlan root = FunctionAnalyzer.plan().partitionedTickRoot(function);
            if (root != null && !IslandFunctionHead.wholeTick(this.server)) {
                IslandFunctionHead.runMainPartition(root, this.server);
                return;
            }
        }
        original.call(function, sender);
    }

    @WrapMethod(method = "execute")
    private static void fabrolia$fenceFunction(CommandFunction<CommandSourceStack> function,
                                               CommandSourceStack source, Operation<Void> original) {
        MinecraftServer server = source.getServer();
        if (ForeignThreadHandoff.isForeign(server)) {
            ForeignThreadHandoff.runOnMain(server, "function " + function.id(),
                    () -> ServerFunctionManager.execute(function, source));
            return;
        }
        if (Thread.currentThread() instanceof RegionWorkerThread) {
            boolean ran = FunctionAnalyzer.withExactOwnerLocalProof(
                    server.getFunctions(), function, proven -> {
                        if (!proven) return false;
                        FunctionPartition partition =
                                IslandFunctionScope.partitionOfCurrentWorker(server);
                        IslandFunctionScope.run(partition, () -> RegionScheduler
                                .runSuccessBodyIfHealthy(() -> original.call(function, source)));
                        return true;
                    });
            if (!ran && IslandFunctionScope.current() == null && IslandMainCall.onIslandThread()) {
                IslandMainCall.run("a function", () -> original.call(function, source));
            } else if (!ran) {
                IslandCommands.publishAndPropagate(new IllegalStateException(
                        "function " + function.id() + " executed on region worker "
                                + Thread.currentThread().getName()
                                + " is not proven owner-local by the active function plan"));
            }
            return;
        }
        if (AdvancementRewardRouting.isOwnerLocalReward(function, source)) {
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
            IslandCommands.publishAndPropagate(new IllegalStateException("function "
                    + function.id() + " dispatched inside an owner-local pass without an owner-local proof"));
            return;
        }
        if (!IslandCommands.requiresMainFence()) {
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> original.call(function, source));
            return;
        }
        if (IslandCommands.fenceWindowHeld()) {
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> original.call(function, source));
            return;
        }
        // Nested dispatch inside a command-state window cannot take the all-island fence while holding the write lock.
        if (CommandState.mainWindowHeld()) {
            if (!FunctionAnalyzer.plan().commandStateOk(function)) {
                IslandCommands.publishAndPropagate(new IllegalStateException("function "
                        + function.id() + " dispatched inside a command-state window is not command state"));
                return;
            }
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> original.call(function, source));
            return;
        }
        boolean sticky = AdvancementBatchScope.rewardFunctionActive();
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
        // Inside an advancement batch scope, the first function arms a sticky fence released once at batch end.
        try {
            if (sticky) {
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    AdvancementBatchScope.noteStickyFence();
                    stickyArmed[0] = true;
                });
            }
            RegionScheduler.commitSuccessIfHealthy(IslandCommands.FUNCTION_FENCED::increment);
            if (cleanMainRoot && !sticky) IslandCommands.settleHandedOver();
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> original.call(function, source));
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        if (stickyArmed[0]) {
            if (failure != null) IslandCommands.publishAndPropagate(failure);
        } else {
            IslandCommands.releaseAllExceptAndPropagate(failure);
        }
    }

}
