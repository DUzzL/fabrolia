package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.FunctionPlan;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandFunctionHead;
import com.axalotl.fabrolia.common.regions.IslandFunctionScope;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.timers.FunctionCallback;
import net.minecraft.world.level.timers.FunctionTagCallback;
import net.minecraft.world.level.timers.TimerCallback;
import net.minecraft.world.level.timers.TimerQueue;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.HashSet;
import java.util.Queue;
import java.util.Set;

/**
 * Grants the unbounded function-fence capability only at vanilla's {@code FunctionCallback}/
 * {@code FunctionTagCallback} dispatch edge; custom callbacks keep the bounded fence.
 * Coalesces two or more due Main-resident callbacks into one fence around {@code tick}.
 * Partitioned 1t self-rearming loops dispatch via {@link IslandFunctionHead#dispatchLoopCallback}
 * (re-arming and running only Main's remainder; a remainder that takes the fence keeps it until
 * tick end). Island function bodies are forbidden from touching the server queue.
 */
@Mixin(TimerQueue.class)
public abstract class TimerQueueMixin<T> implements IslandFunctionHead.Timers {

    @Shadow @Final private Queue<TimerQueue.Event<T>> queue;

    @WrapMethod(method = "tick")
    private void fabrolia$fenceDueFunctionsOnce(T context, long currentTick, Operation<Void> original) {
        if (!(context instanceof MinecraftServer server)
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            original.call(context, currentTick);
            return;
        }
        boolean opened = IslandFunctionHead.beginTimerTick();
        Throwable failure = null;
        try {
            fabrolia$tickServerQueue(server, context, currentTick, original);
        } catch (Throwable thrown) {
            failure = thrown;
        }
        try {
            IslandFunctionHead.endTimerTick(server);
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        if (opened && IslandFunctionHead.closeTimerTickFence()) {
            // Release a remainder pass's held fence once, behind any primary failure.
            IslandCommands.releaseAllExceptAndPropagate(
                    failure == null ? null : RegionScheduler.publishFatalAndSelectWinner(failure));
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    @Unique
    private void fabrolia$tickServerQueue(MinecraftServer server, T context, long currentTick,
                                          Operation<Void> original) {
        if (!IslandCommands.requiresMainFence()
                || IslandCommands.fenceWindowHeld()
                || fabrolia$dueFunctionCallbacks(server, currentTick) < 2) {
            original.call(context, currentTick);
            return;
        }
        boolean took = IslandCommands.quiesceAllExcept(null);
        if (!took) {
            // Legitimate when the last async level went inactive between the check and quiesce.
            if (IslandCommands.requiresMainFence() && !IslandCommands.fenceWindowHeld()) {
                IslandCommands.publishAndPropagate(new IllegalStateException(
                        "could not fence the scheduled-function dispatch at game time " + currentTick));
                return;
            }
            original.call(context, currentTick);
            return;
        }
        Throwable failure = null;
        try {
            RegionScheduler.commitSuccessIfHealthy(IslandCommands.SCHEDULED_WINDOWS::increment);
            IslandCommands.settleHandedOver();
            RegionScheduler.runSuccessBodyIfHealthy(() -> original.call(context, currentTick));
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        IslandCommands.releaseAllExceptAndPropagate(failure);
    }

    /** Counts due Main-resident function callbacks (capped at 2; heap is unordered). */
    @Unique
    private int fabrolia$dueFunctionCallbacks(MinecraftServer server, long currentTick) {
        TimerQueue.Event<T> head = this.queue.peek();
        if (head == null || head.triggerTime() > currentTick) return 0;
        int due = 0;
        for (TimerQueue.Event<T> event : this.queue) {
            if (event.triggerTime() > currentTick) continue;
            TimerCallback<T> callback = event.callback();
            boolean mainResident = callback instanceof FunctionTagCallback
                    || (callback instanceof FunctionCallback fc
                            && (IslandFunctionHead.wholeTick(server)
                                || !IslandFunctionHead.islandLoop(server, fc.functionId())));
            if (mainResident && ++due >= 2) return due;
        }
        return due;
    }

    @Override
    public boolean fabrolia$orderedFunctionDue(FunctionPlan plan, long time) {
        TimerQueue.Event<T> head = this.queue.peek();
        if (head == null || head.triggerTime() > time) return false;
        boolean sawLoop = false;
        Set<Identifier> dueLoops = null;
        for (TimerQueue.Event<T> event : this.queue) {
            if (event.triggerTime() > time) continue;
            boolean tag = event.callback() instanceof FunctionTagCallback;
            Identifier id;
            if (event.callback() instanceof FunctionCallback fc) id = fc.functionId();
            else if (event.callback() instanceof FunctionTagCallback tc) id = tc.tagId();
            else return true; // An opaque callback can invoke even a dormant function.
            boolean islandLoop = !tag && plan.partitionedLoop(id) != null;
            if (islandLoop) {
                if (dueLoops != null) continue;
                if (!sawLoop) {
                    sawLoop = true;
                    continue;
                }
            } else if (plan.looseTimer(id, tag)) continue;
            if (!plan.partitionedLoops) return true;
            if (dueLoops == null) {
                // The heap is unordered. Collect once at the first conflict or second loop.
                // Distinct event names can call the same loop twice; an island pass runs it only once.
                dueLoops = new HashSet<>();
                for (TimerQueue.Event<T> other : this.queue) {
                    if (other.triggerTime() <= time && other.callback() instanceof FunctionCallback loop
                            && plan.partitionedLoop(loop.functionId()) != null
                            && !dueLoops.add(loop.functionId())) return true;
                }
            }
            if (!islandLoop && plan.orderedWith(id, tag, dueLoops)) return true;
        }
        return false;
    }

    @Inject(method = "schedule", at = @At("HEAD"))
    private void fabrolia$guardSchedule(String id, long time, TimerCallback<T> callback, CallbackInfo ci) {
        IslandFunctionScope.forbid("TimerQueue.schedule(" + id + ")");
        Object self = this;
        if (self instanceof TimerQueue<?> q && fabrolia$serverQueue(q)) {
            IslandFunctionHead.timerEventScheduled(id);
        }
    }

    @Inject(method = "remove", at = @At("HEAD"))
    private void fabrolia$guardRemove(String id, CallbackInfoReturnable<Integer> cir) {
        IslandFunctionScope.forbid("TimerQueue.remove(" + id + ")");
        Object self = this;
        if (self instanceof TimerQueue<?> q && fabrolia$serverQueue(q)) {
            IslandFunctionHead.timerEventRemoved(id);
        }
    }

    @Unique
    private static boolean fabrolia$serverQueue(TimerQueue<?> q) {
        var server = RegionScheduler.getServer();
        return server != null && server.getScheduledEvents() == q
                && RegionalPlayerEntityTicksV2.isPhysicalServerThread(server);
    }

    @WrapOperation(
            method = "tick",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/timers/TimerCallback;handle("
                            + "Ljava/lang/Object;"
                            + "Lnet/minecraft/world/level/timers/TimerQueue;J)V"),
            require = 1,
            allow = 1)
    private void fabrolia$markScheduledFunctionCallback(
            TimerCallback<T> callback, T context, TimerQueue<T> queue,
            long triggerTime, Operation<Void> original) {
        if (callback instanceof FunctionCallback fc && context instanceof MinecraftServer server
                && IslandFunctionHead.dispatchLoopCallback(server, fc.functionId())) {
            return;
        }
        if (callback instanceof FunctionCallback
                || callback instanceof FunctionTagCallback) {
            IslandCommands.runMainScheduledFunctionCallback(
                    () -> original.call(callback, context, queue, triggerTime));
            return;
        }
        original.call(callback, context, queue, triggerTime);
    }
}
