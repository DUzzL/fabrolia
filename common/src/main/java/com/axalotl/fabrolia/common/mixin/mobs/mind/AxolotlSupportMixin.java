package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.world.entity.animal.axolotl.Axolotl;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Axolotl.class)
abstract class AxolotlSupportMixin {
    // Each reward extends the current effect. Computing its duration before replay loses overlapping rewards.
    @Inject(method = "applySupportingEffects", at = @At("HEAD"), cancellable = true)
    private void fabrolia$reward(Player player, CallbackInfo ci) {
        if (!MobTurn.active()) return;
        Axolotl actor = (Axolotl) (Object) this;
        MobTurn.record(() -> actor.applySupportingEffects(player));
        ci.cancel();
    }
}
