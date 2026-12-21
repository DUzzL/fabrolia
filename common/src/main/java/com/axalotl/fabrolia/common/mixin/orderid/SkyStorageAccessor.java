package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.DetectorSky;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LayerLightSectionStorage.class)
interface SkyStorageAccessor extends DetectorSky.Storage {
    @Override
    @Accessor("visibleSectionData")
    DataLayerStorageMap<?> fabrolia$publishedSky();
}
