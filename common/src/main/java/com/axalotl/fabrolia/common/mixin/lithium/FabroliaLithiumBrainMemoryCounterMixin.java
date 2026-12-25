package com.axalotl.fabrolia.common.mixin.lithium;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.ai.Brain;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Replaces Lithium's plain non-volatile {@code memoryModCount} on {@link Brain} with an
 * {@link AtomicLong} (neither wrapper calls {@code original}) so cross-entity memory bumps are
 * atomic with release/acquire ordering (paired with {@link FabroliaLithiumBrainMemoryBumpMixin}).
 * Targets {@code Brain} at priority 1500 (above Lithium's 1000) because targeting another mod's
 * mixin class fails classload; gated by {@code MixinCanceller} when Lithium is absent.
 */
@Mixin(value = Brain.class, priority = 1500)
public abstract class FabroliaLithiumBrainMemoryCounterMixin {

    // Seeded to 1 to match Lithium: BehaviorMixin.cachedMemoryModCount starts at -1.
    @Unique
    private final AtomicLong fabrolia$memoryModCount = new AtomicLong(1L);

    @WrapMethod(method = "lithium$onMemoryModified", remap = false)
    private void fabrolia$onMemoryModified(Operation<Void> original) {
        this.fabrolia$memoryModCount.incrementAndGet();
    }

    @WrapMethod(method = "lithium$getMemoryValueModCount", remap = false)
    private long fabrolia$getMemoryValueModCount(Operation<Long> original) {
        return this.fabrolia$memoryModCount.get();
    }
}
