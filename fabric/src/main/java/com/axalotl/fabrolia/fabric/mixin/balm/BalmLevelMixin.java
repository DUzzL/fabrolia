package com.axalotl.fabrolia.fabric.mixin.balm;

import com.axalotl.fabrolia.common.regions.FreshBlockEntities;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;

/**
 * See {@link com.axalotl.fabrolia.fabric.compat.BalmFreshBlockEntities}. Applied only with Balm. The
 * priority is above Balm's own (1000): the target method comes from its mixin. A Balm version
 * without the method is reported by that class at start-up, not by a failed start.
 */
@Mixin(value = Level.class, priority = 1500)
public abstract class BalmLevelMixin {

    @Dynamic("merged by net.blay09.mods.balm.fabric.internal.mixin.LevelMixin")
    @Inject(method = "balm$scheduleBlockEntityOnLoad(Ljava/util/Collection;)V", at = @At("HEAD"),
            cancellable = true, remap = false, require = 0)
    private void fabrolia$queueForOwner(Collection<BlockEntity> blockEntities, CallbackInfo ci) {
        if (FreshBlockEntities.offer((Level) (Object) this, blockEntities)) {
            ci.cancel();
        }
    }
}
