package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Code of other mods on Main moves an entity, see {@link ForeignMainWork}. */
@Mixin(Entity.class)
public abstract class EntityMixin {

    @ModifyVariable(method = "setPosRaw(DDD)V", at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private double fabrolia$modMovesEntity(double x) {
        if (ForeignMainWork.open()) ForeignMainWork.changes((Entity) (Object) this);
        return x;
    }
}
