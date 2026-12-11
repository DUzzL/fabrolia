package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.ConsoleCommandFenceScope;
import com.axalotl.fabrolia.common.regions.LandingGate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Write landing (feature off: not applied): a prefixed Main command (console, RCON, a mod's call)
 * reaches its fence decision. Its fence is a tail write; the mark is Main-only and cleared when
 * the command returns.
 */
@Mixin(value = ConsoleCommandFenceScope.class, remap = false)
abstract class ConsoleCommandLandingMixin {
    @Inject(method = "claimDedicatedConsolePrefixedCommand", at = @At("HEAD"), require = 1, allow = 1)
    private static void fabrolia$markTailWrite(CallbackInfoReturnable<Boolean> cir) {
        LandingGate.markTail();
    }
}
