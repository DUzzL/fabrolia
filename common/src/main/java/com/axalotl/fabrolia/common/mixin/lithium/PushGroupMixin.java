package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.common.regions.PushCandidates;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.caffeinemc.mods.lithium.common.entity.EntityClassGroup;
import net.caffeinemc.mods.lithium.common.entity.pushable.PushableEntityClassGroup;
import net.caffeinemc.mods.lithium.common.world.WorldHelper;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.function.Predicate;

@Mixin(value = WorldHelper.class, remap = false)
abstract class PushGroupMixin {
    @ModifyExpressionValue(method = "lambda$getEntitiesOfEntityGroupWithoutDragonPieces$0",
            at = @At(value = "INVOKE", ordinal = 0, target = "Ljava/util/Collection;iterator()Ljava/util/Iterator;"),
            require = 0, expect = 0, allow = 1)
    private static Iterator<Entity> fabrolia$pushGroup(Iterator<Entity> original, EntityClassGroup group, AABB box,
            Entity excluded, Predicate<? super Entity> selector, ArrayList<Entity> result, EntitySection<Entity> section) {
        if (group != PushableEntityClassGroup.MAYBE_PUSHABLE) return original;
        PushCandidates.reserve(result, box, selector);
        return PushCandidates.filter(original, section, box, true);
    }
}
