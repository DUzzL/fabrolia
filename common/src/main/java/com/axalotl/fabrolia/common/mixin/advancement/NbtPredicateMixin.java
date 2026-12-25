package com.axalotl.fabrolia.common.mixin.advancement;

import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementCacheContext;
import com.axalotl.fabrolia.common.parallelised.advancement.NbtPredicateFastPath;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.advancements.predicates.NbtPredicate;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Direct-accessor fast path ({@link NbtPredicateFastPath}) skipping {@code saveWithoutId}
 * for supported keys (also mirrored in {@link EntityNbtPredicateMixin}), plus per-evaluation
 * player NBT reuse ({@link AdvancementCacheContext}) on {@code getEntityTagToCompare}.
 */
@Mixin(NbtPredicate.class)
public abstract class NbtPredicateMixin {

    @WrapMethod(method = "matches(Lnet/minecraft/world/entity/Entity;)Z")
    private boolean fabrolia$tryFastMatch(Entity entity, Operation<Boolean> original) {
        CompoundTag expected = ((NbtPredicate) (Object) this).tag();
        if (NbtPredicateFastPath.isHandled(expected)) {
            Boolean fast = NbtPredicateFastPath.tryMatch(entity, expected);
            if (fast != null) return fast;
        }
        AdvancementCacheContext.checkFireTimeCompare(entity, expected);
        return original.call(entity);
    }

    @WrapMethod(method = "getEntityTagToCompare")
    private static CompoundTag fabrolia$guardedTagFetch(Entity entity, Operation<CompoundTag> original) {
        if (entity instanceof ServerPlayer player) {
            CompoundTag computed = AdvancementCacheContext.getOrComputePlayerNbt(
                    player, () -> original.call(entity));
            if (computed != null) return computed;
        }
        return original.call(entity);
    }
}
