package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.OrderIds;
import net.minecraft.world.level.BlockEventData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(BlockEventData.class)
abstract class BlockEventDataOrderMixin implements OrderIds.BlockEventAccess {
    @Unique private long fabrolia$slot;
    @Unique private int fabrolia$depth;

    @Override
    public int fabrolia$depthAt(long slot) {
        return slot == fabrolia$slot ? fabrolia$depth : 0;
    }

    @Override
    public void fabrolia$setDepth(long slot, int depth) {
        fabrolia$slot = slot;
        fabrolia$depth = depth;
    }
}
