package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.OrderIds;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(value = IslandRegistry.PIsland.class, remap = false)
abstract class IslandOrderMixin implements OrderIds.IslandAccess {
    @Unique private final OrderIds.IslandState fabrolia$islandOrder = new OrderIds.IslandState();

    @Override
    public OrderIds.IslandState fabrolia$islandOrder() {
        return fabrolia$islandOrder;
    }
}
