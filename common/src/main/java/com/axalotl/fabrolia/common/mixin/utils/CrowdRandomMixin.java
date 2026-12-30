package com.axalotl.fabrolia.common.mixin.utils;

import com.axalotl.fabrolia.common.regions.CrowdRandom;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = LegacyRandomSource.class, priority = 1100)
abstract class CrowdRandomMixin {
    // Match by identity even after a level reseed revoked its normal worker stripes.
    @Inject(method = "next", at = @At("HEAD"), cancellable = true)
    private void fabrolia$visitDraw(int bits, CallbackInfoReturnable<Integer> cir) {
        LegacyRandomSource visit = CrowdRandom.world(this);
        if (visit != null) cir.setReturnValue(visit.next(bits));
    }

    @Inject(method = "nextGaussian", at = @At("HEAD"), cancellable = true)
    private void fabrolia$visitGaussian(CallbackInfoReturnable<Double> cir) {
        LegacyRandomSource visit = CrowdRandom.world(this);
        if (visit != null) cir.setReturnValue(visit.nextGaussian());
    }
}
