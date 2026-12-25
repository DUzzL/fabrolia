package com.axalotl.fabrolia.common.mixin.entity.behavior;

import com.axalotl.fabrolia.common.utils.BrainCompatibility;
import com.axalotl.fabrolia.common.utils.MemoryGate;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Map;

/**
 * The same {@code checkMemory} calls in the same order, from arrays instead of a map walk. When
 * another mod patches Behavior (Lithium caches this very answer), its version keeps control.
 */
@Mixin(value = Behavior.class, priority = 900)
public class BehaviorMemoryGateMixin {

    @Shadow
    @Final
    protected Map<MemoryModuleType<?>, MemoryStatus> entryCondition;

    @Unique
    private MemoryGate fabrolia$entryGate;

    @WrapMethod(method = "hasRequiredMemories")
    private boolean fabrolia$checkFlat(LivingEntity body, Operation<Boolean> original) {
        if (BrainCompatibility.nativeBehaviorEntry()) {
            MemoryGate gate = fabrolia$entryGate;
            if (gate == null) fabrolia$entryGate = gate = MemoryGate.of(entryCondition);
            if (gate != MemoryGate.UNCACHEABLE) return gate.holds(body.getBrain());
        }
        return original.call(body);
    }
}
