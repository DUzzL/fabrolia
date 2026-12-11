package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.parallelised.utils.ParallelSpawnHelper;
import com.axalotl.fabrolia.common.regions.OrderIds;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = ParallelSpawnHelper.class, remap = false)
abstract class LevelUnloadOrderMixin {
    @Inject(method = "onLevelUnload", at = @At("HEAD"))
    private static void fabrolia$unloadOrderLevel(ServerLevel level, CallbackInfo ci) {
        OrderIds.closeLevel(level);
    }
}
