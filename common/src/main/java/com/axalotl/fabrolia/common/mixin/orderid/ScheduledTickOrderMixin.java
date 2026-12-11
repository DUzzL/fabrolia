package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.ScheduledOrderAccess;
import com.axalotl.fabrolia.common.regions.TickOrderKey;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(ScheduledTick.class)
abstract class ScheduledTickOrderMixin implements ScheduledOrderAccess {
    @Unique private TickOrderKey.Tag fabrolia$scheduledOrderTag;

    @Override
    public TickOrderKey.Tag fabrolia$scheduledOrderTag() {
        return fabrolia$scheduledOrderTag;
    }

    @Override
    public void fabrolia$setScheduledOrder(TickOrderKey.Tag tag) {
        fabrolia$scheduledOrderTag = tag;
    }
}
