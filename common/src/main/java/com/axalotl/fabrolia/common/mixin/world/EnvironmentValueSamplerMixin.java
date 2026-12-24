package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.utils.CurveSample;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

/**
 * One value per tick of an environment attribute that does not depend on the place, for example
 * whether monsters burn. Main clears the cached value at the head of its tick while islands ask:
 * <ul>
 *   <li>An island that still worked out the value of the tick before put it into the cleared cache,
 *       and everybody took it for the value of the new tick. A value is kept with its tick here.</li>
 *   <li>Vanilla tests the cached value and then reads the field a second time to return it. A clear
 *       between the two returned null to a caller that unboxes it. Such a caller computes the value
 *       itself.</li>
 * </ul>
 */
@Mixin(targets = "net.minecraft.world.attribute.EnvironmentAttributeSystem$ValueSampler")
public abstract class EnvironmentValueSamplerMixin {

    @Shadow
    private int cacheTickId;

    @Unique
    private CurveSample<Object> fabrolia$sample;

    @Shadow
    protected abstract Object computeValueNotPositional();

    @ModifyExpressionValue(method = "getDimensionValue", require = 2, allow = 2,
            at = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
                    target = "Lnet/minecraft/world/attribute/EnvironmentAttributeSystem$ValueSampler;cachedTickValue:Ljava/lang/Object;"))
    private Object fabrolia$cachedInThisTick(Object cached) {
        CurveSample<Object> sample = fabrolia$sample;
        return sample != null && sample.tick() == cacheTickId ? sample.value() : null;
    }

    @WrapOperation(method = "getDimensionValue", require = 1, allow = 1,
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/attribute/EnvironmentAttributeSystem$ValueSampler;computeValueNotPositional()Ljava/lang/Object;"))
    private Object fabrolia$keepWithItsTick(@Coerce Object sampler, Operation<Object> original) {
        int tick = cacheTickId;
        Object value = original.call(sampler);
        fabrolia$sample = new CurveSample<>(tick, value);
        return value;
    }

    @ModifyReturnValue(method = "getDimensionValue", at = @At("RETURN"), require = 2)
    private Object fabrolia$neverTheClearedCache(Object cached) {
        return cached != null ? cached : computeValueNotPositional();
    }
}
