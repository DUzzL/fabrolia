package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.LandingGate;
import net.minecraft.commands.Commands;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Write landing (feature off: not applied): a Main command that took no fence must not leave its
 * tail mark to an unrelated later fence.
 */
@Mixin(Commands.class)
abstract class CommandsLandingMixin {
    @Inject(method = "performPrefixedCommand(Lnet/minecraft/commands/CommandSourceStack;Ljava/lang/String;)V",
            at = @At("RETURN"), require = 1)
    private void fabrolia$clearPrefixedMark(CallbackInfo ci) {
        LandingGate.clearMark();
    }

    // 26.4: performCommand is static (CommandSourceStack, ParseBox.Result, String).
    @Inject(method = "performCommand(Lnet/minecraft/commands/CommandSourceStack;"
            + "Lnet/minecraft/commands/ParseBox$Result;Ljava/lang/String;)V",
            at = @At("RETURN"), require = 1)
    private static void fabrolia$clearParsedMark(CallbackInfo ci) {
        LandingGate.clearMark();
    }
}
