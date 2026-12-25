package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.LandingGate;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Write landing on the all-island fence (feature off: not applied). A fenced Main write first
 * lands on a common boundary of all islands; the gate verifies the landing once every claim is
 * held and moves its ceiling when the fence is released. A head write (a scheduled function)
 * counts the delays of island scheduled ticks from the island's next unit.
 */
@Mixin(value = IslandCommands.class, remap = false)
abstract class IslandCommandsLandingMixin {
    /** The fence that all console commands of one tick share is a tail write, like that of a single command. */
    @Inject(method = "runConsoleCommands", at = @At("HEAD"), require = 1, allow = 1)
    private static void fabrolia$markConsoleCommands(CallbackInfo ci) {
        LandingGate.markTail();
    }

    @Inject(method = "quiesceAllExcept(Lcom/axalotl/fabrolia/common/regions/IslandRegistry$PIsland;J)Z",
            require = 1, allow = 1,
            at = @At(value = "NEW", target = "com/axalotl/fabrolia/common/regions/IslandCommands$GlobalFenceFrame"))
    private static void fabrolia$landBeforeFence(CallbackInfoReturnable<Boolean> cir) {
        LandingGate.globalFenceBegins();
    }

    @Inject(method = "quiesceAllExcept(Lcom/axalotl/fabrolia/common/regions/IslandRegistry$PIsland;J)Z",
            require = 1, allow = 1,
            at = @At(value = "FIELD", opcode = Opcodes.PUTFIELD, shift = At.Shift.AFTER,
                    target = "Lcom/axalotl/fabrolia/common/regions/IslandCommands$GlobalFenceFrame;heldNanos:J"))
    private static void fabrolia$verifyLanding(CallbackInfoReturnable<Boolean> cir) {
        LandingGate.globalFenceHeld();
    }

    @Inject(method = "releaseGlobalFenceFrame", require = 1, allow = 1,
            at = @At(value = "FIELD", opcode = Opcodes.PUTSTATIC, shift = At.Shift.AFTER,
                    target = "Lcom/axalotl/fabrolia/common/regions/IslandCommands;ACTIVE_FENCE:Lcom/axalotl/fabrolia/common/regions/IslandCommands$GlobalFenceFrame;"))
    private static void fabrolia$landingReleased(CallbackInfoReturnable<Throwable> cir) {
        LandingGate.globalFenceReleased();
    }

    @ModifyExpressionValue(method = "rebaseScheduledTick", require = 1, allow = 1, at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/TickDomains;resolveNow(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/ticks/LevelChunkTicks;)J"))
    private static long fabrolia$headDelayBase(long tagNow) {
        return LandingGate.delayBase(tagNow);
    }
}
