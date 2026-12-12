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

    /**
     * Failed-search stamp heal, run at the head of the hopper's tick against
     * its freshly read clock: a stamp in the hopper's own FUTURE cannot have
     * been produced in its current timeline (stamps are copies of past
     * {@code tickedGameTime} values, monotone under one clock) — clamp it to
     * {@code Long.MIN_VALUE}, Lithium's own force-search value, so the next
     * tracker shortcut fails once and the stamp re-anchors.
     */
    public static long healSearchStamp(long stamp, long evaluatorNow) {
        return stamp > evaluatorNow ? Long.MIN_VALUE : stamp;
    }

    /**
     * What the OWNING venue's clock reads right now for the block entity at
     * {@code pos}, resolved by position — the sleeping-BE sibling of
     * {@link VibrationDomains#listenerStamp}. Island-owned chunk under async
     * islands → that island's current time; global lane, async off, or
     * unresolvable → the wall clock (which IS those venues' getGameTime).
     * Safe from any thread: volatile reads only, no locks, no allocation.
     */
    public static long ownerNow(ServerLevel level, BlockPos pos) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive) {
            // one clock (async islands off / scheduler down): every BE-tick
            // venue reads the wall counter — vanilla stamp.
            return IslandClock.wallTime(level);
        }
        long chunkKey = ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4);
        Region region = rs.regionizer().peekByGridKey(rs.regionizer().grid.keyFor(chunkKey));
        EpochDomain d = region != null ? region.domain : null;
        IslandRegistry.PIsland owner = d != null ? d.owner : null;
        if (owner == null || owner.retired) {
            // global lane / main-owned / mid-rebuild: getGameTime there is wall.
            return IslandClock.wallTime(level);
        }
        return VibrationDomains.domainNow(owner.logicalTick, d.unitGameTime);
    }
}
