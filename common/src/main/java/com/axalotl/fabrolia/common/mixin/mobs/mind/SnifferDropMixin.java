package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.world.entity.animal.sniffer.Sniffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Sniffer.class)
abstract class SnifferDropMixin {
    @Shadow protected abstract void dropSeed();
    @Shadow protected abstract Sniffer.State getState();

    @Inject(method = "dropSeed", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/animal/sniffer/Sniffer;getHeadBlock()Lnet/minecraft/core/BlockPos;"), cancellable = true)
    private void fabrolia$seed(CallbackInfo ci) {
        if (MobTurn.active()) {
            MobTurn.record(() -> {
                if (((Sniffer) (Object) this).isAlive() && getState() == Sniffer.State.DIGGING) dropSeed();
            });
            ci.cancel();
        }
    }
}
