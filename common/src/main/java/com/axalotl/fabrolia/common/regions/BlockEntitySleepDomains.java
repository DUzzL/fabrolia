package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

/**
 * Block-entity owner time and the clock-domain fix for Lithium's hopper search cache.
 * A failed-search stamp from a later clock can hide the movement that brought an
 * item into range; once the item rests, it may never send another notification.
 * Lithium 0.27 sleeps via a wrapper flag, so no wake deadline needs translation.
 */
public final class BlockEntitySleepDomains {

    private BlockEntitySleepDomains() {}

    /** Clamps a future failed-search stamp to Lithium's force-search sentinel ({@code Long.MIN_VALUE}). */
    // Stamps copy past times of one clock, so a stamp ahead of it came from another one; the search re-anchors.
    public static long healSearchStamp(long stamp, long evaluatorNow) {
        return stamp > evaluatorNow ? Long.MIN_VALUE : stamp;
    }

    /**
     * Owning venue's clock at {@code pos} (island clock under async islands, wall clock otherwise).
     * Lock-free and allocation-free; safe from any thread.
     */
    public static long ownerNow(ServerLevel level, BlockPos pos) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive) {
            return IslandClock.wallTime(level);
        }
        long chunkKey = ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4);
        Region region = rs.regionizer().peekByGridKey(rs.regionizer().grid.keyFor(chunkKey));
        EpochDomain d = region != null ? region.domain : null;
        IslandRegistry.PIsland owner = d != null ? d.owner : null;
        if (owner == null || owner.retired) {
            return IslandClock.wallTime(level);
        }
        return VibrationDomains.domainNow(owner.logicalTick, d.unitGameTime);
    }
}
