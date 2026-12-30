package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Warden.class)
abstract class WardenDarknessMixin {
    @Inject(method = "applyDarknessAround", at = @At("HEAD"), cancellable = true)
    private static void fabrolia$darkness(ServerLevel level, Vec3 origin, Entity source, int radius, CallbackInfo ci) {
        if (MobTurn.active()) {
            MobTurn.record(() -> Warden.applyDarknessAround(level, origin, source, radius));
            ci.cancel();
        }
    }
}
