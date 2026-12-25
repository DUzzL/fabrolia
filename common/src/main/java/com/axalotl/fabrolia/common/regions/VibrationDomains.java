package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;

/**
 * Clock-domain translation for vibration candidates: stamps each candidate in the listener's own
 * clock (island timeline or wall clock) so cross-domain emissions select on the listener's next tick
 * instead of poisoning {@code VibrationSelector} with a foreign timestamp.
 */
public final class VibrationDomains {

    public static final long NO_STAMP = Long.MIN_VALUE;

    private VibrationDomains() {}

    /** Current domain time: {@code unitGameTime} mid-unit, {@code completedLogicalTicks} between units. */
    public static long domainNow(long completedLogicalTicks, long unitGameTime) {
        return Math.max(completedLogicalTicks, unitGameTime);
    }

    /** True if {@code pendingStamp} is strictly ahead of {@code newListenerStamp} (cross-domain residue). */
    public static boolean pendingIsFutureResidue(long pendingStamp, long newListenerStamp) {
        return pendingStamp != NO_STAMP && pendingStamp > newListenerStamp;
    }

    /** Listener's current clock reading at {@code listenerPos}; lock-free, volatile reads only. */
    public static long listenerStamp(ServerLevel level, Vec3 listenerPos) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null) return IslandClock.wallTime(level);
        EpochDomain d = islandDomainAt(rs, listenerPos);
        if (d == null) return IslandClock.delayBase(IslandClock.wallTime(level));
        long now = domainNow(d.owner.logicalTick, d.unitGameTime);
        if (!(Thread.currentThread() instanceof RegionWorkerThread w)) {
            return IslandClock.delayBase(LandingGate.delayBase(now));
        }
        return w.currentDomain == d ? now - IslandClock.beforeTick() : now;
    }

    /** Live island domain owning {@code pos}, or null if wall-clocked. */
    static EpochDomain islandDomainAt(RegionizedServer rs, Vec3 pos) {
        long chunkKey = ChunkPos.pack(Mth.floor(pos.x) >> 4, Mth.floor(pos.z) >> 4);
        Region region = rs.regionizer().peekByGridKey(rs.regionizer().grid.keyFor(chunkKey));
        EpochDomain d = region != null ? region.domain : null;
        IslandRegistry.PIsland owner = d != null ? d.owner : null;
        return owner == null || owner.retired ? null : d;
    }
}
