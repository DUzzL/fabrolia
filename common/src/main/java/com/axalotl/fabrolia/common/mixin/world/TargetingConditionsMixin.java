package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.DistantItems;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Vanilla asks for the distance last. So every animal looks into the hands of every player of the level before it
 * follows one of them, see {@link DistantItems#onlyGlance}.
 */
@Mixin(TargetingConditions.class)
public abstract class TargetingConditionsMixin {

    @ModifyVariable(method = "test", at = @At("HEAD"), argsOnly = true, ordinal = 1)
    private LivingEntity fabrolia$onlyGlances(LivingEntity target) {
        if (target instanceof Player) DistantItems.onlyGlance(true);
        return target;
    }

    @ModifyReturnValue(method = "test", at = @At("RETURN"))
    private boolean fabrolia$glanced(boolean suits, @Local(argsOnly = true, ordinal = 1) LivingEntity target) {
        if (target instanceof Player) DistantItems.onlyGlance(false);
        return suits;
    }
}
