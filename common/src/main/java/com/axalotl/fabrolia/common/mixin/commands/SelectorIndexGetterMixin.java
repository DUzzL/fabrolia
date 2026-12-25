package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.utils.SelectorIndex;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Answers a {@link SelectorIndex.Query} from the lookup's index. The lookup itself is handed the
 * plain type test, and its own loop stays as the crowd transform expects it.
 */
@Mixin(LevelEntityGetterAdapter.class)
public abstract class SelectorIndexGetterMixin {

    @WrapOperation(method = "get(Lnet/minecraft/world/level/entity/EntityTypeTest;"
            + "Lnet/minecraft/util/AbortableIterationConsumer;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/entity/EntityLookup;getEntities("
                    + "Lnet/minecraft/world/level/entity/EntityTypeTest;"
                    + "Lnet/minecraft/util/AbortableIterationConsumer;)V"))
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void fabrolia$visitCandidates(EntityLookup lookup, EntityTypeTest test,
                                          AbortableIterationConsumer consumer, Operation<Void> original) {
        if (!(test instanceof SelectorIndex.Query<?> query)) {
            original.call(lookup, test, consumer);
            return;
        }
        Entity[] candidates = ((SelectorIndex.Indexed) lookup).fabrolia$selectorIndex()
                .candidates(query, lookup::getEntity);
        if (candidates == null) {
            original.call(lookup, query.test(), consumer);
            return;
        }
        for (Entity entity : candidates) {
            Entity cast = query.test().tryCast(entity);
            if (cast != null && consumer.accept(cast).shouldAbort()) return;
        }
    }
}
