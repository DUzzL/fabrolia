package com.axalotl.fabrolia.common.mixin.crowd;

import org.spongepowered.asm.mixin.Mixin;

/** Puts vanilla's EntityTypeTest.forClass result through the final transform inspection. */
@Mixin(targets = "net.minecraft.world.level.entity.EntityTypeTest$1")
abstract class CrowdSpatialClassTestMixin {}
