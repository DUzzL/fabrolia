package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.PotentialCalculator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The summed lane slots reproduce vanilla's level-wide global and per-player cap views. */
class SpawnCapLanesTest {

    private static final int MAGIC_NUMBER = 17 * 17;

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** Vanilla {@code SpawnState.canSpawnForCategoryGlobal}. */
    private static boolean vanillaGlobalCap(int[] slot, MobCategory category) {
        int max = category.getMaxInstancesPerChunk() * slot[SpawnCapLanes.CHUNKS] / MAGIC_NUMBER;
        return slot[category.ordinal()] < max;
    }

    private static int[] islandSlot(int monsters, int chunks) {
        Object2IntOpenHashMap<MobCategory> counts = new Object2IntOpenHashMap<>();
        counts.put(MobCategory.MONSTER, monsters);
        return SpawnCapLanes.slot(counts, chunks);
    }

    private static LocalMobCapCalculator.MobCounts mobCounts(int monsters, int creatures) {
        LocalMobCapCalculator.MobCounts mc = new LocalMobCapCalculator.MobCounts();
        for (int i = 0; i < monsters; i++) mc.add(MobCategory.MONSTER);
        for (int i = 0; i < creatures; i++) mc.add(MobCategory.CREATURE);
        return mc;
    }

    @Test
    void oneSaturatedIslandBlocksTheOtherExactlyLikeVanillasLevelTotal() {
        IslandRegistry.PIsland a = new IslandRegistry.PIsland(1L, 0L);
        IslandRegistry.PIsland b = new IslandRegistry.PIsland(2L, 0L);
        int cap = MobCategory.MONSTER.getMaxInstancesPerChunk(); // 70 per 289 chunks
        // A alone holds the whole level's monster budget for two players' worth
        // of spawnable chunks; B has nothing near it.
        a.spawnCapSlot = islandSlot(2 * cap, MAGIC_NUMBER);
        b.spawnCapSlot = islandSlot(0, MAGIC_NUMBER);
        SpawnCapLanes lanes = new SpawnCapLanes();
        List<IslandRegistry.PIsland> islands = List.of(a, b);

        // B's own census alone would spawn (0 < 70)...
        assertTrue(vanillaGlobalCap(b.spawnCapSlot, MobCategory.MONSTER));
        // ...but vanilla sees 140 monsters against 578 chunks → max 140 → blocked.
        int[] bView = lanes.sum(islands, b, true);
        SpawnCapLanes.add(bView, b.spawnCapSlot);
        assertEquals(2 * cap, bView[MobCategory.MONSTER.ordinal()]);
        assertEquals(2 * MAGIC_NUMBER, bView[SpawnCapLanes.CHUNKS]);
        assertFalse(vanillaGlobalCap(bView, MobCategory.MONSTER));
        // A's view is the same level total.
        int[] aView = lanes.sum(islands, a, true);
        SpawnCapLanes.add(aView, a.spawnCapSlot);
        assertFalse(vanillaGlobalCap(aView, MobCategory.MONSTER));

        // Once A's mobs are gone, B's next census sees the budget reopen.
        a.spawnCapSlot = islandSlot(cap - 1, MAGIC_NUMBER);
        bView = lanes.sum(islands, b, true);
        SpawnCapLanes.add(bView, b.spawnCapSlot);
        assertTrue(vanillaGlobalCap(bView, MobCategory.MONSTER));
    }

    @Test
    void sumUsesTheCallersFreshSlotAndSkipsRetiredAndUnpublishedIslands() {
        IslandRegistry.PIsland self = new IslandRegistry.PIsland(1L, 0L);
        IslandRegistry.PIsland other = new IslandRegistry.PIsland(2L, 0L);
        IslandRegistry.PIsland retired = new IslandRegistry.PIsland(3L, 0L);
        IslandRegistry.PIsland unpublished = new IslandRegistry.PIsland(4L, 0L);
        self.spawnCapSlot = islandSlot(50, 289);   // stale: caller replaces it
        other.spawnCapSlot = islandSlot(5, 100);
        retired.spawnCapSlot = islandSlot(1000, 1000);
        retired.retired = true;
        SpawnCapLanes lanes = new SpawnCapLanes();
        lanes.publishGlobalLane(islandSlot(2, 10));

        int[] fresh = islandSlot(7, 289);
        int[] total = lanes.sum(List.of(self, other, retired, unpublished), self, true);
        SpawnCapLanes.add(total, fresh);
        assertEquals(7 + 5 + 2, total[MobCategory.MONSTER.ordinal()]);
        assertEquals(289 + 100 + 10, total[SpawnCapLanes.CHUNKS]);

        int[] islandsOnly = lanes.sum(List.of(self, other, retired, unpublished), null, false);
        assertEquals(50 + 5, islandsOnly[MobCategory.MONSTER.ordinal()]);
        assertEquals(289 + 100, islandsOnly[SpawnCapLanes.CHUNKS]);
        assertEquals(0, islandsOnly[MobCategory.CREATURE.ordinal()]);
    }

