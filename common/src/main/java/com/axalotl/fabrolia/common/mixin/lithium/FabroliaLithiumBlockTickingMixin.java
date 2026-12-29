package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.common.regions.C2meBlockTicking;
import com.bawnorton.mixinsquared.TargetHandler;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Lithium inlines LevelChunk.isTicking and otherwise skips C2ME's gate until the saved ticks are unpacked. */
@Mixin(targets = "net.minecraft.world.level.chunk.LevelChunk$BoundTickingBlockEntity", priority = 2000)
public abstract class FabroliaLithiumBlockTickingMixin {
    @Dynamic("Lithium's world-border redirect")
    @TargetHandler(mixin = "net.caffeinemc.mods.lithium.mixin.world.block_entity_ticking.world_border.DirectBlockEntityTickInvokerMixin",
            name = "cachedCanTickBlockEntity", prefix = "redirect")
    @ModifyReturnValue(method = "@MixinSquared:Handler", at = @At("RETURN"), require = 1, remap = false)
    private boolean fabrolia$requireBlockTicking(boolean allowed, LevelChunk chunk) {
        return allowed && (!(chunk instanceof C2meBlockTicking gate) || gate.c2me$isBlockTicking());
    }
}
