package com.axalotl.fabrolia.neoforge.mixin.world;

import com.axalotl.fabrolia.common.regions.FreshBlockEntities;
import com.axalotl.fabrolia.neoforge.world.NeoForgeFreshBlockEntities;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Routes NeoForge's fresh block entities to their chunk owner's queue ({@link FreshBlockEntities}),
 * draining NeoForge's own lists into the queues when Fabrolia takes over the level.
 */
@Mixin(Level.class)
public abstract class LevelFreshBlockEntitiesMixin implements NeoForgeFreshBlockEntities.OwnLists {

    @Shadow
    @Final
    private List<BlockEntity> freshBlockEntities;

    @Shadow
    @Final
    private List<BlockEntity> pendingFreshBlockEntities;

    @Inject(method = "addFreshBlockEntities(Ljava/util/Collection;)V", at = @At("HEAD"), cancellable = true,
            require = 1, allow = 1)
    private void fabrolia$queueForOwner(Collection<BlockEntity> blockEntities, CallbackInfo ci) {
        if (FreshBlockEntities.offer((Level) (Object) this, blockEntities)) {
            ci.cancel();
        }
    }

    @Override
    public List<BlockEntity> fabrolia$takeFreshBlockEntities() {
        if (this.freshBlockEntities.isEmpty() && this.pendingFreshBlockEntities.isEmpty()) return List.of();
        List<BlockEntity> taken = new ArrayList<>(this.freshBlockEntities);
        taken.addAll(this.pendingFreshBlockEntities);
        this.freshBlockEntities.clear();
        this.pendingFreshBlockEntities.clear();
        return taken;
    }
}
