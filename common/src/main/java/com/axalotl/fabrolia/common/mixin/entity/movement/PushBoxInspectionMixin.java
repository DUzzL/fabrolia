package com.axalotl.fabrolia.common.mixin.entity.movement;

import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;

/** Enroll AABB in the final PushReadGuards inspection even when no other mod
 * targets it. Without that positive receipt the native cursor is mandatory. */
@Mixin(AABB.class)
abstract class PushBoxInspectionMixin {}
