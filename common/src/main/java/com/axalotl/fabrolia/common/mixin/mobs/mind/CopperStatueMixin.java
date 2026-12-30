package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CopperGolem.class)
abstract class CopperStatueMixin {
    @Inject(method = "turnToStatue", at = @At("HEAD"), cancellable = true)
    private void fabrolia$statue(ServerLevel level, CallbackInfo ci) {
        if (!MobTurn.gate("copper statue")) return;
        CopperGolem actor = (CopperGolem) (Object) this;
        // The weathering chance already passed. Recheck just the contested placement.
        if (!actor.isAlive() || !level.getBlockState(actor.blockPosition()).isAir()) ci.cancel();
    }
}
