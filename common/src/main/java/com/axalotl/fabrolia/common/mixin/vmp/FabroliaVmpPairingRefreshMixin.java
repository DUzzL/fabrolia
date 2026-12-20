package com.axalotl.fabrolia.common.mixin.vmp;

import com.axalotl.fabrolia.common.regions.IslandEntityTracking;
import net.minecraft.server.level.ServerEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips installed VMP's pre-pairing refresh inside Fabrolia's staged pairing commit.
 *
 * <p>VMP 0.2.0+beta.7.239 injects {@code beforeStartTracking} into
 * {@code ChunkMap.TrackedEntity.updatePlayer} before {@code seenBy.add}. With an
 * empty seenBy it calls {@code vmp$tickAlways} (merged into ServerEntity by VMP at
 * the default priority): {@code tickCount} moves to the next update interval,
 * {@code teleportDelay = 65536}, {@code entity.needsSync = true}, then
 * {@code sendChanges}. Fabrolia commits a staged pairing at the owner tail right
 * after that tail refreshed the ServerEntity cache, so the refresh is redundant;
 * skipping only its {@code sendChanges} would keep the three writes and turn the
 * next publication into a full position sync on a shifted cadence. Vanilla's
 * first pairing writes none of them and runs no body.</p>
 */
@Mixin(value = ServerEntity.class, priority = 1600)
public abstract class FabroliaVmpPairingRefreshMixin {

    @Shadow @Final private ServerEntity.Synchronizer synchronizer;

    @Inject(method = "vmp$tickAlways", at = @At("HEAD"), cancellable = true,
            require = 1, allow = 1, remap = false)
    private void fabrolia$skipCommittedPairingRefresh(CallbackInfo ci) {
        if (IslandEntityTracking.skipsVmpPairingRefresh(this.synchronizer)) ci.cancel();
    }
}
