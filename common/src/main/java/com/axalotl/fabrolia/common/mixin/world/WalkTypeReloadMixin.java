package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.parallelised.utils.WalkTypeCache;
import net.minecraft.server.ReloadableServerResources;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Block classification reads tags. */
@Mixin(ReloadableServerResources.class)
public abstract class WalkTypeReloadMixin {
    @Inject(method = "updateComponentsAndStaticRegistryTags", at = @At("TAIL"))
    private void fabrolia$reclassify(CallbackInfo ci) {
        WalkTypeCache.reload();
    }
}
