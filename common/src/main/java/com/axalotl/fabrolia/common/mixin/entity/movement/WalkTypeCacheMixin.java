package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.parallelised.utils.WalkTypeCache;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.spongepowered.asm.mixin.Mixin;

/** A search's node types come from {@link WalkTypeCache}; its own per-search map stays in front. */
@Mixin(WalkNodeEvaluator.class)
public abstract class WalkTypeCacheMixin {
    @WrapMethod(method = "getPathType(Lnet/minecraft/world/level/pathfinder/PathfindingContext;III)"
            + "Lnet/minecraft/world/level/pathfinder/PathType;")
    private PathType fabrolia$sharedType(PathfindingContext context, int x, int y, int z,
                                         Operation<PathType> original) {
        NodeEvaluatorAccessor search = (NodeEvaluatorAccessor) this;
        Mob mob = search.fabrolia$mob();
        // Callers outside a search bring their own context.
        if (mob != null && context == search.fabrolia$context()) {
            PathType shared = WalkTypeCache.lookup(context, mob, x, y, z);
            if (shared != null) return shared;
        }
        return original.call(context, x, y, z);
    }
}
