package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link ForeignEntityEffects}: Thorns and post_attack effects on a shooter who has left the island. */
final class ForeignEntityEffectsTest {

    @Test
    void anIslandChangesOnlyItsOwnEntities() throws Exception {
        onWorkerOfHome(true, (home, other) -> {
            assertTrue(ForeignEntityEffects.mayChange(pig(home, 3)), "its own cell");
            assertFalse(ForeignEntityEffects.mayChange(pig(home, 8 * 20 + 3)), "another island of the level");
            assertFalse(ForeignEntityEffects.mayChange(pig(home, 8 * 40)), "no island: Main may tick it");
            assertFalse(ForeignEntityEffects.mayChange(pig(other, 3)), "the same cell in another dimension");

            boolean[] ran = new boolean[1];
            assertTrue(ForeignEntityEffects.apply(home, pig(home, 3), "test", () -> ran[0] = true));
            assertTrue(ran[0], "vanilla's place in the tick and its result");
            ran[0] = false;
            Throwable refused = null;
            try {
                ForeignEntityEffects.apply(home, pig(home, 8 * 20 + 3), "test", () -> ran[0] = true);
            } catch (IllegalStateException noPool) {
                refused = noPool;
            }
            assertFalse(ran[0], "never on this worker");
            assertEquals("main-only task rejected: no live worker pool", refused == null ? null : refused.getMessage(),
                    "a helper that cannot park hands the effect to Main");
        });
    }

    @Test
    void theLockstepPassKeepsVanillasCall() throws Exception {
        onWorkerOfHome(false, (home, other) -> {
            assertTrue(ForeignEntityEffects.mayChange(pig(home, 8 * 20 + 3)));
            assertTrue(ForeignEntityEffects.mayChange(pig(other, 3)));
        });
    }

    @Test
    void theCoordinatorParksAndMainRunsTheEffect() throws Exception {
        String apply = section(TestSources.fabroliaSource("common/regions/ForeignEntityEffects.java"),
                "public static boolean apply(", "static boolean mayChange(");
        int own = apply.indexOf("if (mayChange(target)) return effect.getAsBoolean();");
        int route = apply.indexOf("return IslandCommands.routeFencedIslandBody(runtime, coordinator, label,");
        int later = apply.indexOf("RegionScheduler.enqueueMainOnlyLater(");
        assertTrue(own > 0 && route > own && later > route);
        assertTrue(apply.contains("IslandCommands.exclusiveCoordinatorIsland(level)"));

        String mixins = TestSources.resourceOrThrow("fabrolia.common.mixins.json");
        assertTrue(mixins.contains("\"entity.EnchantmentMixin\""));
        String enchantment = TestSources.fabroliaSource("common/mixin/entity/EnchantmentMixin.java");
        assertTrue(enchantment.contains("ForeignEntityEffects.apply(level, target,"));
        String damage = section(TestSources.fabroliaSource("common/mixin/server/ServerPlayerMixin.java"),
                "private boolean fabrolia$damageFromAnotherIsland(", "\n    }\n");
        assertTrue(damage.contains("ForeignEntityEffects.apply(level,"),
                "a mod's answer to a hit reaches the same shooter without an enchantment");
    }

    private interface Body {
        void run(ServerLevel home, ServerLevel other) throws Exception;
    }

    @SuppressWarnings("unchecked")
    private static void onWorkerOfHome(boolean asyncLive, Body body) throws Exception {
        TickDomainsProductionPathTest.bootstrapMinecraft();
        ServerLevel home = TickDomainsProductionPathTest.TestLevel.alloc();
        ServerLevel other = TickDomainsProductionPathTest.TestLevel.alloc();
        RegionizedServer runtime = new RegionizedServer(home, new RegionGrid(3));
        RegionizedServer otherRuntime = new RegionizedServer(other, new RegionGrid(3));
        IslandRegistry.PIsland own = island(home, 1L);
        Long2ObjectOpenHashMap<EpochDomain> cells = new Long2ObjectOpenHashMap<>();
        cells.put(runtime.regionizer().grid.keyFor(0, 0), own.domain);
        cells.put(runtime.regionizer().grid.keyFor(8 * 20, 0), island(home, 2L).domain);
        set(RegionizedServer.class, runtime, "cellDomainSnapshot", cells);
        Long2ObjectOpenHashMap<EpochDomain> otherCells = new Long2ObjectOpenHashMap<>();
        otherCells.put(runtime.regionizer().grid.keyFor(0, 0), island(other, 1L).domain);
        set(RegionizedServer.class, otherRuntime, "cellDomainSnapshot", otherCells);

        Map<ServerLevel, RegionizedServer> levels =
                (Map<ServerLevel, RegionizedServer>) field(RegionScheduler.class, "PER_LEVEL").get(null);
        boolean live = field(RegionScheduler.class, "asyncLive").getBoolean(null);
        boolean active = field(RegionScheduler.class, "active").getBoolean(null);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try {
            levels.put(home, runtime);
            levels.put(other, otherRuntime);
            field(RegionScheduler.class, "active").setBoolean(null, true);
            field(RegionScheduler.class, "asyncLive").setBoolean(null, asyncLive);
            RegionWorkerThread worker = new RegionWorkerThread(() -> {
                try {
                    body.run(home, other);
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            }, "foreign-effect-test-worker");
            worker.currentDomain = own.domain;
            worker.start();
            worker.join(10_000);
            assertFalse(worker.isAlive());
        } finally {
            levels.remove(home);
            levels.remove(other);
            field(RegionScheduler.class, "asyncLive").setBoolean(null, live);
            field(RegionScheduler.class, "active").setBoolean(null, active);
        }
        assertNull(failure.get(), () -> String.valueOf(failure.get()));
    }

    private static IslandRegistry.PIsland island(ServerLevel level, long id) {
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(id, 100L);
        island.level = level;
        return island;
    }

    private static Entity pig(ServerLevel level, int chunkX) throws Exception {
        Entity pig = (Entity) unsafe().allocateInstance(Pig.class);
        set(Entity.class, pig, "level", level);
        set(Entity.class, pig, "chunkPosition", new ChunkPos(chunkX, 0));
        return pig;
    }
}
