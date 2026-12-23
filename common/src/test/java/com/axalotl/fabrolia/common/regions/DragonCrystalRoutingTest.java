package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Audit D-13: a crystal outside the central End island reaches the fight on Main. */
@Isolated("changes the scheduler's statics")
final class DragonCrystalRoutingTest {
    private static final long OUTER = new RegionGrid(RegionGrid.DEFAULT_SHIFT).keyFor(ChunkPos.pack(64, 0));

    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    /** Counts vanilla's look at the crystals. */
    private static class Fight extends EnderDragonFight {
        private int tries;

        private Fight() {
            super(false, true, true, java.util.Optional.empty(), 0, java.util.Optional.empty(),
                    java.util.Optional.empty(), List.of(), List.of());
        }

        @Override
        public void tryRespawn() {
            assertTrue(IslandCommands.fenceWindowHeld(), "it writes the central island");
            tries++;
        }
    }

    @Test
    void withoutARuntimeTheVanillaBodyRunsInline() {
        AtomicBoolean ran = new AtomicBoolean();
        DragonCrystalRouting.onCrystalDestroyed(null, () -> ran.set(true));
        assertTrue(ran.get());
        assertFalse(DragonCrystalRouting.deferRespawn(null, new Fight()));
    }

    /** The central island and an outer one, both known by their cells. */
    private static Fixture end() throws Exception {
        Fixture f = new Fixture(ServerLevel.class, 2, new long[]{OUTER});
        var cells = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<EpochDomain>();
        cells.put(0L, f.island.domain);
        cells.put(OUTER, f.extra.getFirst().domain);
        TestUnsafe.set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", cells);
        f.pool.start();
        return f;
    }

    @Test
    void onlyTheCentralIslandRespawnsTheDragonItself() throws Exception {
        try (Fixture f = end()) {
            Fight fight = new Fight();
            IslandMainCallTest.runUnits(f, List.of(
                    () -> assertFalse(DragonCrystalRouting.deferRespawn(f.level, fight), "the central island"),
                    () -> assertTrue(DragonCrystalRouting.deferRespawn(f.level, fight), "an outer island")));
            IslandRegistry.PIsland outer = f.extra.getFirst();
            assertSame(outer, f.runtime.islandOwnerOfChunk(ChunkPos.pack(64, 0)));
            IslandCommands.mainClaim(outer);
            try {
                assertTrue(DragonCrystalRouting.deferRespawn(f.level, fight), "a packet of a player there");
            } finally {
                IslandCommands.mainRelease(outer);
            }
            IslandCommands.mainClaim(f.island);
            try {
                assertFalse(DragonCrystalRouting.deferRespawn(f.level, fight), "Main holds the central island");
            } finally {
                IslandCommands.mainRelease(f.island);
            }
            assertEquals(0, fight.tries, "nothing runs under the claim of the outer island");
            f.pool.drainMainSafeAll(true);
            assertEquals(2, fight.tries, "both start over on Main");
        }
    }

    @Test
    void crystalsOfTheCentralIslandCountOnItsOwnTick() throws Exception {
        try (Fixture f = end()) {
            List<String> ran = new java.util.concurrent.CopyOnWriteArrayList<>();
            IslandMainCallTest.runUnits(f, List.of(
                    () -> DragonCrystalRouting.onCrystalDestroyed(f.level, () -> ran.add("central")),
                    () -> DragonCrystalRouting.onCrystalDestroyed(f.level, () -> ran.add("outer"))));
            assertEquals(List.of("central"), ran);
            f.pool.drainMainSafeAll(true);
            assertEquals(List.of("central", "outer"), ran);
        }
    }

    @Test
    void theFightAsksBeforeItChangesTheCentralIsland() throws Exception {
        String mixin = TestSources.fabroliaSource("common/mixin/world/DragonFightTickMixin.java");
        assertTrue(mixin.contains("@WrapMethod(method = \"onCrystalDestroyed\")")
                && mixin.contains("DragonCrystalRouting.onCrystalDestroyed(this.level, () -> original.call(crystal, source))"));
        assertTrue(mixin.contains("@WrapMethod(method = \"respawnDragon\")")
                && mixin.contains("@WrapMethod(method = \"tryRespawn\")"));
    }
}
