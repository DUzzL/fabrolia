package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandTickUnit;
import com.axalotl.fabrolia.common.regions.TemporalControl;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Write landing on the rate pacer (feature off: not applied, the pacer runs as compiled). The
 * deadline tail of {@code fire} asks the landing gate whether a unit holds at the ceiling or is
 * pulled below a landing boundary; each daemon pass re-arms the queued tickets a landing pulls.
 */
@Mixin(value = TemporalControl.Pacer.class, remap = false)
abstract class PacerLandingMixin {
    @Inject(method = "fire", cancellable = true, require = 1, allow = 1, at = @At(value = "FIELD",
            opcode = Opcodes.GETFIELD,
            target = "Lcom/axalotl/fabrolia/common/regions/IslandRegistry$PIsland;nextDeadlineNanos:J"))
    private void fabrolia$landingAdmission(@Coerce Object entry,
            CallbackInfoReturnable<IslandTickUnit.AttemptReceipt> cir) {
        if (TemporalControl.Pacer.landingActive()) cir.setReturnValue(TemporalControl.Pacer.landingFire(entry));
    }

    @Inject(method = "run", require = 1, allow = 1, at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lcom/axalotl/fabrolia/common/regions/TemporalControl$Pacer;pullReleasedClaimRetries()V"))
    private void fabrolia$landingPull(CallbackInfo ci) throws InterruptedException {
        ((TemporalControl.Pacer) (Object) this).landingPass();
    }
}
