package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.TamableAnimal;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(TamableAnimal.class)
public abstract class TamableAnimalMixin {
    // Leave all ten tries and the conditional Y draws in vanilla. Only replace the foreign lookup.
    @Inject(method = "canTeleportTo", at = @At("HEAD"), cancellable = true)
    private void fabrolia$noLanding(BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (Thread.currentThread() instanceof RegionWorkerThread w && w.petWithoutLanding == (Object) this) {
            cir.setReturnValue(false);
        }
    }
}
