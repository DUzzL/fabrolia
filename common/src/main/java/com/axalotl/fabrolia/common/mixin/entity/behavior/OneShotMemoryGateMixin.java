package com.axalotl.fabrolia.common.mixin.entity.behavior;

import com.axalotl.fabrolia.common.utils.MemoryGate;
import net.minecraft.world.entity.ai.behavior.OneShot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * The memory gate of a one-shot made by {@code BehaviorBuilder.create}. The brain's and the gates'
 * start loops ask it before calling {@code tryStart}, so a rejected one-shot costs no walk of its
 * builder.
 */
@Mixin(OneShot.class)
public class OneShotMemoryGateMixin implements MemoryGate.Gated {

    @Unique
    private MemoryGate fabrolia$memoryGate;

    @Override
    public MemoryGate fabrolia$memoryGate() {
        return fabrolia$memoryGate;
    }

    @Override
    public void fabrolia$memoryGate(MemoryGate gate) {
        fabrolia$memoryGate = gate;
    }
}
