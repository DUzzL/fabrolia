package com.axalotl.fabrolia.common.mixin.entity;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The gliding entity that a rocket pushes and follows. */
@Mixin(FireworkRocketEntity.class)
public interface FireworkRocketAttachmentAccessor {

    @Accessor("attachedToEntity")
    @Nullable LivingEntity fabrolia$attachedToEntity();
}
