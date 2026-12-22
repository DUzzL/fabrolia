package com.axalotl.fabrolia.common.mixin.world;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * One value per tick of an environment attribute that does not depend on the place, for example
 * whether monsters burn. Vanilla tests the cached value and then reads the field a second time to
 * return it. Main clears the field at the head of its tick while islands ask, and a clear between
 * the two reads returned null to a caller that unboxes it. Such a caller computes the value itself.
 */
@Mixin(targets = "net.minecraft.world.attribute.EnvironmentAttributeSystem$ValueSampler")
public abstract class EnvironmentValueSamplerMixin {

    @Shadow
    protected abstract Object computeValueNotPositional();

    @ModifyReturnValue(method = "getDimensionValue", at = @At("RETURN"), require = 2)
    private Object fabrolia$neverTheClearedCache(Object cached) {
        return cached != null ? cached : computeValueNotPositional();
    }
}
