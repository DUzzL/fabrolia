package com.axalotl.fabrolia.common.mixin.lithium;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.caffeinemc.mods.lithium.common.ai.brain.memories.MemoryModificationCounter;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Pair to {@link FabroliaLithiumBrainMemoryCounterMixin}. Lithium's {@code ai.task.memory_changes}
 * bumps the brain's memory counter before mutating the slot, so a concurrent cross-entity write
 * can let a reader cache a stale {@code hasRequiredMemories} result under the post-bump count
 * permanently. Wraps vanilla's memory mutators at priority 1600 (after Lithium's 1000) to emit a
 * trailing bump only when presence ({@code null <-> non-null}) changed; {@code registerMemory},
 * {@code clearMemories}, and {@code forgetOutdatedMemories} already bump post-mutation.
 * Gated by {@code MixinCanceller} when Lithium is absent.
 */
@Mixin(value = Brain.class, priority = 1600)
public abstract class FabroliaLithiumBrainMemoryBumpMixin {

    @Shadow
    public abstract boolean hasMemoryValue(MemoryModuleType<?> type);

    @Unique
    private void fabrolia$bumpIfPresenceChanged(boolean hadValue, MemoryModuleType<?> type) {
        if (hadValue != this.hasMemoryValue(type)) {
            ((MemoryModificationCounter) this).lithium$onMemoryModified();
        }
    }

    @WrapMethod(method = "setMemoryInternal(Lnet/minecraft/world/entity/ai/memory/MemoryModuleType;Ljava/lang/Object;J)V")
    private void fabrolia$bumpAfterSetWithExpiry(MemoryModuleType<?> type, Object value, long timeToLive,
                                                 Operation<Void> original) {
        boolean hadValue = this.hasMemoryValue(type);
        original.call(type, value, timeToLive);
        this.fabrolia$bumpIfPresenceChanged(hadValue, type);
    }

    @WrapMethod(method = "setMemoryInternal(Lnet/minecraft/world/entity/ai/memory/MemoryModuleType;Ljava/lang/Object;)V")
    private void fabrolia$bumpAfterSet(MemoryModuleType<?> type, Object value, Operation<Void> original) {
        boolean hadValue = this.hasMemoryValue(type);
        original.call(type, value);
        this.fabrolia$bumpIfPresenceChanged(hadValue, type);
    }

    @WrapMethod(method = "eraseMemory")
    private void fabrolia$bumpAfterErase(MemoryModuleType<?> type, Operation<Void> original) {
        boolean hadValue = this.hasMemoryValue(type);
        original.call(type);
        this.fabrolia$bumpIfPresenceChanged(hadValue, type);
    }
}
