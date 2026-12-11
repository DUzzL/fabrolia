package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandFunctionHead;
import com.axalotl.fabrolia.common.regions.LandingGate;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Write landing (feature off: not applied): the server timer queue tick on Main. Its fences are
 * head writes; when it ends, the gate moves the ceiling to the next due scheduled function.
 */
@Mixin(value = IslandFunctionHead.class, remap = false)
abstract class FunctionHeadLandingMixin {
    @Inject(method = "beginTimerTick", at = @At("HEAD"), require = 1, allow = 1)
    private static void fabrolia$landingTimerBegins(CallbackInfoReturnable<Boolean> cir) {
        LandingGate.timerTickBegins();
    }

    @Inject(method = "endTimerTick", at = @At("HEAD"), require = 1, allow = 1)
    private static void fabrolia$landingTimerEnds(MinecraftServer server, CallbackInfo ci) {
        LandingGate.timerTickEnds(server);
    }
}
