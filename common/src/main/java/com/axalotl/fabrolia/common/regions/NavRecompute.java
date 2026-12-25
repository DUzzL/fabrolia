package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaSafeNavigation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;

/**
 * Owner-routed navigation recompute and stop.
 *
 * <p>A {@code PathNavigation} monitor is only entered from its mob's own execution context (owning
 * island worker, or Main when main-owned or holding the owner quiescent); cross-context callers
 * defer to the owner's island lane instead of blocking on a worker parked in the chunk bridge.
 */
public final class NavRecompute {

    private NavRecompute() {}

    /** Coalesce key: at most one pending recompute per nav per island. */
    private record Key(PathNavigation nav) {}

    /** Distinct coalesce key so deferred stops and recomputes do not collide. */
    private record StopKey(PathNavigation nav) {}

    public static void recomputeOwnerSafe(ServerLevel level, PathNavigation nav) {
        Mob mob = nav instanceof FabroliaSafeNavigation safe ? safe.fabrolia$navMob() : null;
        if (mob == null) {
            nav.recomputePath();
            return;
        }
        if (mob.isRemoved()) {
            return;
        }
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive) {
            nav.recomputePath();
            return;
        }
        IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(mob.chunkPosition().pack());
        dispatch(rs, owner, new Key(nav), nav::recomputePath,
                () -> recomputeOwnerSafe(level, nav));
    }

    /**
     * Routes {@code PathNavigation.stop()} to the owning context. Returns {@code true} when
     * deferred (caller cancels vanilla body) or {@code false} to run inline.
     */
    public static boolean stopCrossContextDeferred(ServerLevel level, Mob mob, PathNavigation nav) {
        if (mob == null || mob.isRemoved()) {
            return false;
        }
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive) {
            return false;
        }
        IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(mob.chunkPosition().pack());
        return stopDeferred(rs, owner, nav, () -> {
            if (!mob.isRemoved()) {
                nav.stop();
            }
        });
    }

    static boolean stopDeferred(RegionizedServer rs, IslandRegistry.PIsland owner,
                                PathNavigation nav, Runnable deferredStop) {
        boolean[] ranInline = new boolean[1];
        dispatch(rs, owner, new StopKey(nav), () -> ranInline[0] = true, deferredStop);
        return !ranInline[0];
    }

    /** Runs {@code inlineRecompute} in the owning context; otherwise defers without blocking. */
    static void dispatch(RegionizedServer rs, IslandRegistry.PIsland owner,
                         Object coalesceKey, Runnable inlineRecompute, Runnable redispatch) {
        if (owner == null) {
            var srv = RegionScheduler.getServer();
            if (srv == null || srv.isSameThread()) {
                RegionScheduler.runSuccessBodyIfHealthy(inlineRecompute);
            } else {
                // Always queue a TickTask: execute() runs inline on a stopped server and would recurse.
                RegionScheduler.runSuccessBodyIfHealthy(
                        () -> srv.schedule(new net.minecraft.server.TickTask(srv.getTickCount(),
                                () -> runFailStopMainTask(redispatch))));
            }
            return;
        }
        if (currentThreadOwns(rs, owner)) {
            RegionScheduler.runSuccessBodyIfHealthy(inlineRecompute);
            return;
        }
        CommandShards.enqueueIslandTask(owner, coalesceKey, redispatch);
    }

    private static void runFailStopMainTask(Runnable body) {
        try {
            RegionScheduler.runSuccessBodyIfHealthy(body);
        } catch (Throwable failure) {
            IslandCommands.publishAndPropagate(failure);
        }
    }

    static boolean currentThreadOwns(RegionizedServer rs, IslandRegistry.PIsland owner) {
        if (Thread.currentThread() instanceof RegionWorkerThread w) {
            Region r = w.currentRegion;
            EpochDomain d = r != null ? r.domain : w.currentDomain;
            return d != null && d.owner == owner;
        }
        var srv = RegionScheduler.getServer();
        if (srv != null && srv.isSameThread()) {
            return rs.currentThreadHoldsAllClaims() || IslandCommands.mainHolds(owner);
        }
        return false;
    }
}
