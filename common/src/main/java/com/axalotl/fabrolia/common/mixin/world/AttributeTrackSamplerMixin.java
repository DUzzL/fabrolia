package com.axalotl.fabrolia.common.mixin.world;

import net.minecraft.world.attribute.modifier.AttributeModifier;
import net.minecraft.world.timeline.AttributeTrackSampler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

@Mixin(AttributeTrackSampler.class)
abstract class AttributeTrackSamplerMixin<Value, Argument> {
    @Unique private volatile Sample<Argument> fabrolia$sample;

    @Shadow public abstract Argument sampleArgument();
    @Shadow public abstract AttributeModifier<Value, Argument> modifier();

    /**
     * @author Fabrolia
     * @reason Publish the argument together with the tick it was sampled for.
     */
    @Overwrite
    public Value applyTimeBased(Value value, int tickId) {
        Sample<Argument> sample = fabrolia$sample;
        Argument argument;
        if (sample != null && sample.tickId() == tickId && sample.argument() != null) {
            argument = sample.argument();
        } else {
            argument = sampleArgument();
            fabrolia$sample = new Sample<>(tickId, argument);
        }
        return modifier().apply(value, argument);
    }

    record Sample<A>(int tickId, A argument) {}
}
