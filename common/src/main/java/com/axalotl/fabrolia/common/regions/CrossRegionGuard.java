package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

/**
 * Cross-region effect containment closing the distance-2 gap left by {@link ColorGate}.
 *
 * <p>The color gate keeps a region's 8 immediate neighbours quiescent, so inline reads up to
 * distance 1 are safe, but writing into a neighbour region could cascade into a concurrently
 * ticking same-colour region at distance 2. Workers therefore defer block writes outside their
 * spatial authority (the claimed region, or the island core/halo authenticated by
 * {@link IslandEntityPhaseScope} during an exclusive serial entity pass). Island deferrals replay
 * on the owning coordinator (or fenced Main at rebuild); global deferrals replay on Main after the
 * barrier. Unclaimed island slices (scheduled/BE ticks) are already island-isolated and run inline.
 */
public final class CrossRegionGuard {

    /**
     * Set when the last {@code setBlock} on this thread was deferred (optimistic {@code true}),
     * letting callers with failure fallbacks (e.g. falling-block landings) verify the replay.
     */
    public static final ThreadLocal<Boolean> LAST_SETBLOCK_DEFERRED =
            ThreadLocal.withInitial(() -> false);

    private CrossRegionGuard() {}

    /**
     * Allocation-free check: returns the target level's {@link RegionizedServer} when the current
     * region worker is about to mutate outside its spatial authority, or {@code null} to run inline.
     * Reads only {@code pos.getX()/getZ()} so reused {@code MutableBlockPos} instances are safe.
     */
    public static RegionizedServer crossRegionTargetOrNull(Level level, BlockPos pos) {
        if (FabroliaConfig.disabled
                || !FabroliaConfig.fabroliaRedstoneCrossRegionGuard
                || !FabroliaConfig.enableRegionThreading
                || !RegionScheduler.isActive()) {
            return null;
        }
        if (!(Thread.currentThread() instanceof RegionWorkerThread w)) {
            return null;
        }
        IslandEntityPhaseScope exclusive = w.exclusiveEntityPhase;
        if (exclusive != null) {
            if (exclusive.ownsTarget(level, pos)) {
                return null;
            }
            // Do not let an exclusive phase's null currentRegion open writes to another island.
            return level instanceof ServerLevel sl ? RegionScheduler.forLevel(sl) : null;
        }
        Region claimed = w.currentRegion;
        if (claimed == null) {
            return null;
        }
        RegionGrid grid = RegionScheduler.grid();
        if (grid == null) {
            return null;
        }
        long targetKey = grid.keyFor(pos.getX() >> 4, pos.getZ() >> 4);
        // Grid keys do not encode the level, so verify both key and level.
        if (targetKey == claimed.gridKey && level == claimed.level) {
            return null;
        }
        if (!(level instanceof ServerLevel sl)) {
            return null;
        }
        return RegionScheduler.forLevel(sl);
    }
}
