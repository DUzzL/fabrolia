package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.PotentialCalculator;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Level-wide global mob-cap aggregate across async islands and Main's remainder lane.
 * Each lane publishes an immutable {@link #slot}: {@code [ordinal]} per {@link MobCategory},
 * {@code [CATEGORIES]} spawnable-chunk count.
 * Lanes never wait for each other; other counts may be one of their periods old (vanilla's census is too).
 */
public final class SpawnCapLanes {

    private static final MobCategory[] CATEGORY_VALUES = MobCategory.values();
    public static final int CATEGORIES = CATEGORY_VALUES.length;
    public static final int CHUNKS = CATEGORIES;

    public record PublishedState(NaturalSpawner.SpawnState source, NaturalSpawner.SpawnState view) {}

    private volatile int[] globalLane;
    private volatile List<PotentialCalculator.PointCharge> globalCharges = List.of();

    public static int[] slot(Object2IntMap<MobCategory> counts, int spawnableChunks) {
        int[] slot = new int[CATEGORIES + 1];
        for (int i = 0; i < CATEGORIES; i++) slot[i] = counts.getInt(CATEGORY_VALUES[i]);
        slot[CHUNKS] = spawnableChunks;
        return slot;
    }

    public static int[] slot(AtomicIntegerArray counts, int spawnableChunks) {
        int[] slot = new int[CATEGORIES + 1];
        for (int i = 0; i < CATEGORIES; i++) slot[i] = counts.get(i);
        slot[CHUNKS] = spawnableChunks;
        return slot;
    }

    public void publishGlobalLane(int[] slot) {
        this.globalLane = slot;
    }

    public void publishGlobalCharges(List<PotentialCalculator.PointCharge> charges) {
        this.globalCharges = charges;
    }

    /** Appends every live island's charges except {@code exclude}, plus the global lane when requested. */
    public void addCharges(PotentialCalculator target, List<IslandRegistry.PIsland> islands,
                           IslandRegistry.PIsland exclude, boolean includeGlobalLane) {
        for (int i = 0, n = islands.size(); i < n; i++) {
            IslandRegistry.PIsland island = islands.get(i);
            if (island == exclude || island.retired) continue;
            List<PotentialCalculator.PointCharge> lane = island.spawnCharges;
            if (lane != null && !lane.isEmpty()) target.charges.addAll(lane);
        }
        if (includeGlobalLane) {
            List<PotentialCalculator.PointCharge> global = this.globalCharges;
            if (global != null && !global.isEmpty()) target.charges.addAll(global);
        }
    }

    /** Sum of every live island slot except {@code exclude}, plus the global lane when requested. */
    public int[] sum(List<IslandRegistry.PIsland> islands, IslandRegistry.PIsland exclude,
                     boolean includeGlobalLane) {
        int[] total = new int[CATEGORIES + 1];
        for (int i = 0, n = islands.size(); i < n; i++) {
            IslandRegistry.PIsland island = islands.get(i);
            if (island == exclude || island.retired) continue;
            add(total, island.spawnCapSlot);
        }
        if (includeGlobalLane) add(total, globalLane);
        return total;
    }

    public static void add(int[] total, int[] slot) {
        if (slot == null) return;
        for (int i = 0; i <= CATEGORIES; i++) total[i] += slot[i];
    }

    public static Object2IntOpenHashMap<MobCategory> counts(int[] slot) {
        Object2IntOpenHashMap<MobCategory> counts = new Object2IntOpenHashMap<>(CATEGORIES);
        for (int i = 0; i < CATEGORIES; i++) {
            if (slot[i] != 0) counts.put(CATEGORY_VALUES[i], slot[i]);
        }
        return counts;
    }

    public static HashMap<ServerPlayer, LocalMobCapCalculator.MobCounts> sumLocalCounts(
            Map<ServerPlayer, LocalMobCapCalculator.MobCounts> globalLane,
            List<IslandRegistry.PIsland> islands) {
        HashMap<ServerPlayer, LocalMobCapCalculator.MobCounts> merged = new HashMap<>();
        mergeLocal(merged, globalLane);
        for (int i = 0, n = islands.size(); i < n; i++) {
            IslandRegistry.PIsland island = islands.get(i);
            if (!island.retired) mergeLocal(merged, island.spawnLocalMobCounts);
        }
        return merged;
    }

    private static void mergeLocal(HashMap<ServerPlayer, LocalMobCapCalculator.MobCounts> out,
                                   Map<ServerPlayer, LocalMobCapCalculator.MobCounts> lane) {
        if (lane == null || lane.isEmpty()) return;
        for (var entry : lane.entrySet()) {
            var dst = out.computeIfAbsent(entry.getKey(), k -> new LocalMobCapCalculator.MobCounts());
            var src = entry.getValue();
            for (MobCategory cat : CATEGORY_VALUES) {
                int n = src.counts.getInt(cat);
                if (n != 0) dst.counts.mergeInt(cat, n, Integer::sum);
            }
        }
    }
}
