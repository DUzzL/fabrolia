package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.DetectorEpochHolder;
import net.minecraft.world.level.block.entity.DaylightDetectorBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Per-detector wall-epoch memo for DaylightDetectorBlockMixin's gate. */
@Mixin(DaylightDetectorBlockEntity.class)
public abstract class DaylightDetectorBlockEntityMixin implements DetectorEpochHolder {
    @Unique
    private long fabrolia$lastEpoch = Long.MIN_VALUE;
    @Override public long fabrolia$lastDetectorEpoch() { return fabrolia$lastEpoch; }
    @Override public void fabrolia$setDetectorEpoch(long e) { fabrolia$lastEpoch = e; }
}