    private static ServerPlayer player(int id) throws Exception {
        ServerPlayer player = TestUnsafe.allocate(ServerPlayer.class);
        player.setId(id);
        return player;
    }

    @Test
    void sumLocalCountsCombinesMainAndLiveIslandsWithoutMutatingSourceMaps() throws Exception {
        ServerPlayer p1 = player(1);
        ServerPlayer p2 = player(2);
        ServerPlayer p3 = player(3);

        Map<ServerPlayer, LocalMobCapCalculator.MobCounts> globalLane = new HashMap<>();
        LocalMobCapCalculator.MobCounts globalP2 = mobCounts(3, 1);
        globalLane.put(p2, globalP2);

        IslandRegistry.PIsland a = new IslandRegistry.PIsland(1L, 0L);
        IslandRegistry.PIsland b = new IslandRegistry.PIsland(2L, 0L);
        IslandRegistry.PIsland retired = new IslandRegistry.PIsland(3L, 0L);
        IslandRegistry.PIsland unpublished = new IslandRegistry.PIsland(4L, 0L);
        LocalMobCapCalculator.MobCounts islandP1 = mobCounts(12, 4);
        LocalMobCapCalculator.MobCounts islandP2 = mobCounts(7, 2);
        a.spawnLocalMobCounts = Map.of(p1, islandP1);
        b.spawnLocalMobCounts = Map.of(p2, islandP2);
        retired.spawnLocalMobCounts = Map.of(p1, mobCounts(50, 0), p3, mobCounts(9, 0));
        retired.retired = true;

        List<IslandRegistry.PIsland> islands = List.of(a, b, retired, unpublished);
        Map<ServerPlayer, LocalMobCapCalculator.MobCounts> summed =
                SpawnCapLanes.sumLocalCounts(globalLane, islands);

        assertEquals(2, summed.size());
        assertEquals(12, summed.get(p1).counts.getInt(MobCategory.MONSTER));
        assertEquals(4, summed.get(p1).counts.getInt(MobCategory.CREATURE));
        assertEquals(10, summed.get(p2).counts.getInt(MobCategory.MONSTER));
        assertEquals(3, summed.get(p2).counts.getInt(MobCategory.CREATURE));
        assertNull(summed.get(p3));
        assertEquals(3, globalP2.counts.getInt(MobCategory.MONSTER));
        assertEquals(7, islandP2.counts.getInt(MobCategory.MONSTER));

        // Next island pass with 0 mobs removes the player from the summed map.
        a.spawnLocalMobCounts = Map.of();
        Map<ServerPlayer, LocalMobCapCalculator.MobCounts> cleared =
                SpawnCapLanes.sumLocalCounts(globalLane, islands);
        assertNull(cleared.get(p1));
        assertEquals(1, cleared.size());
    }

    @Test
    void publishedSpawnStateWiringPublishesAfterIslandSpawnAndSumsOnRead() throws Exception {
        String cache = TestSources.fabroliaSourceOrThrow("common/mixin/server/ServerChunkCacheMixin.java");
        String tickIsland = TestSources.section(cache, "fabrolia$tickIslandChunks(", "\n    @Unique\n");
        int spawnCall = tickIsland.indexOf("NaturalSpawner.spawnForChunk(lvl, chunk, state, spawningCategories);");
        int publishCall = tickIsland.indexOf("island.spawnLocalMobCounts =");
        assertTrue(spawnCall >= 0 && publishCall > spawnCall,
                "island.spawnLocalMobCounts must be published after the island spawn loop finishes");

        String readMethod = TestSources.section(cache, "fabrolia$publishedSpawnState(", "\n    }\n");
        assertTrue(readMethod.contains("SpawnCapLanes.sumLocalCounts(")
                        && readMethod.contains("this.fabrolia$publishedState"),
                "getLastSpawnState must cache the combined SpawnState on demand without altering spawning");
    }

