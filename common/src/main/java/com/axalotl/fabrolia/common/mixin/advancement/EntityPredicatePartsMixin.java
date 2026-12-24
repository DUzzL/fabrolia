package com.axalotl.fabrolia.common.mixin.advancement;

import net.minecraft.advancements.predicates.entity.EntityPredicate;
import net.minecraft.advancements.predicates.entity.EntitySubPredicate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EntityPredicate.class)
public interface EntityPredicatePartsMixin {
    /** The actual evaluator, not the input map (which is combined at construction). */
    @Accessor("combinedPart")
    EntitySubPredicate fabrolia$combinedPart();
}
