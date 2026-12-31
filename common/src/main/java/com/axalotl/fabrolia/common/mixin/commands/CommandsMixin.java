package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.CommandState;
import com.axalotl.fabrolia.common.regions.ConsoleCommandFenceScope;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.IslandModCommands;
import com.axalotl.fabrolia.common.regions.ModMobTurn;
import com.axalotl.fabrolia.common.regions.PlayerCommandFenceScope;
import com.axalotl.fabrolia.common.regions.RconCommandFenceScope;
import com.axalotl.fabrolia.common.regions.RegionMainBlockingWaitGuard;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RegionTaskFanIn;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.VanillaOutcome;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.ParseBox;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.locks.LockSupport;

/**
 * Main-context command fence: quiesces async islands for the duration of a single dispatch.
 * Island workers skip for proven-local commands (mod commands that can reach beyond the island
 * route to Main via {@link IslandModCommands}); nested dispatches skip via {@code fenceWindowHeld}.
 * Only identity-bound one-shot receipts (dedicated console, depth-1 RCON, tagged player command)
 * wait unboundedly; all other Main callers use a bounded fence and fail-stop if a unit waits on a
 * monitor Main holds. Exceptions from the vanilla body propagate via {@link VanillaOutcome}.
 */
@Mixin(Commands.class)
public abstract class CommandsMixin {

    // Past this budget the fence checks for a deadlock against a monitor Main holds and fails-stop
    // before the vanilla watchdog; quiesce pumps Main's chunk services while waiting.
    @Unique
    private static final long FENCE_TRY_NANOS = 5_000_000_000L;

    @WrapMethod(
            method = "performPrefixedCommand("
                    + "Lnet/minecraft/commands/CommandSourceStack;Ljava/lang/String;)V",
            require = 1,
            allow = 1)
    private void fabrolia$fenceMainCommands(CommandSourceStack source, String command,
                                            Operation<Void> original) {
        MinecraftServer server = source.getServer();
        if (ModMobTurn.route(null)) {
            IslandMainCall.exact("mob command", () -> original.call(source, command), () -> {
                IslandMainCall.run("a command", () -> original.call(source, command));
                return null;
            });
            return;
        }
        if (fabrolia$isForeignCommand(server)) {
            fabrolia$runForeignCommand(server,
                    () -> ((Commands) (Object) this).performPrefixedCommand(source, command));
            return;
        }
        // Consume both one-shot ledgers before any fast path; bitwise OR avoids short-circuiting.
        boolean cleanConsoleRoot =
                ConsoleCommandFenceScope.claimDedicatedConsolePrefixedCommand(
                        (Commands) (Object) this, source, command);
        boolean cleanRconRoot =
                RconCommandFenceScope.claimDedicatedRconPrefixedCommand(
                        (Commands) (Object) this, source, command);
        if (cleanConsoleRoot && cleanRconRoot) {
            IslandCommands.publishAndPropagate(new IllegalStateException(
                    "command invocation claimed both console and RCON roots"));
            return;
        }
        boolean cleanMainRoot = cleanConsoleRoot | cleanRconRoot;
        if (Thread.currentThread() instanceof RegionWorkerThread
                || IslandCommands.inRoutedBatch()
                || !IslandCommands.requiresMainFence()) {
            VanillaOutcome.runIfHealthy(() -> original.call(source, command));
            return;
        }
        if (IslandCommands.lentBroadcastDispatch(command)) {
            VanillaOutcome.runIfHealthy(() -> original.call(source, command));
            return;
        }
        if (IslandCommands.fenceWindowHeld()) {
            VanillaOutcome.runIfHealthy(() -> original.call(source, command));
            return;
        }
        if (CommandState.mainWindowHeld()) {
            if (!CommandState.nestedAllowed(command)) {
                IslandCommands.publishAndPropagate(new IllegalStateException(
                        "command dispatched inside a command-state window is not command state: " + command));
                return;
            }
            VanillaOutcome.runIfHealthy(() -> original.call(source, command));
            return;
        }
        boolean took = cleanMainRoot
                ? IslandCommands.quiesceAllExcept(null)
                : IslandCommands.quiesceAllExcept(null, FENCE_TRY_NANOS);
        if (!took) {
            IslandCommands.publishAndPropagate(new IllegalStateException(
                    "could not fence the exact Main command body: " + command));
            return;
        }
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        Throwable failure = null;
        try {
            RegionScheduler.commitSuccessIfHealthy(
                    IslandCommands.MAIN_FENCED::increment);
            if (cleanMainRoot) IslandCommands.settleHandedOver();
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> outcome.run(() -> original.call(source, command)));
        } catch (Throwable thrown) {
            // Close the shared start gate before releasing any global-fence claim.
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        IslandCommands.releaseAllExceptAndPropagate(failure);
        outcome.get();
    }

