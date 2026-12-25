package com.axalotl.fabrolia.common.mixin.advancement;

import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementCacheContext;
import com.axalotl.fabrolia.common.parallelised.advancement.NbtPredicateFastPath;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.advancements.predicates.entity.EntityNbtPredicate;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

/**
 * {@code EntityNbtPredicate} calls {@code NbtPredicate.getEntityTagToCompare} directly
 * rather than {@code NbtPredicate.matches(Entity)}, so this applies
 * {@link NbtPredicateFastPath} and fire-time checks here as well.
 */
@Mixin(EntityNbtPredicate.class)
public abstract class EntityNbtPredicateMixin {

    @WrapMethod(method = "matches")
    private boolean fabrolia$tryFastMatch(Entity entity, ServerLevel level, @Nullable Vec3 position,
                                          Operation<Boolean> original) {
        CompoundTag expected = ((EntityNbtPredicate) (Object) this).nbt().tag();
        if (NbtPredicateFastPath.isHandled(expected)) {
            Boolean fast = NbtPredicateFastPath.tryMatch(entity, expected);
            if (fast != null) return fast;
        }
        AdvancementCacheContext.checkFireTimeCompare(entity, expected);
        return original.call(entity, level, position);
    }
}
