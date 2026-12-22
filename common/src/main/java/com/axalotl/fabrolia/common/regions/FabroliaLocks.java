package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import net.minecraft.server.MinecraftServer;

/**
 * Tick-scoped lock helper for static-final-Object lock sites in Fabrolia15
 * entity/world mixins. These mixins were originally added to protect vanilla
 * invariants (twin-baby race in AnimalMakeLove, hive overcap in Bee,
 * pickup-duplicate in Hopper/Mob, etc.) against the original fabrolia-tick pool
 * that ran arbitrary entities concurrently. A single static monitor per mixin
 * serialized ALL instances of that mixin across the JVM — overkill, and the
 * primary reason the region scheduler shows no win at high entity counts:
 * different regions' workers all contend on the same VillagerMixin.lock /
 * MobMixin.lock / etc., reducing N-way region parallelism to 1.
 *
 * <p>This helper returns:
 * <ul>
 *   <li>The current region's lock — when called from a {@link RegionWorkerThread}
 *       that has claimed a region. The "one worker per region" invariant means
 *       this monitor is uncontended from the worker side; cross-region work
 *       takes different locks → no serialization across regions.</li>
 *   <li>The island's own lock — when its coordinator works outside a region
 *       (packets, scheduled ticks, block entities). The coordinator can park for
 *       Main inside this monitor ({@link IslandMainCall}). With a monitor that all
 *       islands share, another island would wait here and never reach the fence that
 *       Main needs to end the park.</li>
 *   <li>{@link #MAIN_FENCED} — while Main runs a body for a parked island
 *       ({@link #mainRunsForIsland}).</li>
 *   <li>The mixin's original static fallback — otherwise (server thread,
 *       Fabrolia-Tick-Pool worker, scheduler dormant). Preserves the original
 *       protection scope, so non-region-mode behavior is unchanged.</li>
 * </ul>
 *
 * <p>Race-safety reasoning for per-region scope: all vanilla invariants
 * protected by these locks are LOCAL (gossip area ≤16 blocks for villager
 * golems; breeding partners ≤8 blocks; hive bees within hive's chunk; raid
 * waves within one raid's area; etc.), so entities involved in an invariant
 * usually share a grid cell and therefore a monitor.
 *
 * <p>KNOWN GAP (until the dynamic merge-buffer regionizer lands): the fixed
 * grid can cut straight through an interaction area — two breeding partners
 * 8 blocks apart on opposite sides of a 128-block grid line take DIFFERENT
 * region monitors, reopening a narrow window for the protected race (extra
 * golem, twin baby, raid-wave double-count). Probability per tick is small
 * and the consequences are vanilla-bug-shaped rather than corrupting; Folia
 * closes this class by construction with merge-buffered regions (our A4).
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
    public static Object itemTickLaneOr(net.minecraft.server.level.ServerLevel level,
                                        net.minecraft.world.entity.Entity entity,
                                        Object fallback) {
        return entity == null ? fallback : itemTickLaneOr(level, entity.chunkPosition().pack(), fallback);
    }

    /** Static XP award resolves its lane before native selection of an orb. */
    public static Object itemTickLaneOr(net.minecraft.server.level.ServerLevel level,
                                        long packedChunk, Object fallback) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive) return fallback;
        if (mainRunsForIsland()) return MAIN_FENCED;
        IslandRegistry.PIsland island = rs.islandOwnerOfChunk(packedChunk);
        return island == null || island.retired ? fallback : island.itemTickLane;
    }
}
