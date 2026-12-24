package com.axalotl.fabrolia.common.mixin.crowd;

import net.minecraft.world.entity.EntityType;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;

/** Inspect both classes in the final transform, even when order IDs are disabled. */
@Mixin({AABB.class, EntityType.class})
abstract class CrowdSpatialInspectionMixin {}
