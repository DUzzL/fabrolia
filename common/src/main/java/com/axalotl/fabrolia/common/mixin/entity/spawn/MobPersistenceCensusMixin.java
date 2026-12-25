package com.axalotl.fabrolia.common.mixin.entity.spawn;

import com.axalotl.fabrolia.common.parallelised.utils.SpawnCensus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Re-evaluates a mob's census contribution when marked persistent; custom overrides converge at the 256-gt audit. */
@Mixin(Mob.class)
public abstract class MobPersistenceCensusMixin {

    @Inject(method = "setPersistenceRequired()V", at = @At("RETURN"))
    private void fabrolia$censusPersistenceFlip(CallbackInfo ci) {
        Mob self = (Mob) (Object) this;
        if (self.level() instanceof ServerLevel level) {
            SpawnCensus.update(level, self, null);
        }
    }
}
