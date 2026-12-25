package com.axalotl.fabrolia.common.mixin.lithium;

import com.bawnorton.mixinsquared.TargetHandler;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Keeps Lithium's pushable-entity side index conservative ({@code null}) while Fabrolia resolves
 * {@link Entity#getInBlockState()} misses outside the entity cache monitor. Returning {@code null}
 * prevents unsynchronised {@code inBlockState} reads from hiding a pushable entity (exact
 * predicates still run) and avoids holding the entity monitor across world calls.
 */
@Mixin(value = Entity.class, priority = 2000)
public abstract class FabroliaLithiumInBlockStateMixin {

    @Dynamic("Lithium cache-publication handler selected through MixinSquared")
    @TargetHandler(
            mixin = "net.caffeinemc.mods.lithium.mixin.entity.collisions.unpushable_cramming.EntityMixin",
            name = "onBlockCached",
            prefix = "handler")
    @ModifyExpressionValue(
            method = "@MixinSquared:Handler",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/world/entity/Entity;inBlockState:"
                            + "Lnet/minecraft/world/level/block/state/BlockState;",
                    opcode = Opcodes.GETFIELD),
            require = 1,
            allow = 1,
            remap = false)
    private BlockState fabrolia$conservativeLithiumCacheState(BlockState original) {
        return null;
    }

    @Dynamic("Lithium-added feet-block cache accessor")
    @ModifyReturnValue(
            method = "lithium$getCachedFeetBlockState()"
                    + "Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("RETURN"),
            require = 1,
            remap = false)
    private BlockState fabrolia$conservativeLithiumFeetBlockState(BlockState original) {
        return null;
    }
}
