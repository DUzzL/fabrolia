package com.axalotl.fabrolia.common.mixin.timer;

import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Timer clock fix: the tick in which a piston last moved its block ({@code TimerClocks}). */
@Mixin(PistonMovingBlockEntity.class)
public interface PistonLastTickedAccessor {
    @Accessor("lastTicked")
    void fabrolia$setLastTicked(long value);
}
