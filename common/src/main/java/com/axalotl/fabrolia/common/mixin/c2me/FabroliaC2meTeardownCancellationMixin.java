package com.axalotl.fabrolia.common.mixin.c2me;

import com.axalotl.fabrolia.common.regions.AfterIslandTick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.ishland.flowsched.scheduler.Cancellable", remap = false)
public abstract class FabroliaC2meTeardownCancellationMixin implements AfterIslandTick.Cancellation {
    @Unique private volatile Runnable fabrolia$teardownWake;

    @Override public void fabrolia$wakeOnCancellation(Runnable wake) {
        fabrolia$teardownWake = wake;
    }

    @Inject(method = "cancel()Z", at = @At("RETURN"), require = 1)
    private void fabrolia$ticketChanged(CallbackInfoReturnable<Boolean> cir) {
        var wake = fabrolia$teardownWake;
        if (wake != null && cir.getReturnValueZ()) wake.run();
    }
}
