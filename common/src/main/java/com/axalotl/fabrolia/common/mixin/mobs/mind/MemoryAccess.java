package com.axalotl.fabrolia.common.mixin.mobs.mind;

import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.declarative.MemoryAccessor;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(MemoryAccessor.class)
public interface MemoryAccess {
    @Accessor("brain") Brain<?> fabrolia$brain();
    @Accessor("memoryType") MemoryModuleType<?> fabrolia$type();
}
