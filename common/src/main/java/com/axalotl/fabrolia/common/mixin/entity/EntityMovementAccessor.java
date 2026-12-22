package com.axalotl.fabrolia.common.mixin.entity;

import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Entity's protected record of one movement part. */
@Mixin(targets = "net.minecraft.world.entity.Entity$Movement")
public interface EntityMovementAccessor {
    @Accessor("from")
    Vec3 fabrolia$from();

    @Accessor("to")
    Vec3 fabrolia$to();
}
