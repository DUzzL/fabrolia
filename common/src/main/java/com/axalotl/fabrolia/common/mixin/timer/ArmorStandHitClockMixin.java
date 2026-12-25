package com.axalotl.fabrolia.common.mixin.timer;

import com.axalotl.fabrolia.common.regions.TimerClocks;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.decoration.ArmorStand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Moves the stand's timers to the attacker's clock before {@code hurtServer} compares and
 * stamps {@code lastHit} (e.g. a Main attacker hitting an island stand); the stand's next
 * tick moves them back ({@code EntityTimerClockMixin}).
 */
@Mixin(ArmorStand.class)
public abstract class ArmorStandHitClockMixin {

    @Inject(method = "hurtServer", at = @At("HEAD"))
    private void fabrolia$hitWindowOnTheAttackersClock(ServerLevel level, DamageSource source, float damage,
                                                      CallbackInfoReturnable<Boolean> cir) {
        TimerClocks.ensureCurrent((TimerClocks.Stamped) (Object) this, level);
    }
}
