package com.axalotl.fabrolia.common.mixin.entity.movement;

import net.minecraft.world.level.pathfinder.PathTypeCache;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/** A context without the level's cache classifies the blocks themselves. */
@Mixin(PathfindingContext.class)
public interface PathfindingContextAccessor {
    @Mutable
    @Accessor("cache")
    void fabrolia$cache(@Nullable PathTypeCache cache);
}
