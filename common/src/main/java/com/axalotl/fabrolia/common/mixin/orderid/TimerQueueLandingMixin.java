package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.LandingGate;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.timers.TimerCallback;
import net.minecraft.world.level.timers.TimerQueue;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Queue;

/**
 * Write landing look-ahead (feature off: not applied): the server timer queue reports when its
 * next Main-resident scheduled function is due, so the gate arms that tick's ceiling ahead.
 */
@Mixin(TimerQueue.class)
abstract class TimerQueueLandingMixin<T> implements LandingGate.TimerAccess {
    @Shadow @Final private Queue<TimerQueue.Event<T>> queue;

    @Override
    public long fabrolia$nextMainResidentTrigger(MinecraftServer server) {
        long earliest = Long.MAX_VALUE;
        for (TimerQueue.Event<T> event : this.queue) {
            if (event.triggerTime() >= earliest) continue;
            if (LandingGate.mainResident(server, event.callback())) earliest = event.triggerTime();
        }
        return earliest;
    }

    @Inject(method = "schedule", at = @At("HEAD"), require = 1, allow = 1)
    private void fabrolia$landingScheduled(String id, long time, TimerCallback<T> callback, CallbackInfo ci) {
        LandingGate.timerScheduled(this, time, callback);
    }

    @Inject(method = "remove", at = @At("RETURN"), require = 1)
    private void fabrolia$landingRemoved(String id, CallbackInfoReturnable<Integer> cir) {
        if (cir.getReturnValueI() > 0) LandingGate.timerRemoved(this);
    }
}
