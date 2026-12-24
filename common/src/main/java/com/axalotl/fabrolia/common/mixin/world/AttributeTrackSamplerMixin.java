package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.utils.CurveSample;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.attribute.modifier.AttributeModifier;
import net.minecraft.world.timeline.AttributeTrackSampler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * What a timeline says in this tick, for example whether turtle eggs hatch or eyeblossoms open. Vanilla
 * takes the value once per tick, but notes the tick first and the value afterwards. An island that asks in
 * between gets the value of the last question, which can be hours old: an egg hatches by day. Here the tick
 * and its value are one object.
 */
@Mixin(AttributeTrackSampler.class)
public abstract class AttributeTrackSamplerMixin<Value, Argument> {

    @Unique
    private CurveSample<Argument> fabrolia$sample;

    @Shadow
    public abstract Argument sampleArgument();

    @Shadow
    public abstract AttributeModifier<Value, Argument> modifier();

    @WrapMethod(method = "applyTimeBased")
    private Value fabrolia$tickAndValueAtOnce(Value baseValue, int cacheTickId, Operation<Value> original) {
        CurveSample<Argument> sample = fabrolia$sample;
        if (sample == null || sample.tick() != cacheTickId) {
            sample = new CurveSample<>(cacheTickId, sampleArgument());
            fabrolia$sample = sample;
        }
        return modifier().apply(baseValue, sample.value());
    }
}
