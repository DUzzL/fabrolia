package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Unit-driven island raid ticking: each island ticks its assigned raids once per unit at vanilla's
 * slot (after scheduled ticks, before block events) so raid cadence stays 1:1 with scheduled ticks.
 * Stopped raids are removed; raids whose center migrated are handed off to their new owner.
 */
public final class RaidIslandDispatch {

    private RaidIslandDispatch() {}

    public static void assign(IslandRegistry.PIsland owner, Raid raid) {
        owner.assignedRaids.add(raid);
    }

    public static void assignCreated(ServerLevel level, Raid raid) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive) return;
        RaidOwnerAccess.View view = ((RaidOwnerAccess) raid).fabrolia$raidView();
        IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(ChunkPos.pack(view.center()));
        if (owner != null && !owner.retired) assign(owner, raid);
        // Add no raid tickets: vanilla's player/portal/forceload tickets decide what is loaded and spawns.
    }

    /** Hands island-owned raids to their island; returns true if Main must tick it under fence. */
    public static boolean dispatch(ServerLevel level, Raid raid) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        RaidOwnerAccess.View view = ((RaidOwnerAccess) raid).fabrolia$raidView();
        if (rs != null && rs.asyncActive) {
            IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(ChunkPos.pack(view.center()));
            if (owner != null && !owner.retired) {
                assign(owner, raid);
                return false;
            }
        }
        return !isInertWhileCenterUnloaded(level, raid);
    }

    /** Ticks all unowned raids of this level tick under a single Main fence, in map order. */
    public static void tickOnMainFenced(ServerLevel level, Set<Raid> raids) {
        RaidOwnership.runMainFenced(() -> {
            var iterator = ((RaidRegistryAccess) level.getRaids()).fabrolia$raidIterator();
            while (iterator.hasNext()) {
                Raid raid = iterator.next();
                if (!raids.contains(raid)) continue;
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    if (!tickOwned(level, raid)) {
                        iterator.remove();
                        level.getRaids().setDirty();
                    }
                });
            }
        });
    }

    /** True when vanilla's raid tick is a no-op (ongoing inactive raid whose center is unloaded). */
    static boolean isInertWhileCenterUnloaded(ServerLevel level, Raid raid) {
        return level.getGameRules().get(GameRules.RAIDS)
                && level.getDifficulty() != Difficulty.PEACEFUL
                && !raid.isStopped() && !raid.isOver()
                && !raid.isActive()
                && !level.hasChunkAt(raid.getCenter());
    }

    static void reassignAfterTopology(RegionizedServer runtime,
                                      List<IslandRegistry.PIsland> oldOwners) {
        HashSet<Raid> raids = null;
        for (IslandRegistry.PIsland owner : oldOwners) {
            if (owner.assignedRaids.isEmpty()) continue;
            if (raids == null) raids = new HashSet<>();
            raids.addAll(owner.assignedRaids);
            owner.assignedRaids.clear();
        }
        if (raids == null || !runtime.asyncActive) return;
        for (Raid raid : raids) {
            RaidOwnerAccess.View view = ((RaidOwnerAccess) raid).fabrolia$raidView();
            IslandRegistry.PIsland owner =
                    runtime.islandOwnerOfChunk(ChunkPos.pack(view.center()));
            if (owner != null && !owner.retired) assign(owner, raid);
        }
    }

    private static boolean tickOwned(ServerLevel level, Raid raid) {
        if (!level.getGameRules().get(GameRules.RAIDS)) raid.stop();
        if (raid.isStopped()) {
            return false;
        } else {
            raid.tick(level);
            // A raid stopped during tick stays registered until the next raid phase (vanilla).
            return true;
        }
    }

    /** Ticks each assigned raid once per unit under island claim, dropping stopped or migrated ones. */
    public static void service(RegionizedServer rs, IslandRegistry.PIsland island, ServerLevel level) {
        if (island.assignedRaids.isEmpty()) {
            RegionScheduler.commitSuccessIfHealthy(() -> {});
            return;
        }
        var iterator = ((RaidRegistryAccess) level.getRaids()).fabrolia$raidIterator();
        while (iterator.hasNext()) {
            Raid raid = iterator.next();
            if (!island.assignedRaids.contains(raid)) continue;
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> serviceOneRaidEntered(rs, island, level, raid, iterator));
        }
        // Clean stale subscriptions for stopped raids Main dispatched after removal.
        for (Raid raid : island.assignedRaids) {
            if (((RaidOwnerAccess) raid).fabrolia$raidView().stopped()) {
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    if (!((RaidRegistryAccess) level.getRaids()).fabrolia$isRegistered(raid)) {
                        island.assignedRaids.remove(raid);
                    }
                });
            }
        }
        RegionScheduler.commitSuccessIfHealthy(() -> {});
    }

    private static void serviceOneRaidEntered(
            RegionizedServer rs, IslandRegistry.PIsland island,
            ServerLevel level, Raid raid, Iterator<Raid> iterator) {
        RaidOwnerAccess.View view = ((RaidOwnerAccess) raid).fabrolia$raidView();
        IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(ChunkPos.pack(view.center()));
        boolean registered = true;
        if (owner == island && !island.retired) {
            registered = tickOwned(level, raid);
            if (!registered) {
                iterator.remove();
                level.getRaids().setDirty();
            }
            view = ((RaidOwnerAccess) raid).fabrolia$raidView();
            owner = rs.islandOwnerOfChunk(ChunkPos.pack(view.center()));
        }
        if (!registered || owner != island || island.retired) {
            island.assignedRaids.remove(raid);
            if (registered && owner != null && !owner.retired && owner != island) {
                assign(owner, raid);
            }
        }
    }
}
