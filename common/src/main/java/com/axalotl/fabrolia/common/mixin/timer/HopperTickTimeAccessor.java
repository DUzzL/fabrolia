package com.axalotl.fabrolia.common.mixin.timer;

import net.minecraft.world.level.block.entity.HopperBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Timer clock fix: whether a hopper ticked before the one that fills it ({@code TimerClocks}). */
@Mixin(HopperBlockEntity.class)
public interface HopperTickTimeAccessor {
    @Accessor("tickedGameTime")
    void fabrolia$setTickedGameTime(long value);
}
