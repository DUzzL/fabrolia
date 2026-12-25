package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;

import java.util.List;
import java.util.function.Predicate;

/** Optional {@code ServerLevel} duck (Lithium compat) for concurrent push-candidate queries. */
public interface FabroliaPushableEntityQuery {
    /** Same result and order as {@code getEntities}, or {@code null} to fall back to vanilla. */
    List<Entity> fabrolia$getPushableEntitiesOrNull(
            Entity pusher, AABB boundingBox, Predicate<? super Entity> selector);
}
