package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.VibrationDomains;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.gameevent.vibrations.VibrationInfo;
import net.minecraft.world.level.gameevent.vibrations.VibrationSelector;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;

/**
 * Makes the selector safe for several clocks (see {@link VibrationDomains}). {@code addCandidate} runs on whatever
 * thread emitted the event, the other two methods where the listener ticks: the synchronized wraps make the hand-off
 * atomic. A pending candidate stamped ahead of the listener's clock cannot come from that clock; vanilla would keep
 * it and discard every newer one, so it is cleared when a new candidate arrives. With one clock this never happens.
 */
@Mixin(VibrationSelector.class)
public abstract class VibrationSelectorMixin {

    @Shadow public abstract void startOver();

    /** Stamp of the pending candidate (vanilla's record is private); guarded by the synchronized wraps. */
    @Unique
    private long fabrolia$pendingStamp = VibrationDomains.NO_STAMP;

    /** A loaded candidate can carry a stamp of another clock. */
    @Inject(method = "<init>(Ljava/util/Optional;J)V", at = @At("TAIL"))
    private void fabrolia$initPendingStamp(Optional<?> currentVibration, long tick, CallbackInfo ci) {
        if (currentVibration.isPresent()) {
            this.fabrolia$pendingStamp = tick;
        }
    }

    @WrapMethod(method = "addCandidate")
    private synchronized void fabrolia$healThenAdd(VibrationInfo newVibration, long tickTime,
                                                   Operation<Void> original) {
        if (VibrationDomains.pendingIsFutureResidue(this.fabrolia$pendingStamp, tickTime)) {
            this.startOver(); // also clears the stamp, see the wrap below
        }
        original.call(newVibration, tickTime);
        if (this.fabrolia$pendingStamp == VibrationDomains.NO_STAMP) {
            // An occupied slot keeps its stamp: vanilla replaces only candidates of the same tick.
            this.fabrolia$pendingStamp = tickTime;
        }
    }

    @WrapMethod(method = "chosenCandidate")
    private synchronized Optional<VibrationInfo> fabrolia$syncChoose(long time,
                                                                     Operation<Optional<VibrationInfo>> original) {
        return original.call(time);
    }

    @WrapMethod(method = "startOver")
    private synchronized void fabrolia$syncStartOver(Operation<Void> original) {
        original.call();
        this.fabrolia$pendingStamp = VibrationDomains.NO_STAMP;
    }
}