    /**
     * Play listener parses chat commands itself and calls this lower-level overload directly;
     * the prefixed path re-enters here with {@code fenceWindowHeld} and does not reacquire.
     */
    @WrapMethod(
            method = "performCommand(Lnet/minecraft/commands/CommandSourceStack;"
                    + "Lnet/minecraft/commands/ParseBox$Result;"
                    + "Ljava/lang/String;)V",
            require = 1,
            allow = 1)
    private static void fabrolia$fenceParsedMainCommands(
            CommandSourceStack source, ParseBox.Result parsed, String command,
            Operation<Void> original) {
        MinecraftServer server = source.getServer();
        if (ModMobTurn.route(null)) {
            IslandMainCall.exact("mob command", () -> original.call(source, parsed, command), () -> {
                IslandMainCall.run("a command", () -> original.call(source, parsed, command));
                return null;
            });
            return;
        }
        if (fabrolia$isForeignCommand(server)) {
            fabrolia$runForeignCommand(server,
                    () -> Commands.performCommand(source, parsed, command));
            return;
        }
        boolean cleanPlayerRoot = PlayerCommandFenceScope.claimParsedCommand(
                source, parsed, command);
        var route = IslandModCommands.route(source, parsed, command);
        if (route == IslandModCommands.Route.MAIN) {
            IslandMainCall.run("a command", () -> original.call(source, parsed, command));
            return;
        }
        if (route == IslandModCommands.Route.IMMEDIATE_MAIN
                && IslandMainCall.runHere("a command", () -> original.call(source, parsed, command))) return;
        if (Thread.currentThread() instanceof RegionWorkerThread
                || IslandCommands.inRoutedBatch()
                || !IslandCommands.requiresMainFence()) {
            VanillaOutcome.runIfHealthy(() -> original.call(source, parsed, command));
            return;
        }
        if (IslandCommands.lentBroadcastDispatch(command)) {
            VanillaOutcome.runIfHealthy(() -> original.call(source, parsed, command));
            return;
        }
        if (IslandCommands.fenceWindowHeld()) {
            VanillaOutcome.runIfHealthy(() -> original.call(source, parsed, command));
            return;
        }
        if (CommandState.mainWindowHeld()) {
            if (!CommandState.nestedAllowed(command)) {
                IslandCommands.publishAndPropagate(new IllegalStateException(
                        "command dispatched inside a command-state window is not command state: " + command));
                return;
            }
            VanillaOutcome.runIfHealthy(() -> original.call(source, parsed, command));
            return;
        }
        boolean took = cleanPlayerRoot
                ? IslandCommands.quiesceAllExcept(null)
                : IslandCommands.quiesceAllExcept(null, FENCE_TRY_NANOS);
        if (!took) {
            IslandCommands.publishAndPropagate(new IllegalStateException(
                    "could not fence the exact parsed command body: " + command));
            return;
        }
        VanillaOutcome<Void> outcome = new VanillaOutcome<>();
        Throwable failure = null;
        try {
            RegionScheduler.commitSuccessIfHealthy(
                    IslandCommands.MAIN_FENCED::increment);
            if (cleanPlayerRoot) IslandCommands.settleHandedOver();
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> outcome.run(() -> original.call(source, parsed, command)));
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        IslandCommands.releaseAllExceptAndPropagate(failure);
        outcome.get();
    }

