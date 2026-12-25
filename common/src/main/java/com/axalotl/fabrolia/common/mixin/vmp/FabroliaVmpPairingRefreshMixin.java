package com.axalotl.fabrolia.common.mixin.vmp;

import com.axalotl.fabrolia.common.regions.IslandEntityTracking;
import com.axalotl.fabrolia.common.regions.ServerEntityTrackerAccess;
import net.minecraft.server.level.ServerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips VMP's {@code vmp$tickAlways} inside Fabrolia's staged pairing commit: the owner tail
 * already refreshed {@code ServerEntity}, and letting {@code vmp$tickAlways} run would shift
 * cadence and force a full position sync.
 */
@Mixin(value = ServerEntity.class, priority = 1600)
public abstract class FabroliaVmpPairingRefreshMixin {

    @Inject(method = "vmp$tickAlways", at = @At("HEAD"), cancellable = true,
            require = 1, allow = 1, remap = false)
    private void fabrolia$skipCommittedPairingRefresh(CallbackInfo ci) {
        if (IslandEntityTracking.skipsVmpPairingRefresh(
                ((ServerEntityTrackerAccess) this).fabrolia$tracker())) ci.cancel();
    }
}
