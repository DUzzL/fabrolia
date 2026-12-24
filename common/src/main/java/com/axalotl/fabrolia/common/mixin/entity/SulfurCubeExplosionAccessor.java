package com.axalotl.fabrolia.common.mixin.entity;

import net.minecraft.world.entity.SulfurCubeArchetype;
import net.minecraft.world.entity.monster.cubemob.SulfurCube;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Optional;

@Mixin(SulfurCube.class)
public interface SulfurCubeExplosionAccessor {
    @Accessor("explosionData")
    Optional<SulfurCubeArchetype.ExplosionData> fabrolia$explosionData();
}
