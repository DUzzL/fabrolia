package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.parallelised.utils.HardColliderIndex;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Every moving entity asks {@code getEntityCollisions} which boats, shulkers or
 * ghasts are in its way, and vanilla tests every entity of the surrounding
 * sections for it. In a crowd without such a collider that walk finds nothing;
 * {@link HardColliderIndex} proves it and only the walk is left out. The part
 * entities after it (dragon, NeoForge multiparts) are still scanned.
 */
@Mixin(Level.class)
public abstract class LevelColliderWalkMixin {

    @WrapWithCondition(
            method = "getEntities(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;"
                    + "Ljava/util/function/Predicate;)Ljava/util/List;",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/entity/LevelEntityGetter;get("
                            + "Lnet/minecraft/world/phys/AABB;Ljava/util/function/Consumer;)V"),
            require = 1,
            allow = 1)
    private boolean fabrolia$walkOnlyIfCollidersNear(
            LevelEntityGetter<Entity> storage, AABB area, Consumer<Entity> output,
            @Local(argsOnly = true) Predicate<? super Entity> selector) {
        return HardColliderIndex.mustWalk((Level) (Object) this, storage, area, selector);
    }
}
