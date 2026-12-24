package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.parallelised.utils.PathTypeSlots;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathTypeCache;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PathTypeCache.class)
abstract class PathTypeCacheMixin {
    @Shadow @Final private long[] positions;
    @Shadow @Final private PathType[] pathTypes;
    @Shadow private static int index(long key) { throw new AssertionError(); }
    @Unique private PathTypeSlots fabrolia$slots;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$initSlots(CallbackInfo ci) {
        fabrolia$slots = new PathTypeSlots(positions, pathTypes);
    }

    /**
     * @author Fabrolia
     * @reason Separate pathfinders in one level share this cache, not their navigation lock.
     */
    @Overwrite
    public PathType getOrCompute(BlockGetter level, BlockPos pos) {
        long key = pos.asLong();
        int slot = index(key);
        long stamp = fabrolia$slots.beginRead(slot);
        PathType cached = fabrolia$slots.get(slot, key, stamp);
        // Vanilla consults the level cache before the current search's chunk view.
        if (cached != null) return cached;
        // On a miss, placeholder air is private to this search. Publishing it would
        // let an incomplete view replace a real wall for another pathfinder.
        if (level instanceof PathNavigationRegion region
                && region.getChunkForCollisions(pos.getX() >> 4, pos.getZ() >> 4) instanceof EmptyLevelChunk) {
            return WalkNodeEvaluatorInvoker.fabrolia$pathType(level, pos);
        }
        PathType type = WalkNodeEvaluatorInvoker.fabrolia$pathType(level, pos);
        fabrolia$slots.publish(slot, key, stamp, type);
        return type;
    }

    /**
     * @author Fabrolia
     * @reason Invalidate in-flight fills too, without holding a lock across the block lookup.
     */
    @Overwrite
    public void invalidate(BlockPos pos) {
        long key = pos.asLong();
        fabrolia$slots.invalidate(index(key), key);
    }
}