    /**
     * Thread ownership selects the API venue; once a stopping server's runtimes have ended,
     * the command stays on its caller thread (Main may be waiting on that stop listener).
     */
    @Unique
    private static boolean fabrolia$isForeignCommand(MinecraftServer server) {
        return server != null
                && !(Thread.currentThread() instanceof RegionWorkerThread)
                && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                && !ParallelProcessor.runtimesEnded(server);
    }

    /**
     * Synchronously hands off to physical Main before any claim/capability is taken, re-entering
     * the public overload so its fence applies. Falls back to the caller thread if runtimes end
     * before Main starts the task.
     */
    @Unique
    private static void fabrolia$runForeignCommand(MinecraftServer server, Runnable reentry) {
        RegionMainBlockingWaitGuard.failIfCurrentThreadParticipates("foreign command Main handoff");
        RegionScheduler.throwWorkerFailureIfAny();
        if (server.isShutdown()) {
            throw new RejectedExecutionException("server terminated before foreign command admission");
        }

        // Throwable is a result VALUE: even a canonical CompletionException
        // must escape unchanged, not be confused with a future transport wrapper.
        CompletableFuture<Throwable> terminal = new CompletableFuture<>();
        Runnable root = RegionScheduler.cancellableRoot(() -> {
            if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
                throw new IllegalStateException("foreign command task entered off physical Main");
            }
            reentry.run();
        }, terminal::complete);
        RegionTaskFanIn.CancellableQueueEntry cancellation =
                (RegionTaskFanIn.CancellableQueueEntry) root;
        Throwable submissionFailure = null;
        try {
            server.schedule(new TickTask(server.getTickCount(), () -> {
                try {
                    RegionScheduler.throwWorkerFailureIfAny();
                    if (ParallelProcessor.runtimesEnded(server)) return; // the caller takes it back
                    if (server.isStopped() || server.isShutdown()) {
                        cancellation.cancelQueuedBeforeStartWithFailure(
                                new RejectedExecutionException("server terminated before foreign command entry"));
                        return;
                    }
                    root.run();
                    // A previously cancelled root returns without entering its
                    // body. Its failure terminal already won; false is expected.
                    terminal.complete(null);
                } catch (Throwable failure) {
                    cancellation.cancelQueuedBeforeStartWithFailure(failure);
                    terminal.complete(failure);
                }
            }));
        } catch (Throwable failure) {
            // schedule may enqueue and THEN throw. Cancel only an unentered
            // root; if Main already entered it, wait through its complete tail.
            submissionFailure = RegionScheduler.publishFatalAndSelectWinner(failure);
            cancellation.cancelQueuedBeforeStartWithFailure(submissionFailure);
        }

        RejectedExecutionException takenBack = null;
        boolean interrupted = false;
        boolean cancellationAttempted = submissionFailure != null;
        try {
            while (!terminal.isDone()) {
                if (!cancellationAttempted) {
                    Throwable failure = null;
                    try {
                        RegionScheduler.throwWorkerFailureIfAny();
                        if (ParallelProcessor.runtimesEnded(server)) {
                            failure = takenBack = new RejectedExecutionException("Main runs no commands any more");
                        } else if (server.isShutdown()) {
                            failure = new RejectedExecutionException(
                                    "server terminated while foreign command awaited Main");
                        }
                    } catch (Throwable winner) {
                        failure = winner;
                    }
                    if (failure != null) {
                        cancellationAttempted = true;
                        cancellation.cancelQueuedBeforeStartWithFailure(failure);
                    }
                }
                if (Thread.interrupted()) interrupted = true;
                if (!terminal.isDone()) LockSupport.parkNanos(terminal, 1_000_000L);
            }
            Throwable failure = terminal.join();
            if (submissionFailure != null) failure = submissionFailure;
            if (failure != takenBack) takenBack = null;
            if (failure != null && takenBack == null) FailStops.<RuntimeException>rethrow(failure);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
        if (takenBack != null) reentry.run();
    }

}
