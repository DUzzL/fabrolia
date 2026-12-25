package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.mixin.modwork.TickTaskAccessor;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.MainClock;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.axalotl.fabrolia.common.regions.RconCommandFenceScope;
import com.axalotl.fabrolia.common.regions.PlayerTickOrder;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.StopAfterFailure;
import com.axalotl.fabrolia.common.utils.TickStats;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import net.minecraft.gametest.framework.GameTestTicker;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.notifications.ServerActivityMonitor;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.debug.ServerDebugSubscribers;
import net.minecraft.world.clock.ServerClockManager;
import org.spongepowered.asm.mixin.Mixin;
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

    @WrapOperation(
            method = "lambda$spin$0(Ljava/util/concurrent/atomic/AtomicReference;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;runServer()V"),
            require = 1,
            allow = 1)
    private static void fabrolia$markExactServerLoopRoot(
            MinecraftServer server, Operation<Void> original) {
        RconCommandFenceScope.runServerLoopRoot(
                server, () -> original.call(server));
    }

    @WrapMethod(method = "runServer()V", require = 1, allow = 1)
    private void fabrolia$frameExactServerLoopEntry(Operation<Void> original) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        RconCommandFenceScope.runServerEntry(server, () -> original.call());
    }

    @WrapOperation(
            method = "runServer()V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;"
                            + "waitUntilNextTick()V"),
            require = 1,
            allow = 1)
    private void fabrolia$markExactTopLevelWait(
            MinecraftServer server, Operation<Void> original) {
        RconCommandFenceScope.runServerWaitUntilNextTick(
                server, () -> original.call(server));
    }

    @WrapMethod(method = "waitUntilNextTick()V", require = 1, allow = 1)
    private void fabrolia$frameExactTopLevelWaitEntry(Operation<Void> original) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        RconCommandFenceScope.runWaitUntilNextTickEntry(
                server, () -> original.call());
    }

    @WrapOperation(
            method = "waitUntilNextTick()V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;runAllTasks()V"),
            require = 1,
            allow = 1)
    private void fabrolia$markExactTopLevelRunAllTasks(
            MinecraftServer server, Operation<Void> original) {
        RconCommandFenceScope.runWaitUntilNextTickRunAllTasks(
                server, () -> original.call(server));
    }

    @WrapOperation(
            method = "waitUntilNextTick()V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;"
                            + "managedBlock(Ljava/util/function/BooleanSupplier;)V"),
            require = 1,
            allow = 1)
    private void fabrolia$markExactTopLevelManagedBlock(
            MinecraftServer server, BooleanSupplier done,
            Operation<Void> original) {
        // Once the tick is due: a catch-up tick waits for the islands to finish the previous one
        // (MainClock.awaitsIslands), then a queued Nether cohort holds it as vanilla's in-tick
        // portal load would (NetherPortalTransfers.holdsNextTick). Server and chunk tasks keep
        // running in this wait.
        BooleanSupplier nextTick = () -> done.getAsBoolean() && !MainClock.awaitsIslands(server)
                && !NetherPortalTransfers.holdsNextTick(server);
        RconCommandFenceScope.runWaitUntilNextTickManagedBlock(
                server, () -> original.call(server, nextTick));
    }

    @Inject(method = "processPacketsAndTick(Z)V", at = @At("HEAD"))
    private void fabrolia$noteThePacketsOfTheTick(boolean sprinting, CallbackInfo ci) {
        MainClock.notePackets();
    }

    @WrapOperation(
            method = "processPacketsAndTick(Z)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;"
                            + "tickServer(Ljava/util/function/BooleanSupplier;)V"),
            require = 1,
            allow = 1)
    private void fabrolia$drainDeferredLifecycleAfterTickServer(
            MinecraftServer server, BooleanSupplier haveTime,
            Operation<Void> original) {
        MainClock.noteTickStart(server);
        // Never put this in a finally: a failed vanilla tick selects fail-stop
        // and cannot expose a queued lifecycle transition as later success.
        original.call(server, haveTime);
        MainClock.noteTickEnd();
        // The complete tickServer stack has returned. In normal ticks that also
        // means tickChildren, its command fences, and every stage ExternalPermit;
        // the empty-server pause branch is covered even though it skips
        // tickChildren and runs tickConnection directly.
        RegionScheduler.drainDeferredLifecycleTransitionsAtPostTickBoundary(server);
    }

    /**
     * FIX11 26.4 (item 5): between ticks Main parks in {@code waitForTasks} until the next tick
     * unless a task arrives. A routed body deferred for the player order must not wait past its
     * bound for that: the park ends at the earliest deferral bound, which then queues the drain.
     */
    @WrapOperation(
            method = "waitForTasks()V",
            at = @At(value = "INVOKE",
                    target = "Ljava/util/concurrent/locks/LockSupport;parkNanos(Ljava/lang/Object;J)V"),
            require = 1,
            allow = 1)
    private void fabrolia$wakeAtDeferralBound(Object blocker, long nanos, Operation<Void> original) {
        // A held next tick (NetherPortalTransfers.holdsNextTick) and the wait for the islands
        // (MainClock.awaitsIslands) are past the tick's due time, so vanilla's wait is negative:
        // park 100 us as vanilla's managed stalls do instead of spinning. A nearer deferral bound
        // still wins in the clamp.
        if (nanos <= 0L && (NetherPortalTransfers.holdingNextTick() || MainClock.awaitingIslands())) {
            nanos = 100_000L;
        }
        original.call(blocker, PlayerTickOrder.clampTaskWait(nanos));
        PlayerTickOrder.afterTaskWait((MinecraftServer) (Object) this);
    }

    @Inject(method = "pollTask()Z", at = @At("HEAD"), require = 1)
    private void fabrolia$failStopBeforeNextMainTask(CallbackInfoReturnable<Boolean> cir) {
        // BlockableEventLoop#doRunTask logs and swallows ordinary task
        // Exceptions.  The next poll is the first boundary outside that catch:
        // fail here before MinecraftServer removes or starts another queued task.
        RegionScheduler.throwWorkerFailureIfAny();
    }

    @WrapMethod(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V")
    private void fabrolia$regionalPlayerServerPhase(BooleanSupplier haveTime,
                                                     Operation<Void> original) {
        MinecraftServer self = (MinecraftServer) (Object) this;
        // Mutable across the admission's terminal failure edge; disabled actors need no receipt.
        boolean[] phase = RegionalPlayerEntityTicksV2.enabled() ? new boolean[2] : null;
        Throwable failure = null;
        try {
            // Before any level tick: a frozen server's island units run no body, so
            // Main takes the players islands still own.
            RegionalPlayerEntityTicksV2.handOffPlayersWhileFrozen(self);
            // This short permit is the exact root-entry cut. It deliberately
            // ends after beginServerTick: tickChildren later requests the exact
            // pool fixed point, and retaining our own external permit across
            // that wait would make the root wait on itself forever.
            if (phase != null) {
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    RegionalPlayerEntityTicksV2.beginServerTick(self);
                    phase[0] = true;
                });
            } else {
                // Health admission only: no permit is held across tickChildren.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            }
            original.call(haveTime);
        } catch (Throwable thrown) {
            // Whether phase setup, its terminal admission, or vanilla failed,
            // select exact W before any phase fence can be released.
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        if (failure == null) {
            try {
                // Atomically decide normal finish versus fail-stop abort. A W
                // which won before this cut keeps the exact phase fence held.
                if (phase != null) RegionScheduler.commitSuccessIfHealthy(() -> phase[1] = true);
                else RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (phase != null && phase[0]) {
            Throwable cleanup = null;
            try {
                // A successful body retains the final worker fence through connection,
                // PlayerList and chunk-send tails, then releases it here. An exceptional
                // body seals/awaits every accepted obligation before preserving the
                // original vanilla crash as primary.
                cleanup = phase[1]
                        ? RegionalPlayerEntityTicksV2.finishServerTick()
                        : RegionalPlayerEntityTicksV2.abortServerTick();
            } catch (Throwable cleanupFailure) {
                cleanup = cleanupFailure;
            }
            if (cleanup != null) {
                failure = RegionScheduler.publishFatalAndSelectWinner(
                        FailStops.mergeFailure(failure, cleanup));
            }
        }
        if (failure == null) {
            try {
                // finish/abort is mandatory cleanup, not itself a normal-return
                // edge. Refuse success if peer W won during that cleanup.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
        if (TickStats.isRecording()) RegionScheduler.runSuccessBodyIfHealthy(TickStats::endServerTick);
    }

    /*
     * The enabled A5 path cannot retain one external success-body permit around
     * all of tickChildren: ServerLevel's pool fixed points and the connection
     * fixed point must be allowed to await the pool without waiting on that same
     * permit.  Each otherwise-raw top-level vanilla stage therefore gets its own
     * W-vs-entry cut. ServerFunctionManager.tick and ServerLevel.tick segment
     * themselves because their internal cleanup/fixed-point boundaries cannot
     * share a caller-owned long permit.
     */

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Ljava/util/List;forEach(Ljava/util/function/Consumer;)V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitSuspendFlushing(
            List<ServerPlayer> players, Consumer<? super ServerPlayer> action,
            Operation<Void> original) {
        Consumer<ServerPlayer> admitted = player ->
                RegionScheduler.runSuccessBodyIfHealthy(() -> action.accept(player));
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> original.call(players, admitted));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/clock/ServerClockManager;tick()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitClockTick(
            ServerClockManager instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;"
                            + "forceGameTimeSynchronization()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitGameTimeSynchronization(
            MinecraftServer instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;"
                            + "updateEffectiveRespawnData()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitRespawnDataUpdate(
            MinecraftServer instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;tickConnection()V"),
            require = 1,
            allow = 1)
    private void fabrolia$assertPlayerBarrierBeforeConnections(
            MinecraftServer instance, Operation<Void> original) {
        RegionScheduler.throwWorkerFailureIfAny();
        RegionalPlayerEntityTicksV2.beforeConnections(instance);
        // The barrier above acquires the exact-turn fixed point. Its permit must
        // not include that wait; only the subsequent vanilla connection body is
        // atomically admitted against a W published after the barrier returned.
        Runnable connectionBody = () -> original.call(instance);
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (instance instanceof net.minecraft.server.dedicated.DedicatedServer) {
                com.axalotl.fabrolia.common.regions.ConsoleCommandFenceScope
                        .runDedicatedTickConnection(instance, connectionBody);
            } else {
                connectionBody.run();
            }
        });
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/players/PlayerList;tick()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitPlayerListTick(
            PlayerList instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/util/debug/ServerDebugSubscribers;tick()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitDebugSubscribersTick(
            ServerDebugSubscribers instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/gametest/framework/GameTestTicker;tick()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitGameTestTick(
            GameTestTicker instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE", target = "Ljava/lang/Runnable;run()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitTickable(
            Runnable instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> ForeignMainWork.run(instance, null, () -> original.call(instance)));
    }

    /** Vanilla reports the level it ticks. The failure that surfaces there can be that of another level's island. */
    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;"
                            + "fillReportDetails(Lnet/minecraft/CrashReport;)Lnet/minecraft/CrashReportCategory;"),
            require = 0)
    private CrashReportCategory fabrolia$reportAffectedLevel(ServerLevel level, CrashReport report,
                                                            Operation<CrashReportCategory> original) {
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
                    target = "Lnet/minecraft/server/network/PlayerChunkSender;"
                            + "sendNextChunks(Lnet/minecraft/server/level/ServerPlayer;)V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitSendNextChunks(
            PlayerChunkSender instance, ServerPlayer player,
            Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(
                () -> original.call(instance, player));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/network/"
                            + "ServerGamePacketListenerImpl;resumeFlushing()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitResumeFlushing(
            ServerGamePacketListenerImpl instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/notifications/ServerActivityMonitor;tick()V"),
            require = 1,
            allow = 1)
    private void fabrolia$admitActivityMonitorTick(
            ServerActivityMonitor instance, Operation<Void> original) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(instance));
    }

    /** A save that another mod starts in an island's tick (a backup item, a border command). */
    @WrapMethod(method = "saveEverything(ZZZ)Z")
    private boolean fabrolia$saveFromIslandTick(boolean silent, boolean flush, boolean force,
                                                Operation<Boolean> original) {
        if (IslandMainCall.inIslandTick()) {
            return IslandMainCall.call("a save", () -> original.call(silent, flush, force), () -> true);
        }
        return original.call(silent, flush, force);
    }

    /**
     * Keep the all-island receipt through server-global SavedDataStorage
     * encoding and dirty-bit retirement, after the nested level saves return.
     *
     * <p>The quiesce covers only snapshots: level.dat is queued on the save
     * writer like the player files of the preceding saveAll. A flushing save
     * ({@code save-all flush}, shutdown) waits for every queued save file after
     * the islands run again.
     */
    @WrapMethod(method = "saveAllChunks(ZZZ)Z", require = 1, allow = 1)
    private boolean fabrolia$quiesceIslandsForServerSave(
            boolean silent, boolean flush, boolean force,
            Operation<Boolean> original) {
        if (IslandMainCall.inIslandTick()) {
            return IslandMainCall.call("a save",
                    () -> fabrolia$quiesceIslandsForServerSave(silent, flush, force, original), () -> true);
        }
        net.minecraft.server.MinecraftServer self = (net.minecraft.server.MinecraftServer) (Object) this;
        if (com.axalotl.fabrolia.common.regions.ForeignThreadHandoff.isForeign(self)) {
            // A mod's own thread (backup, chat bridge, saveEverything): the fence is the server
            // thread's. Run the whole save there.
            return com.axalotl.fabrolia.common.regions.ForeignThreadHandoff.callOnMain(self, "saveAllChunks",
                    () -> self.saveAllChunks(silent, flush, force), false);
        }
        boolean took = IslandCommands.quiesceAllExcept(null);
        // A save listener of another mod may throw: /save-all reports a failed command then, and the
        // autosave crashes the server as in vanilla.
        var outcome = new com.axalotl.fabrolia.common.regions.VanillaOutcome<Boolean>();
        Throwable failure = null;
        try {
            // Seal every source BEFORE the first destination snapshot. The
            // all-level cut makes this safe and avoids save-order omissions.
            RegionScheduler.runSuccessBodyIfHealthy(() ->
                    com.axalotl.fabrolia.common.regions.CrossDimArrivals
                            .flushForServerSave());
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(
                    () -> com.axalotl.fabrolia.common.save.SaveDurability.callDeferred(
                            () -> original.call(silent, flush, force))));
        } catch (Throwable primary) {
            failure = RegionScheduler.publishFatalAndSelectWinner(primary);
        }
        if (took) {
            IslandCommands.releaseAllExceptAndPropagate(failure);
        } else if (failure != null) {
            // Borrowed ownership belongs to the outer caller, even on failure.
            IslandCommands.publishAndPropagate(failure);
        } else {
            RegionScheduler.commitSuccessIfHealthy(() -> {});
        }
        if (flush) {
            com.axalotl.fabrolia.common.save.AsyncSaveWriter.INSTANCE.awaitAll();
        }
        return outcome.get();
    }

    /**
     * Shutdown barrier for every queued save file. The normal path already
     * drained in saveAllChunks(flush); this covers a stop that failed before it.
     */
    @WrapMethod(method = "stopServer()V", require = 1, allow = 1)
    private void fabrolia$awaitSaveFilesOnStop(Operation<Void> original) {
        Throwable failure = null;
        try {
            original.call();
        } catch (Throwable thrown) {
            failure = thrown;
        }
        try {
            com.axalotl.fabrolia.common.save.AsyncSaveWriter.INSTANCE.awaitAll();
        } catch (Throwable writeFailure) {
            if (failure == null) failure = writeFailure;
            else if (writeFailure != failure) failure.addSuppressed(writeFailure);
        }
        try {
            // Every listener is gone: drop what the reconfiguration bookkeeping still holds.
            com.axalotl.fabrolia.common.regions.ReconfigurationDeparture.forgetAtServerStop(
                    (MinecraftServer) (Object) this);
        } catch (Throwable cleanup) {
            if (failure == null) failure = cleanup;
            else if (cleanup != failure) failure.addSuppressed(cleanup);
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    /** A mod's call inside an island's tick. The reload needs the server thread at its beginning and its end. */
    @WrapMethod(method = "reloadResources")
    private CompletableFuture<Void> fabrolia$reloadOnMain(
            Collection<String> packs, Operation<CompletableFuture<Void>> original) {
        if (!IslandMainCall.inIslandTick()) return original.call(packs);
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
