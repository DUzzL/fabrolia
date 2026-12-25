package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.VibrationDomains;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.gameevent.vibrations.VibrationInfo;
import net.minecraft.world.level.gameevent.vibrations.VibrationSelector;
import net.minecraft.world.level.gameevent.vibrations.VibrationSystem;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Stamps a vibration candidate with the listener's own clock instead of the emitting thread's (see
 * {@link VibrationDomains}). Both ways to schedule a vibration pass through {@code scheduleVibration}.
 */
@Mixin(VibrationSystem.Listener.class)
public abstract class VibrationListenerClockMixin {

    @WrapOperation(method = "scheduleVibration",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/gameevent/vibrations/VibrationSelector;addCandidate(Lnet/minecraft/world/level/gameevent/vibrations/VibrationInfo;J)V"))
    private void fabrolia$stampInListenerDomain(VibrationSelector selector, VibrationInfo info,
                                                long emitterStamp, Operation<Void> original,
                                                @Local(argsOnly = true) ServerLevel level,
                                                @Local(argsOnly = true, ordinal = 1) Vec3 dest) {
        original.call(selector, info, VibrationDomains.listenerStamp(level, dest));
    }
}
