package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.mixin.modwork.TickTaskAccessor;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.ConsoleCommandFenceScope;
import com.axalotl.fabrolia.common.regions.CrossDimArrivals;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.ForeignThreadHandoff;
import com.axalotl.fabrolia.common.regions.GameTestTickerAccess;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.MainClock;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.axalotl.fabrolia.common.regions.PlayerTickOrder;
import com.axalotl.fabrolia.common.regions.RconCommandFenceScope;
import com.axalotl.fabrolia.common.regions.ReconfigurationDeparture;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.StopAfterFailure;
import com.axalotl.fabrolia.common.regions.VanillaOutcome;
import com.axalotl.fabrolia.common.save.AsyncSaveWriter;
import com.axalotl.fabrolia.common.save.SaveDurability;
import com.axalotl.fabrolia.common.utils.TickStats;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import net.minecraft.gametest.framework.GameTestTicker;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.notifications.ServerActivityMonitor;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.debug.ServerDebugSubscribers;
import net.minecraft.world.clock.ServerClockManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

@Mixin(value = MinecraftServer.class)
public class MinecraftServerMixin {

    @WrapOperation(method = "lambda$spin$0(Ljava/util/concurrent/atomic/AtomicReference;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;runServer()V"),
            require = 1, allow = 1)
    private static void fabrolia$markExactServerLoopRoot(MinecraftServer server, Operation<Void> original) {
        RconCommandFenceScope.runServerLoopRoot(server, () -> original.call(server));
    }

    @WrapMethod(method = "runServer()V", require = 1, allow = 1)
    private void fabrolia$frameExactServerLoopEntry(Operation<Void> original) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        RconCommandFenceScope.runServerEntry(server, () -> original.call());
    }

    @WrapOperation(method = "runServer()V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;waitUntilNextTick()V"),
            require = 1, allow = 1)
    private void fabrolia$markExactTopLevelWait(MinecraftServer server, Operation<Void> original) {
        RconCommandFenceScope.runServerWaitUntilNextTick(server, () -> original.call(server));
    }

    @WrapMethod(method = "waitUntilNextTick()V", require = 1, allow = 1)
    private void fabrolia$frameExactTopLevelWaitEntry(Operation<Void> original) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        RconCommandFenceScope.runWaitUntilNextTickEntry(server, () -> original.call());
    }

    @WrapOperation(method = "waitUntilNextTick()V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;runAllTasks()V"),
            require = 1, allow = 1)
    private void fabrolia$markExactTopLevelRunAllTasks(MinecraftServer server, Operation<Void> original) {
        RconCommandFenceScope.runWaitUntilNextTickRunAllTasks(server, () -> original.call(server));
    }

    @WrapOperation(method = "waitUntilNextTick()V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;managedBlock(Ljava/util/function/BooleanSupplier;)V"),
            require = 1, allow = 1)
    private void fabrolia$markExactTopLevelManagedBlock(
            MinecraftServer server, BooleanSupplier done, Operation<Void> original) {
        // Hold the next tick while islands finish the previous tick or a queued Nether cohort loads.
        BooleanSupplier nextTick = () -> done.getAsBoolean() && !MainClock.awaitsIslands(server)
                && !NetherPortalTransfers.holdsNextTick(server);
        RconCommandFenceScope.runWaitUntilNextTickManagedBlock(server, () -> original.call(server, nextTick));
    }

    @Inject(method = "processPacketsAndTick(Z)V", at = @At("HEAD"))
    private void fabrolia$noteThePacketsOfTheTick(boolean sprinting, CallbackInfo ci) {
        MainClock.notePackets();
    }

    @WrapOperation(method = "processPacketsAndTick(Z)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;tickServer(Ljava/util/function/BooleanSupplier;)V"),
            require = 1, allow = 1)
    private void fabrolia$drainDeferredLifecycleAfterTickServer(
            MinecraftServer server, BooleanSupplier haveTime, Operation<Void> original) {
        MainClock.noteTickStart(server);
        // Not in finally: a failed vanilla tick selects fail-stop and must not expose queued transitions.
        original.call(server, haveTime);
        MainClock.noteTickEnd();
        // Covers normal ticks (after tickChildren/fences/permits) and empty-server pause ticks.
        RegionScheduler.drainDeferredLifecycleTransitionsAtPostTickBoundary(server);
    }

    /** End waitForTasks at the earliest routed deferral bound so deferred player work does not stall. */
    @WrapOperation(method = "waitForTasks()V",
            at = @At(value = "INVOKE", target = "Ljava/util/concurrent/locks/LockSupport;parkNanos(Ljava/lang/Object;J)V"),
            require = 1, allow = 1)
    private void fabrolia$wakeAtDeferralBound(Object blocker, long nanos, Operation<Void> original) {
        // Held next tick / island wait is past due (nanos <= 0): park 100 us instead of spinning.
        if (nanos <= 0L && (NetherPortalTransfers.holdingNextTick() || MainClock.awaitingIslands())) {
            nanos = 100_000L;
        }
        original.call(blocker, PlayerTickOrder.clampTaskWait(nanos));
        PlayerTickOrder.afterTaskWait((MinecraftServer) (Object) this);
    }

    @Inject(method = "pollTask()Z", at = @At("HEAD"), require = 1)
    private void fabrolia$failStopBeforeNextMainTask(CallbackInfoReturnable<Boolean> cir) {
        // First boundary outside BlockableEventLoop#doRunTask's catch: fail before polling another task.
        RegionScheduler.throwWorkerFailureIfAny();
    }

    @WrapMethod(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V")
    private void fabrolia$regionalPlayerServerPhase(BooleanSupplier haveTime, Operation<Void> original) {
        MinecraftServer self = (MinecraftServer) (Object) this;
        boolean[] phase = RegionalPlayerEntityTicksV2.enabled() ? new boolean[2] : null;
        Throwable failure = null;
        try {
            if (TickStats.ticksLeft() != 0) RegionScheduler.commitSuccessIfHealthy(TickStats::beginServerTick);
            // Frozen island units run no body; hand their players back to Main before any level tick.
            RegionalPlayerEntityTicksV2.handOffPlayersWhileFrozen(self);
            // Short root-entry permit ends before tickChildren so later pool fixed points do not self-deadlock.
            if (phase != null) {
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    RegionalPlayerEntityTicksV2.beginServerTick(self);
                    phase[0] = true;
                });
            } else {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            }
            original.call(haveTime);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        if (failure == null) {
            try {
                if (phase != null) RegionScheduler.commitSuccessIfHealthy(() -> phase[1] = true);
                else RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (phase != null && phase[0]) {
            Throwable cleanup = null;
            try {
                // Success kept the worker fence through the chunk-send tail; a failure awaits accepted work.
                cleanup = phase[1]
                        ? RegionalPlayerEntityTicksV2.finishServerTick()
                        : RegionalPlayerEntityTicksV2.abortServerTick();
            } catch (Throwable cleanupFailure) {
                cleanup = cleanupFailure;
            }
            if (cleanup != null) {
                failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup));
            }
        }
        if (failure == null) {
            try {
                // Refuse normal return if a peer winner published during finish/abort cleanup.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        if (TickStats.currentRecording() != null) RegionScheduler.runSuccessBodyIfHealthy(TickStats::endServerTick);
    }

    // Per-stage admission cuts: tickChildren cannot hold one outer permit across ServerLevel/connection fixed points.

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Ljava/util/List;forEach(Ljava/util/function/Consumer;)V"),
            require = 1, allow = 1)
    private void fabrolia$admitSuspendFlushing(
            List<ServerPlayer> players, Consumer<? super ServerPlayer> action, Operation<Void> original) {
        Consumer<ServerPlayer> admitted = player ->
                RegionScheduler.runSuccessBodyIfHealthy(() -> action.accept(player));
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(players, admitted));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/clock/ServerClockManager;tick()V"),
            require = 1, allow = 1)
    private void fabrolia$admitClockTick(ServerClockManager instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;forceGameTimeSynchronization()V"),
            require = 1, allow = 1)
    private void fabrolia$admitGameTimeSynchronization(MinecraftServer instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;updateEffectiveRespawnData()V"),
            require = 1, allow = 1)
    private void fabrolia$admitRespawnDataUpdate(MinecraftServer instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;tickConnection()V"),
            require = 1, allow = 1)
    private void fabrolia$assertPlayerBarrierBeforeConnections(MinecraftServer instance, Operation<Void> original) {
        RegionScheduler.throwWorkerFailureIfAny();
        RegionalPlayerEntityTicksV2.beforeConnections(instance);
        // Only admit the vanilla connection body, outside the fixed-point barrier wait above.
        Runnable connectionBody = () -> original.call(instance);
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (instance instanceof DedicatedServer) {
                ConsoleCommandFenceScope.runDedicatedTickConnection(instance, connectionBody);
            } else {
                connectionBody.run();
            }
        });
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/players/PlayerList;tick()V"),
            require = 1, allow = 1)
    private void fabrolia$admitPlayerListTick(PlayerList instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/debug/ServerDebugSubscribers;tick()V"),
            require = 1, allow = 1)
    private void fabrolia$admitDebugSubscribersTick(ServerDebugSubscribers instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/gametest/framework/GameTestTicker;tick()V"),
            require = 1, allow = 1)
    private void fabrolia$admitGameTestTick(GameTestTicker instance, Operation<Void> original) {
        Runnable body = () -> original.call(instance);
        if (((GameTestTickerAccess) instance).fabrolia$hasRunningTests()) {
            AsyncIslandPlayerTicks.runFencedMainMutation("game test tick", body);
            return;
        }
        RegionScheduler.runSuccessBodyIfHealthy(body);
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Ljava/lang/Runnable;run()V"),
            require = 1, allow = 1)
    private void fabrolia$admitTickable(Runnable instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> ForeignMainWork.run(instance, null, () -> original.call(instance)));
    }

    /** Report the failing island's level rather than whichever level vanilla is currently ticking. */
    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;fillReportDetails(Lnet/minecraft/CrashReport;)Lnet/minecraft/CrashReportCategory;"),
            require = 0)
    private CrashReportCategory fabrolia$reportAffectedLevel(
            ServerLevel level, CrashReport report, Operation<CrashReportCategory> original) {
        return original.call(StopAfterFailure.affectedLevel(level), report);
    }

    @Inject(method = "constructOrExtractCrashReport", at = @At("RETURN"), require = 0)
    private static void fabrolia$reportFailedLevel(Throwable failure, CallbackInfoReturnable<CrashReport> cir) {
        StopAfterFailure.nameLevel(cir.getReturnValue());
    }

    /** A task that another mod gave to the server. */
    @WrapMethod(method = "doRunTask(Lnet/minecraft/server/TickTask;)V")
    private void fabrolia$ownModTask(TickTask task, Operation<Void> original) {
        Runnable body = task;
        while (body instanceof TickTaskAccessor wrapper) body = wrapper.fabrolia$runnable();
        Object window = ForeignMainWork.enterTask(body);
        try {
            original.call(task);
        } catch (Throwable thrown) {
            if (!StopAfterFailure.active()) throw ForeignMainWork.exitAfter(thrown, window);
            StopAfterFailure.taskFailed(thrown);
        }
        ForeignMainWork.exit(window);
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/network/PlayerChunkSender;sendNextChunks(Lnet/minecraft/server/level/ServerPlayer;)V"),
            require = 1, allow = 1)
    private void fabrolia$admitSendNextChunks(
            PlayerChunkSender instance, ServerPlayer player, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance, player));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;resumeFlushing()V"),
            require = 1, allow = 1)
    private void fabrolia$admitResumeFlushing(ServerGamePacketListenerImpl instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/notifications/ServerActivityMonitor;tick()V"),
            require = 1, allow = 1)
    private void fabrolia$admitActivityMonitorTick(ServerActivityMonitor instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @Unique private boolean fabrolia$ownsSaveFence;
    @Unique private boolean fabrolia$passSaveFence;

    /** A unit moving items between the player pass and the chunk pass would save both copies or neither. */
    @WrapMethod(method = "saveEverything(ZZZ)Z")
    private boolean fabrolia$saveFromIslandTick(
            boolean silent, boolean flush, boolean force, Operation<Boolean> original) {
        if (IslandMainCall.besideMain()) {
            return IslandMainCall.call("a save",
                    () -> fabrolia$saveFromIslandTick(silent, flush, force, original), IslandMainCall::onIslandThread);
        }
        boolean borrowed = IslandCommands.fenceWindowHeld();
        if (!borrowed && IslandCommands.requiresMainFence()) AsyncSaveWriter.INSTANCE.awaitQueuedWrites();
        boolean outer = fabrolia$ownsSaveFence;
        fabrolia$ownsSaveFence = IslandCommands.quiesceAllExcept(null);
        try {
            return borrowed || fabrolia$ownsSaveFence
                    ? AsyncSaveWriter.duringSnapshotCut(() -> original.call(silent, flush, force))
                    : original.call(silent, flush, force);
        } finally {
            // Player serialization can fail before the chunk pass takes over.
            boolean release = fabrolia$ownsSaveFence;
            fabrolia$ownsSaveFence = outer;
            if (release) IslandCommands.releaseAllExceptAndPropagate(null);
        }
    }

    @WrapOperation(method = "saveEverything(ZZZ)Z", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;saveAllChunks(ZZZ)Z"), require = 1, allow = 1)
    private boolean fabrolia$passFenceToChunkSave(MinecraftServer server, boolean silent, boolean flush,
                                                   boolean force, Operation<Boolean> original) {
        fabrolia$passSaveFence = fabrolia$ownsSaveFence;
        try {
            return original.call(server, silent, flush, force);
        } finally {
            fabrolia$passSaveFence = false;
        }
    }

    /**
     * Hold the all-island receipt through SavedDataStorage encoding and dirty-bit retirement.
     * Quiesce covers snapshots only; flushing saves await queued files after islands resume.
     */
    @WrapMethod(method = "saveAllChunks(ZZZ)Z", require = 1, allow = 1)
    private boolean fabrolia$quiesceIslandsForServerSave(
            boolean silent, boolean flush, boolean force, Operation<Boolean> original) {
        if (IslandMainCall.onIslandThread()) {
            return IslandMainCall.call("a save",
                    () -> fabrolia$quiesceIslandsForServerSave(silent, flush, force, original), () -> true);
        }
        MinecraftServer self = (MinecraftServer) (Object) this;
        if (ForeignThreadHandoff.isForeign(self)) {
            return ForeignThreadHandoff.callOnMain(self, "saveAllChunks",
                    () -> self.saveAllChunks(silent, flush, force), false);
        }
        boolean took = fabrolia$passSaveFence || IslandCommands.quiesceAllExcept(null);
        if (fabrolia$passSaveFence) {
            fabrolia$passSaveFence = false;
            fabrolia$ownsSaveFence = false;
        }
        // A mod's save listener may throw: /save-all then fails as a command and the autosave crashes, as in vanilla.
        var outcome = new VanillaOutcome<Boolean>();
        Throwable failure = null;
        try {
            // Seal cross-dim sources of all levels before the first destination snapshot, or save order loses arrivals.
            RegionScheduler.runSuccessBodyIfHealthy(() -> CrossDimArrivals.flushForServerSave());
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(
                    () -> SaveDurability.callDeferred(() -> original.call(silent, flush, force))));
        } catch (Throwable primary) {
            failure = RegionScheduler.publishFatalAndSelectWinner(primary);
        }
        if (took) {
            IslandCommands.releaseAllExceptAndPropagate(failure);
        } else if (failure != null) {
            // Borrowed claims stay with the outer caller, even on failure.
            IslandCommands.publishAndPropagate(failure);
        } else {
            RegionScheduler.commitSuccessIfHealthy(() -> {});
        }
        if (flush) AsyncSaveWriter.INSTANCE.awaitAll();
        return outcome.get();
    }

    /** Shutdown barrier for queued save files if stop failed before saveAllChunks(flush). */
    @WrapMethod(method = "stopServer()V", require = 1, allow = 1)
    private void fabrolia$awaitSaveFilesOnStop(Operation<Void> original) {
        Throwable failure = null;
        try {
            original.call();
        } catch (Throwable thrown) {
            failure = thrown;
        }
        try {
            AsyncSaveWriter.INSTANCE.awaitAll();
        } catch (Throwable writeFailure) {
            if (failure == null) failure = writeFailure;
            else if (writeFailure != failure) failure.addSuppressed(writeFailure);
        }
        try {
            ReconfigurationDeparture.forgetAtServerStop((MinecraftServer) (Object) this);
        } catch (Throwable cleanup) {
            if (failure == null) failure = cleanup;
            else if (cleanup != failure) failure.addSuppressed(cleanup);
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Mod reload inside an island tick: needs the server thread at start and completion. */
    @WrapMethod(method = "reloadResources")
    private CompletableFuture<Void> fabrolia$reloadOnMain(
            Collection<String> packs, Operation<CompletableFuture<Void>> original) {
        if (!IslandMainCall.onIslandThread()) return original.call(packs);
        CompletableFuture<Void> later = new CompletableFuture<>();
        return IslandMainCall.call("a reload of the data packs", () -> {
            CompletableFuture<Void> reload = original.call(packs);
            reload.whenComplete((nothing, failure) -> {
                if (failure == null) later.complete(null);
                else later.completeExceptionally(failure);
            });
            return reload;
        }, () -> later);
    }

    @Redirect(method = "reloadResources", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;isSameThread()Z"))
    private boolean onServerExecutionThreadPatch(MinecraftServer minecraftServer) {
        // managedBlock consumes the server queue: only physical Main may pump it.
        return RegionalPlayerEntityTicksV2.isPhysicalServerThread(minecraftServer);
    }
}
