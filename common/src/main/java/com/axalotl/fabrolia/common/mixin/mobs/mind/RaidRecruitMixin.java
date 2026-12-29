package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.entity.raid.Raider;
import net.minecraft.world.entity.raid.Raids;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Raid.class)
abstract class RaidRecruitMixin {
    @Inject(method = "joinRaid", at = @At("HEAD"), cancellable = true)
    private void fabrolia$recruit(ServerLevel level, int wave, Raider raider, BlockPos pos, boolean existing,
            CallbackInfo ci) {
        if (!MobTurn.active()) return;
        Raid raid = (Raid) (Object) this;
        MobTurn.record(() -> {
            if (raid.isActive() && !raider.hasActiveRaid() && Raids.canJoinRaid(raider)) {
                raid.joinRaid(level, wave, raider, pos, existing);
            }
        });
        ci.cancel();
    }
}
