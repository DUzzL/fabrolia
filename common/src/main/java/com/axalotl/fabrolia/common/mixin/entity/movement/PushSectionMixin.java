package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.regions.PushCandidates;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Iterator;

@Mixin(EntitySection.class)
abstract class PushSectionMixin<T extends EntityAccess> {
    // An optional optimization: an iterator redirected by another mod stays untouched.
    @ModifyExpressionValue(method = "getEntities(Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)Lnet/minecraft/util/Continuation;",
            at = @At(value = "INVOKE", ordinal = 0, target = "Lnet/minecraft/util/ClassInstanceMultiMap;iterator()Ljava/util/Iterator;"),
            require = 0, expect = 0, allow = 1)
    private Iterator<T> fabrolia$pushCandidates(Iterator<T> original, AABB box) {
        return PushCandidates.filter(original, (EntitySection<?>) (Object) this, box, false);
    }
}
