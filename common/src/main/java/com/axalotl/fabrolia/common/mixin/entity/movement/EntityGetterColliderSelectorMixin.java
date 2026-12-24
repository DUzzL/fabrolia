package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.parallelised.utils.HardColliderIndex;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.EntityGetter;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.util.function.Predicate;

/**
 * Tags the selector vanilla builds for a collision query, so that
 * {@link LevelColliderWalkMixin} can recognise the query. The
 * {@code getEntities} call stays as it is: Lithium redirects it.
 */
@Mixin(EntityGetter.class)
public interface EntityGetterColliderSelectorMixin {

    @ModifyVariable(method = "getEntityCollisions", at = @At("STORE"), require = 0, allow = 1)
    private Predicate<Entity> fabrolia$tagColliderSelector(Predicate<Entity> canCollide,
                                                           Entity source, AABB testArea) {
        return HardColliderIndex.selector((EntityGetter) this, source, canCollide);
    }
}
