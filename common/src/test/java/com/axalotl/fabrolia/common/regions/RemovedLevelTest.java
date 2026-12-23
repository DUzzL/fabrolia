package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaThreadNeighborUpdaters;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A level that a mod takes out of the running server does not stay in Fabrolia's memory. */
@Isolated
class RemovedLevelTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void aRemovedLevelGoesTwoTicksLater() throws Exception {
        try (Fixture f = new Fixture()) {
            f.tick(true);
            f.tick(true);
            assertTrue(f.known());
            f.server("levels").remove(Level.NETHER);
            RegionScheduler.mainCurrentLevel = f.level;
            f.tick(false);
            assertTrue(f.known(), "work of the tick of the removal can still come in");
            f.tick(false);
            assertFalse(f.known());
            assertEquals(null, RegionScheduler.mainCurrentLevel);
        }
    }

    @Test
    void aLevelThatTheServerOrAModTicksStays() throws Exception {
        try (Fixture f = new Fixture()) {
            for (int i = 0; i < 5; i++) f.tick(false);
            assertTrue(f.known(), "a mod can keep a level from ticking");
            f.server("levels").remove(Level.NETHER);
            for (int i = 0; i < 5; i++) f.tick(true);
            assertTrue(f.known(), "a mod ticks the level itself");
        }
    }

    @Test
    void aLevelThatIsNotInTheServerYetStays() throws Exception {
        try (Fixture f = new Fixture()) {
            f.server("levels").remove(Level.NETHER);
            for (int i = 0; i < 5; i++) f.tick(false);
            assertTrue(f.known());
        }
    }

    @Test
    void aRuntimeOutlivesItsLevelsUnfinishedWork() throws Exception {
        try (Fixture f = new Fixture()) {
            f.tick(true);
            Region region = f.runtime.regionizer().regionForGridKey(0L);
            region.queue().submit(() -> {});
            f.server("levels").remove(Level.NETHER);
            for (int i = 0; i < 5; i++) f.tick(false);
            assertTrue(f.known());
            region.queue().poll();
            f.tick(false);
            assertFalse(f.known());
            assertEquals(RegionState.STOPPED, region.state());
        }
    }

    /** A new runtime does not learn the chunks that were loaded before it. */
    @Test
    void aLevelWithLoadedChunksGoesOnlyWhenTheLoaderSaidSo() throws Exception {
        try (Fixture f = new Fixture()) {
            f.tick(true);
            f.runtime.regionizer().regionForGridKey(0L).applyFullChunkTransition(ChunkPos.pack(0, 0), true);
            f.server("levels").remove(Level.NETHER);
            for (int i = 0; i < 5; i++) f.tick(false);
            assertTrue(f.known(), "a mod can give a paused level back to the server");
            RegionScheduler.onLevelUnload(f.level);
            f.tick(false);
            assertFalse(f.known());
        }
    }

    /** Its connection tick goes on in a level that nobody ticks, and would ask for a new runtime. */
    @Test
    void aLevelGoesWhenItsLastPlayerHasLeft() throws Exception {
        try (Fixture f = new Fixture()) {
            f.tick(true);
            f.level.inside.add(null);
            f.server("levels").remove(Level.NETHER);
            RegionScheduler.onLevelUnload(f.level);
            for (int i = 0; i < 5; i++) f.tick(false);
            assertTrue(f.known());
            f.level.inside.clear();
            f.tick(false);
            assertFalse(f.known());
        }
    }

    /** A mod or a late task still asks for the level: what it gets goes again, in the second tick as well. */
    @Test
    void aRuntimeMadeForAGoneLevelGoesToo() throws Exception {
        try (Fixture f = new Fixture()) {
            f.tick(true);
            assertFalse(RegionScheduler.newRuntime(f.level, new RegionGrid(3)).registered);
            f.server("levels").remove(Level.NETHER);
            f.tick(false);
            f.tick(false);
            assertFalse(f.known());
            for (int again = 0; again < 2; again++) {
                f.levels.put(f.level, RegionScheduler.newRuntime(f.level, new RegionGrid(3)));
                f.tick(false);
                assertTrue(f.levels.containsKey(f.level));
                f.tick(false);
                assertFalse(f.levels.containsKey(f.level));
            }
        }
    }

    @Test
    void nothingStaticKeepsTheLevel() throws Exception {
        try (Fixture f = new Fixture()) {
            var island = new IslandRegistry.PIsland(1L, 0L);
            island.level = f.level;
            PlayerTickOrder.noteObserver(island);
            participants().add(island);
            assertEquals(0, CommandLevelOrder.order(f.level));
            CouplingGroups.commandBlockRemoved(f.level, BlockPos.ZERO);
            assertFalse(commands().containsKey(f.level), "a removal alone notes nothing");
            CouplingGroups.commandBlockAdded(f.level, BlockPos.ZERO);
            assertTrue(commands().containsKey(f.level));

            RegionScheduler.onLevelUnload(f.level);

            assertFalse(commands().containsKey(f.level));
            assertFalse(observers().contains(island));
            assertFalse(participants().contains(island));
            assertFalse(order().containsKey(f.level));
        } finally {
            PlayerTickOrder.reset();
            CommandLevelOrder.reset();
        }
    }

    @Test
    void reasonsWithWordsOfCommandsAreBounded() {
        var before = new HashMap<>(CommandState.ROUTED_REASONS);
        try {
            CommandState.ROUTED_REASONS.clear();
            for (int i = 0; i < 1_000; i++) CommandState.reject("word" + i);
            CommandState.reject("word0");
            assertEquals(CommandState.MAX_ROUTED_REASONS + 1, CommandState.ROUTED_REASONS.size());
            assertEquals(2, CommandState.ROUTED_REASONS.get("word0").sum());
            assertEquals(1_000 - CommandState.MAX_ROUTED_REASONS, CommandState.ROUTED_REASONS.get("other").sum());
        } finally {
            CommandState.ROUTED_REASONS.clear();
            CommandState.ROUTED_REASONS.putAll(before);
        }
    }

    private static Map<?, ?> commands() throws Exception {
        return (Map<?, ?>) TestUnsafe.get(CouplingGroups.class, null, "COMMANDS");
    }

    private static Map<?, ?> order() throws Exception {
        return (Map<?, ?>) TestUnsafe.get(CommandLevelOrder.class, null, "ORDER");
    }

    private static Set<?> observers() throws Exception {
        return (Set<?>) TestUnsafe.get(PlayerTickOrder.class, null, "OBSERVERS");
    }

    @SuppressWarnings("unchecked")
    private static Set<IslandRegistry.PIsland> participants() throws Exception {
        return (Set<IslandRegistry.PIsland>) TestUnsafe.get(CommandLevelOrder.class, null, "PARTICIPANTS");
    }

    /** A dungeon level with a runtime, whose islands have ended. */
    private static final class Fixture implements AutoCloseable {
        final MinecraftServer server = TestUnsafe.allocate(TestDedicatedServer.class);
        final DungeonLevel level = TestUnsafe.allocate(DungeonLevel.class);
        final RegionizedServer runtime;
        final Map<ServerLevel, RegionizedServer> levels;
        final Object previousActive = TestUnsafe.get(RegionScheduler.class, null, "active");
        final ServerLevel previousLevel = RegionScheduler.mainCurrentLevel;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            TestUnsafe.set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
            TestUnsafe.set(MinecraftServer.class, server, "levels", new HashMap<>(Map.of(Level.NETHER, level)));
            level.server = server;
            level.inside = new ArrayList<>();
            runtime = new RegionizedServer(level, new RegionGrid(3));
            levels = (Map<ServerLevel, RegionizedServer>) TestUnsafe.get(RegionScheduler.class, null, "PER_LEVEL");
            levels.put(level, runtime);
            TestUnsafe.set(RegionScheduler.class, null, "active", true);
        }

        @SuppressWarnings("unchecked")
        Map<ResourceKey<Level>, ServerLevel> server(String field) throws Exception {
            return (Map<ResourceKey<Level>, ServerLevel>) TestUnsafe.get(MinecraftServer.class, server, field);
        }

        /** One server tick; {@code level}: with a head of this level. */
        void tick(boolean head) throws Exception {
            if (head) TestUnsafe.set(RegionizedServer.class, runtime, "tickedSinceCheck", true);
            RegionScheduler.dropRemovedLevels(server);
        }

        boolean known() {
            return levels.get(level) == runtime;
        }

        @Override
        public void close() throws Exception {
            levels.remove(level);
            RegionScheduler.mainCurrentLevel = previousLevel;
            TestUnsafe.set(RegionScheduler.class, null, "active", previousActive);
        }
    }

    private static final class DungeonLevel extends ServerLevel implements FabroliaThreadNeighborUpdaters {
        MinecraftServer server;
        List<ServerPlayer> inside;

        private DungeonLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public MinecraftServer getServer() { return server; }
        @Override public ResourceKey<Level> dimension() { return Level.NETHER; }
        @Override public List<ServerPlayer> players() { return inside; }
        @Override public CollectingNeighborUpdater fabrolia$threadNeighborUpdater() { throw new AssertionError(); }
        @Override public void fabrolia$releaseThreadNeighborUpdaters() {}
    }
}
