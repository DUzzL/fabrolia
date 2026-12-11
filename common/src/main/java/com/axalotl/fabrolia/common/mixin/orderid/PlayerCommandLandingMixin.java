package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.LandingGate;
import com.axalotl.fabrolia.common.regions.PlayerCommandFenceScope;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Write landing (feature off: not applied): a parsed Main command (a player's command packet)
 * reaches its fence decision. Its fence is a tail write.
 */
@Mixin(value = PlayerCommandFenceScope.class, remap = false)
abstract class PlayerCommandLandingMixin {
    @Inject(method = "claimParsedCommand", at = @At("HEAD"), require = 1, allow = 1)
    private static void fabrolia$markTailWrite(CallbackInfoReturnable<Boolean> cir) {
        LandingGate.markTail();
    }
}
