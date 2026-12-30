package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

/**
 * Tick-scoped lock helper for mixin static-monitor sites.
 *
 * <p>{@link #tickLockOr} returns:
 * <ul>
 *   <li>the current region's lock when a {@link RegionWorkerThread} holds a region;</li>
 *   <li>the island's own lock when its coordinator works outside a region (so parking for Main
 *       via {@link IslandMainCall} cannot block another island from reaching the fence);</li>
 *   <li>{@link #MAIN_FENCED} while Main runs a routed body for a parked island;</li>
 *   <li>the mixin's static {@code fallback} otherwise.</li>
 * </ul>
 * Known gap: per-region monitors assume a local invariant; partners across a grid line take different monitors.
 */
public final class FabroliaLocks {
    /**
     * What Main locks in place of a monitor that belongs to an entity or an island while it runs a
     * body for a parked island ({@link #mainRunsForIsland}). Nobody ever waits for this object.
     */
    private static final Object MAIN_FENCED = new Object();

    private FabroliaLocks() {}

    public static Object tickLockOr(Object fallback) {
        Thread t = Thread.currentThread();
        if (t instanceof RegionWorkerThread w) {
            if (CrowdRandom.ENABLED && w.mobTurn != null) return w.mobTurn;
            Region r = w.currentRegion;
            if (r != null) return r.lock;
            EpochDomain domain = w.currentDomain;
            IslandRegistry.PIsland island = domain == null ? null : domain.owner;
            return island == null ? fallback : island.tickLock;
        }
        return mainRunsForIsland() ? MAIN_FENCED : fallback;
    }

    /**
     * The monitor for a change of one entity: {@code own}, except on Main while it runs a body for a
     * parked island. The parked thread may stand inside that very monitor. A mod's death listener,
     * for example, runs inside {@code LivingEntity.die} and its command can reach the dying entity
     * again; in vanilla both are the same thread and the monitor is reentrant.
     */
    public static Object entityLock(Object own) {
        // A stopped stack must not keep a monitor that another turn or Main can acquire.
        if (CrowdRandom.ENABLED && Thread.currentThread() instanceof RegionWorkerThread worker && worker.mobTurn != null) return worker.mobTurn;
        return mainRunsForIsland() ? MAIN_FENCED : own;
    }

    /**
     * True on Main while it runs a body for an island whose tick stands parked at that call
     * ({@link IslandCommands#inRoutedBatch}). Main then holds every island and continues the tick of
     * the parked thread, so it needs none of that thread's monitors and must not wait for them.
     */
    public static boolean mainRunsForIsland() {
        if (!IslandCommands.inRoutedBatch() || Thread.currentThread() instanceof RegionWorkerThread) return false;
        MinecraftServer server = ParallelProcessor.getServer();
        return server == null || RegionalPlayerEntityTicksV2.isPhysicalServerThread(server);
    }

    /**
     * Outer serial lane for consumable ticks and native merges. Acquire before
     * either endpoint's stable guard. Gap/synchronous work shares the fallback;
     * autonomous islands have independent lanes separated beyond merge reach.
     */
    public static Object itemTickLaneOr(ServerLevel level, Entity entity, Object fallback) {
        return entity == null ? fallback : itemTickLaneOr(level, entity.chunkPosition().pack(), fallback);
    }

    /** Static XP award resolves its lane before native selection of an orb. */
    public static Object itemTickLaneOr(ServerLevel level, long packedChunk, Object fallback) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive) return fallback;
        if (mainRunsForIsland()) return MAIN_FENCED;
        IslandRegistry.PIsland island = rs.islandOwnerOfChunk(packedChunk);
        return island == null || island.retired ? fallback : island.itemTickLane;
    }
}
