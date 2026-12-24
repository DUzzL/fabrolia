package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.parallelised.utils.HardColliderIndex;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Avoid a skip-list range walk for each narrow movement or push query. */
@Mixin(EntitySectionStorage.class)
abstract class NarrowSectionQueryMixin<T extends EntityAccess> {
    @Shadow public abstract EntitySection<T> getSection(long key);

    @Inject(method = "forEachAccessibleNonEmptySection", cancellable = true, require = 0, allow = 1,
            at = @At(value = "INVOKE_ASSIGN", ordinal = 5, target = "Lnet/minecraft/core/SectionPos;posToSectionCoord(D)I"))
    private void fabrolia$singleKeyPerSlice(AABB box, AbortableIterationConsumer<EntitySection<T>> output,
            CallbackInfo ci, @Local(ordinal = 0) int minX, @Local(ordinal = 1) int minY,
            @Local(ordinal = 2) int minZ, @Local(ordinal = 3) int maxX,
            @Local(ordinal = 4) int maxY, @Local(ordinal = 5) int maxZ) {
        // Use the actual expanded bounds. Only one key can pass vanilla's Y/Z test per X.
        // Keep the outer X loop live: an earlier callback may change the next section.
        if (minY != maxY || minZ != maxZ || maxX - minX > 1) return;
        if (((Object) this).getClass() != EntitySectionStorage.class || !HardColliderIndex.nativeSectionWalk()) return;
        long first = SectionPos.asLong(minX, minY, minZ);
        if (SectionPos.y(first) != minY || SectionPos.z(first) != minZ) return;
        ci.cancel();
        for (int x = minX; x <= maxX; x++) {
            EntitySection<T> section = getSection(SectionPos.asLong(x, minY, minZ));
            if (section != null && !section.isEmpty() && section.getStatus().isAccessible()
                    && output.accept(section).shouldAbort()) return;
        }
    }
}
