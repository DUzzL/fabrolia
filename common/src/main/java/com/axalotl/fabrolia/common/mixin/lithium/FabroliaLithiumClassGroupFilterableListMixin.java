package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.common.parallelised.utils.LithiumGroupSnapshotCache;
import com.axalotl.fabrolia.common.regions.crowd.CrowdSectionMoves;
import net.caffeinemc.mods.lithium.common.entity.EntityClassGroup;
import net.caffeinemc.mods.lithium.common.world.chunk.ClassGroupFilterableList;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.AbstractCollection;
import java.util.Collection;
import java.util.List;

@Mixin(value = ClassInstanceMultiMap.class, priority = 1500)
public abstract class FabroliaLithiumClassGroupFilterableListMixin<T> extends AbstractCollection<T>
        implements ClassGroupFilterableList<T>, CrowdSectionMoves.Buckets {

    @Shadow
    @Final
    private Class<T> baseClass;

    @Final
    @Shadow
    private List<T> allInstances;

    // ClassInstanceMultiMapMixin holds this receiver's monitor through the RETURN hooks.
    @Unique
    private final LithiumGroupSnapshotCache<T> fabrolia$groups = new LithiumGroupSnapshotCache<>();

    @Unique
    private boolean fabrolia$applicable() {
        return Entity.class.isAssignableFrom(this.baseClass);
    }

    @Override
    public Collection<T> lithium$getAllOfGroupType(EntityClassGroup group) {
        if (!fabrolia$applicable()) return java.util.Collections.emptyList();
        return this.fabrolia$groups.getOrCreate(group, this, this.allInstances);
    }

    @Override
    public void fabrolia$reordered() {
        this.fabrolia$groups.afterReorder(this.allInstances);
    }

    @Inject(method = "add", at = @At("RETURN"))
    private void fabrolia$onAdd(T entity, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && fabrolia$applicable()) {
            this.fabrolia$groups.afterAdd(entity);
        }
    }

    @Inject(method = "remove", at = @At("RETURN"))
    private void fabrolia$onRemove(Object entity, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && fabrolia$applicable()) {
            this.fabrolia$groups.afterRemove(entity);
        }
    }
}
