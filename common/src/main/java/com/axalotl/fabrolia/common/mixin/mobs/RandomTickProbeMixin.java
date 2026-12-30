package com.axalotl.fabrolia.common.mixin.mobs;

import com.axalotl.fabrolia.common.regions.RandomChunkPass;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Both vanilla and Lithium call the state, not the block or fluid directly. */
@Mixin(value = {BlockBehaviour.BlockStateBase.class, FluidState.class}, priority = 2000)
abstract class RandomTickProbeMixin {
    @Inject(method = "randomTick", at = @At("HEAD"), cancellable = true)
    private void fabrolia$probeReaction(CallbackInfo ci) {
        if (RandomChunkPass.reacting()) ci.cancel();
    }
}

@Mixin(value = ServerLevel.class, priority = 2000)
abstract class PrecipitationProbeMixin {
    @Inject(method = "tickPrecipitation", at = @At("HEAD"), cancellable = true)
    private void fabrolia$probePrecipitation(CallbackInfo ci) {
        if (RandomChunkPass.reacting()) ci.cancel();
    }
}
