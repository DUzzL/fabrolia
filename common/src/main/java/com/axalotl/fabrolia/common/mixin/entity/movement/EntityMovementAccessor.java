package com.axalotl.fabrolia.common.mixin.entity.movement;

import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** {@code Entity.Movement} is not accessible from here. */
@Mixin(targets = "net.minecraft.world.entity.Entity$Movement")
public interface EntityMovementAccessor {
    @Accessor("from") Vec3 fabrolia$from();
    @Accessor("to") Vec3 fabrolia$to();
}
