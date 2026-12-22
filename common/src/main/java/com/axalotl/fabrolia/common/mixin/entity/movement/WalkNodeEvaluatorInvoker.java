package com.axalotl.fabrolia.common.mixin.entity.movement;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(WalkNodeEvaluator.class)
public interface WalkNodeEvaluatorInvoker {
    @Invoker("getCachedPathType") PathType fabrolia$cachedType(int x, int y, int z);
    @Invoker("getFloorLevel") double fabrolia$floor(BlockPos pos);
    @Accessor("pathTypesByPosCacheByMob") Long2ObjectMap<PathType> fabrolia$cachedTypes();

    @Invoker("getPathTypeFromState")
    static PathType fabrolia$pathType(BlockGetter level, BlockPos pos) {
        throw new AssertionError("mixin invoker not applied");
    }
}
