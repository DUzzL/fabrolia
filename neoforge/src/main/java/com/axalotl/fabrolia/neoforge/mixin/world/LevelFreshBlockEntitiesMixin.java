package com.axalotl.fabrolia.neoforge.mixin.world;

import com.axalotl.fabrolia.common.regions.FreshBlockEntities;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;

/**
 * FIX11 26.4 (owner question 8): NeoForge's fresh block entities go to the queue of their chunk's
 * owner, which calls {@code onLoad()} at the head of its block-entity phase ({@link FreshBlockEntities}).
 * NeoForge's own lists are drained only at the head of {@code Level.tickBlockEntities}, which Fabrolia
 * replaces, and island workers appended to them concurrently.
 */
@Mixin(Level.class)
public abstract class LevelFreshBlockEntitiesMixin {

    @Inject(method = "addFreshBlockEntities(Ljava/util/Collection;)V", at = @At("HEAD"), cancellable = true,
            require = 1, allow = 1)
    private void fabrolia$queueForOwner(Collection<BlockEntity> blockEntities, CallbackInfo ci) {
        if (FreshBlockEntities.offer((Level) (Object) this, blockEntities)) {
            ci.cancel();
        }
    }
}
