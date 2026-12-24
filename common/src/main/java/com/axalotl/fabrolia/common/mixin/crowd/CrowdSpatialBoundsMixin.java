package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.common.regions.crowd.CrowdSpatial;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(Entity.class)
abstract class CrowdSpatialBoundsMixin implements CrowdSpatial.Member {
    @Unique private volatile CrowdSpatial.Footprint fabrolia$crowdFootprint;

    @Override
    public CrowdSpatial.Footprint fabrolia$crowdFootprint() {
        return fabrolia$crowdFootprint;
    }

    @Override
    public void fabrolia$crowdFootprint(CrowdSpatial.Footprint footprint) {
        fabrolia$crowdFootprint = footprint;
    }
}
