package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.DetectorSky;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LightEngine.class)
interface SkyEngineAccessor extends DetectorSky.Engine {
    @Override
    @Accessor("storage")
    LayerLightSectionStorage<?> fabrolia$skyStorage();
}
