package com.axalotl.fabrolia.common.mixin.world;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.atomic.AtomicReference;

@Mixin(targets = "net.minecraft.world.attribute.EnvironmentAttributeSystem$ValueSampler")
abstract class EnvironmentValueSamplerMixin<Value> {
    @Unique private final AtomicReference<TickValue<Value>> fabrolia$cache =
            new AtomicReference<>(new TickValue<>(0, null));

    @Shadow
    private Value computeValueNotPositional() {
        throw new AssertionError();
    }

    /**
     * @author Fabrolia
     * @reason Advancing the generation and clearing its value are one publication.
     */
    @Overwrite
    public void invalidateTickCache() {
        fabrolia$cache.updateAndGet(previous -> new TickValue<>(previous.tickId() + 1, null));
    }

    /**
     * @author Fabrolia
     * @reason A computation that spans invalidation must not populate the next generation.
     */
    @Overwrite
    public Value getDimensionValue() {
        for (;;) {
            TickValue<Value> snapshot = fabrolia$cache.get();
            if (snapshot.value() != null) {
                return snapshot.value();
            }
            Value value = computeValueNotPositional();
            if (value == null ? fabrolia$cache.get() == snapshot
                    : fabrolia$cache.compareAndSet(snapshot, new TickValue<>(snapshot.tickId(), value))) {
                return value;
            }
        }
    }

    @ModifyExpressionValue(method = {"computeValueNotPositional", "computeValuePositional", "getValuePerLayer"},
            at = @At(value = "FIELD", target =
                    "Lnet/minecraft/world/attribute/EnvironmentAttributeSystem$ValueSampler;cacheTickId:I"),
            require = 3, allow = 3)
    private int fabrolia$cacheTickId(int unused) {
        return fabrolia$cache.get().tickId();
    }

    record TickValue<V>(int tickId, V value) {}
}