    @Test
    void addChargesMatchesSingleVanillaPotentialAcrossIslandsAndGlobalLane() {
        IslandRegistry.PIsland islandA = new IslandRegistry.PIsland(1L, 0L);
        IslandRegistry.PIsland islandB = new IslandRegistry.PIsland(2L, 0L);
        IslandRegistry.PIsland retired = new IslandRegistry.PIsland(3L, 0L);
        IslandRegistry.PIsland unpublished = new IslandRegistry.PIsland(4L, 0L);

        // 110 endermen on island B at x=770 exceed warped forest's 0.12 budget at island A (x=0).
        List<PotentialCalculator.PointCharge> bCharges = new ArrayList<>();
        for (int i = 0; i < 110; i++) {
            bCharges.add(new PotentialCalculator.PointCharge(new BlockPos(770, 64, i % 16), 1.0));
        }
        islandB.spawnCharges = List.copyOf(bCharges);
        // Stale charge on island A must not be duplicated when A supplies its own fresh calculator.
        islandA.spawnCharges = List.of(new PotentialCalculator.PointCharge(new BlockPos(5, 64, 0), 1.0));
        retired.spawnCharges = List.of(new PotentialCalculator.PointCharge(new BlockPos(1, 64, 0), 100.0));
        retired.retired = true;

        SpawnCapLanes lanes = new SpawnCapLanes();
        List<PotentialCalculator.PointCharge> global = List.of(
                new PotentialCalculator.PointCharge(new BlockPos(500, 64, 0), 0.7));
        lanes.publishGlobalCharges(global);

        PotentialCalculator islandAPotential = new PotentialCalculator();
        BlockPos ownMob = new BlockPos(40, 64, 0);
        islandAPotential.addCharge(ownMob, 1.0);
        List<IslandRegistry.PIsland> islands = List.of(islandA, islandB, retired, unpublished);

        BlockPos testPos = new BlockPos(0, 64, 0);
        assertTrue(islandAPotential.getPotentialEnergyChange(testPos, 1.0) <= 0.12,
                "without other islands' charges, warped forest spawning at x=0 looks open");

        lanes.addCharges(islandAPotential, islands, islandA, true);

        PotentialCalculator vanilla = new PotentialCalculator();
        vanilla.addCharge(ownMob, 1.0);
        for (int i = 0; i < 110; i++) vanilla.addCharge(new BlockPos(770, 64, i % 16), 1.0);
        vanilla.addCharge(new BlockPos(500, 64, 0), 0.7);

        double combined = islandAPotential.getPotentialEnergyChange(testPos, 1.0);
        double expected = vanilla.getPotentialEnergyChange(testPos, 1.0);
        assertEquals(expected, combined, 1e-12);
        assertTrue(combined > 0.12, "other islands' charges must block warped forest spawning as in vanilla");

        // Later afterSpawn additions on island A must not mutate any published lane snapshot.
        islandAPotential.addCharge(new BlockPos(2, 64, 0), 1.0);
        assertEquals(110, islandB.spawnCharges.size());
        assertEquals(1, global.size());

        // Main's lane (exclude=null, includeGlobalLane=false) adds all live islands to its own global charges.
        PotentialCalculator mainPotential = new PotentialCalculator();
        mainPotential.addCharge(new BlockPos(500, 64, 0), 0.7);
        lanes.addCharges(mainPotential, islands, null, false);
        PotentialCalculator mainVanilla = new PotentialCalculator();
        mainVanilla.addCharge(new BlockPos(500, 64, 0), 0.7);
        mainVanilla.addCharge(new BlockPos(5, 64, 0), 1.0);
        for (int i = 0; i < 110; i++) mainVanilla.addCharge(new BlockPos(770, 64, i % 16), 1.0);
        assertEquals(mainVanilla.getPotentialEnergyChange(testPos, 1.0),
                mainPotential.getPotentialEnergyChange(testPos, 1.0), 1e-12);
    }

    @Test
    void spawnChargesArePublishedBeforeAddingOtherLanes() throws Exception {
        String cache = TestSources.fabroliaSourceOrThrow("common/mixin/server/ServerChunkCacheMixin.java");
        String tickIsland = TestSources.section(cache, "fabrolia$tickIslandChunks(", "\n    @Unique\n");
        int islandPublish = tickIsland.indexOf("island.spawnCharges = List.copyOf(");
        int islandCombine = tickIsland.indexOf("rs.spawnCapLanes.addCharges(census.potential(),", islandPublish);
        assertTrue(islandPublish >= 0 && islandCombine > islandPublish,
                "island.spawnCharges must be published before appending other lanes' charges");

        String mainLane = TestSources.section(cache, "fabrolia$laneCensusPassthrough(", "\n    @Inject(");
        int mainPublish = mainLane.indexOf("rs.spawnCapLanes.publishGlobalCharges(List.copyOf(");
        int mainCombine = mainLane.indexOf("rs.spawnCapLanes.addCharges(state.spawnPotential,", mainPublish);
        assertTrue(mainPublish >= 0 && mainCombine > mainPublish,
                "globalCharges must be published before appending island charges to Main's SpawnState");
    }
}
