package com.axalotl.fabrolia.common.mixin.crowd;

import net.minecraft.core.GlobalPos;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.declarative.MemoryAccessor;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(MemoryAccessor.class)
public interface CrowdPoiMemoryAccessor {
    @Accessor("brain")
    Brain<?> fabrolia$brain();

    @Accessor("memoryType")
    MemoryModuleType<GlobalPos> fabrolia$memoryType();
}
