package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.world.entity.ai.behavior.AssignProfessionFromJobSite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(AssignProfessionFromJobSite.class)
abstract class AssignJobMixin {
    // Conversion replaces the running brain. Advance the rival cache generation only after every scan.
    @Inject(method = "lambda$create$2", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/behavior/declarative/MemoryAccessor;erase()V"))
    private static void fabrolia$assign(CallbackInfoReturnable<Boolean> cir) {
        MobTurn.gate("assign job");
    }
}
