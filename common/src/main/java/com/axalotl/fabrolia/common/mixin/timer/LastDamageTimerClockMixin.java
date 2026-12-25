package com.axalotl.fabrolia.common.mixin.timer;

import com.axalotl.fabrolia.common.regions.TimerClocks;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Timer clock fix ({@link TimerClocks}): a hit from Main (a command) is stamped in W, while the entity's timers
 * are in the clock of its island. All of them move to the clock of the writer before it stamps.
 */
@Mixin(LivingEntity.class)
public abstract class LastDamageTimerClockMixin {

    @Inject(method = "setLastDamageSource", at = @At("HEAD"))
    private void fabrolia$stampOnWritersClock(DamageSource source, CallbackInfo ci) {
        if (((LivingEntity) (Object) this).level() instanceof ServerLevel level) {
            TimerClocks.ensureCurrent((TimerClocks.Stamped) this, level);
        }
    }
}
