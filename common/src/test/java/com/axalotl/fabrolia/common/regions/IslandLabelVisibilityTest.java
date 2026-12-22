package com.axalotl.fabrolia.common.regions;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.scores.PlayerTeam;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.UNSAFE;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.setField;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a player without {@code command.regions.player} reads about other players' places. */
class IslandLabelVisibilityTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void onlyPlayersTheViewerCanSeeAreNamed() throws Exception {
        TestPlayer viewer = player("Viewer");
        TestPlayer other = player("Other");
        assertTrue(IslandMetrics.canSee(viewer, other));

        other.spectator = true;
        assertFalse(IslandMetrics.canSee(viewer, other), "vanilla does not show spectators to other players");
        viewer.spectator = true;
        assertTrue(IslandMetrics.canSee(viewer, other), "but spectators see each other");
        viewer.spectator = false;
        other.spectator = false;

        other.invisible = true;
        assertFalse(IslandMetrics.canSee(viewer, other));

        viewer.spectator = true;
        viewer.invisible = true;
        assertTrue(IslandMetrics.canSee(viewer, viewer), "the own name is no secret");
        assertFalse(IslandMetrics.canSee(null, player("Third")), "a console without the permission has no eyes");
    }

    @Test
    void anIslandWithoutNamedPlayersShowsNoCoordinates() throws Exception {
        TestLevel level = (TestLevel) UNSAFE.allocateInstance(TestLevel.class);
        RegionizedServer rs = (RegionizedServer) UNSAFE.allocateInstance(RegionizedServer.class);
        setField(rs, RegionizedServer.class, "level", level);
        IslandRegistry.PIsland island = new IslandRegistry.PIsland(7, 0L);
        island.cells.add(3L << 32 | 5L);

        assertEquals("Island " + IslandMetrics.handle(rs, island), IslandMetrics.reducedLabel(rs, island, List.of()));
        assertEquals("Viewer+Other", IslandMetrics.reducedLabel(rs, island, List.of(player("Viewer"), player("Other"))));
        island.alias = "Farm";
        assertEquals("Farm [Island " + IslandMetrics.handle(rs, island) + "]",
                IslandMetrics.reducedLabel(rs, island, List.of()));
    }

    private static TestPlayer player(String name) throws Exception {
        TestPlayer player = (TestPlayer) UNSAFE.allocateInstance(TestPlayer.class);
        player.name = name;
        return player;
    }

    private static final class TestLevel extends ServerLevel {
        private TestLevel() {
            super(null, null, null, null, null, null, null, false);
        }

        @Override public ResourceKey<Level> dimension() { return Level.NETHER; }
        @Override public LevelData.RespawnData getRespawnData() { return LevelData.RespawnData.DEFAULT; }
    }

    private static final class TestPlayer extends ServerPlayer {
        String name;
        boolean spectator;
        boolean invisible;

        private TestPlayer() {
            super(null, null, null, null);
        }

        @Override public Component getName() { return Component.literal(name); }
        @Override public boolean isSpectator() { return spectator; }
        @Override public boolean isInvisible() { return invisible; }
        @Override public Entity getCamera() { return this; }
        @Override public PlayerTeam getTeam() { return null; }
    }
}
