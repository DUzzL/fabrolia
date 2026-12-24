package com.axalotl.fabrolia.common.mixin.world;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.Holder;
import net.minecraft.util.EasingType;
import net.minecraft.util.Keyframe;
import net.minecraft.util.KeyframeTrack;
import net.minecraft.world.attribute.LerpFunction;
import net.minecraft.world.attribute.modifier.AttributeModifier;
import net.minecraft.world.clock.ClockInstance;
import net.minecraft.world.clock.WorldClock;
import net.minecraft.world.timeline.AttributeTrackSampler;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Two islands ask for the value of a timeline in the same moment: the second one while the first one looks at the
 * clock. Somebody asked at tick 1, at noon, and nobody since then. Now it is tick 2 of the cache, at midnight.
 */
class AttributeTrackSamplerMixinTest {
    private static final float NOON = 0.25F;
    private static final float MIDNIGHT = 0.75F;

    /** The premise. When vanilla takes the value first, the mixin has nothing to do any more. */
    @Test
    void vanillaNotesTheTickBeforeItHasTheValue() {
        Clock clock = new Clock();
        AttributeTrackSampler<Float, Float> sampler = new AttributeTrackSampler<>(Holder.direct(new WorldClock()),
                Optional.of(24000), AttributeModifier.override(),
                new KeyframeTrack<>(List.of(new Keyframe<>(0, 0F), new Keyframe<>(24000, 1F)), EasingType.LINEAR),
                LerpFunction.ofFloat(), definition -> clock);
        assertEquals(NOON, sampler.applyTimeBased(0F, 1));

        clock.time = 18000;
        float[] inBetween = new float[1];
        clock.meanwhile = () -> inBetween[0] = sampler.applyTimeBased(0F, 2);
        assertEquals(MIDNIGHT, sampler.applyTimeBased(0F, 2));
        assertEquals(NOON, inBetween[0], "the tick is right and the value is old");
    }

    @Test
    void whoAsksMeanwhileTakesTheValueOfThisTickToo() throws Exception {
        Clock clock = new Clock();
        AttributeTrackSamplerMixin<Float, Float> sampler = new AttributeTrackSamplerMixin<>() {
            @Override
            public Float sampleArgument() {
                return clock.totalTicks() / 24000F;
            }

            @Override
            public AttributeModifier<Float, Float> modifier() {
                return AttributeModifier.override();
            }
        };
        assertEquals(NOON, ask(sampler, 1));

        clock.time = 18000;
        assertEquals(NOON, ask(sampler, 1), "one value per tick, as in vanilla");
        float[] inBetween = new float[1];
        clock.meanwhile = () -> inBetween[0] = ask(sampler, 2);
        assertEquals(MIDNIGHT, ask(sampler, 2));
        assertEquals(MIDNIGHT, inBetween[0]);
    }

    private static float ask(AttributeTrackSamplerMixin<Float, Float> sampler, int tick) {
        try {
            Method handler = AttributeTrackSamplerMixin.class.getDeclaredMethod(
                    "fabrolia$tickAndValueAtOnce", Object.class, int.class, Operation.class);
            handler.setAccessible(true);
            return (Float) handler.invoke(sampler, 0F, tick, null);
        } catch (InvocationTargetException thrown) {
            throw new AssertionError(thrown.getCause());
        } catch (ReflectiveOperationException thrown) {
            throw new AssertionError(thrown);
        }
    }

    private static final class Clock implements ClockInstance {
        private long time = 6000;
        private Runnable meanwhile;

        @Override
        public long totalTicks() {
            Runnable other = meanwhile;
            meanwhile = null;
            if (other != null) other.run();
            return time;
        }

        @Override
        public float partialTick() {
            return 0;
        }

        @Override
        public float rate() {
            return 1;
        }

        @Override
        public boolean isPaused() {
            return false;
        }
    }
}
