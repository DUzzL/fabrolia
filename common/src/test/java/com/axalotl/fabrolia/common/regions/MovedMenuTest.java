package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.Map;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A player with an open chest is teleported to another island and opens the next menu before its next tick. */
@Isolated
final class MovedMenuTest {

    private ServerLevel level;
    private Map<Object, Object> levels;
    private boolean wasActive;

    @BeforeEach
    void twoIslands() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        level = (ServerLevel) unsafe().allocateInstance(ServerLevel.class);
        RegionizedServer runtime = (RegionizedServer) unsafe().allocateInstance(RegionizedServer.class);
        ThreadedRegionizer regionizer = new ThreadedRegionizer(level, new RegionGrid(3));
        regionizer.owner = runtime;
        set(RegionizedServer.class, runtime, "level", level);
        set(RegionizedServer.class, runtime, "regionizer", regionizer);
        runtime.asyncActive = true;
        Long2ObjectOpenHashMap<EpochDomain> cells = new Long2ObjectOpenHashMap<>();
        cells.put(regionizer.grid.keyFor(new ChunkPos(0, 0).pack()), new IslandRegistry.PIsland(1L, 0L).domain);
        cells.put(regionizer.grid.keyFor(new ChunkPos(64, 0).pack()), new IslandRegistry.PIsland(2L, 0L).domain);
        set(RegionizedServer.class, runtime, "cellDomainSnapshot", cells);
        levels = levels();
        levels.put(level, runtime);
        wasActive = (boolean) TestUnsafe.getUnchecked(RegionScheduler.class, null, "active");
        TestUnsafe.setBooleanUnchecked(RegionScheduler.class, null, "active", true);
    }

    @AfterEach
    void removeLevel() {
        levels.remove(level);
        TestUnsafe.setBooleanUnchecked(RegionScheduler.class, null, "active", wasActive);
    }

    @Test
    void theOpenMenuIsRemoteAsSoonAsThePlayerLeftItsIsland() throws Exception {
        assertFalse(PlayerRemoteState.remoteMenuOpen(player(0, true)), "the chest is next to the player");
        assertTrue(PlayerRemoteState.remoteMenuOpen(player(64, true)), "closing it changes a block of the other island");
        assertFalse(PlayerRemoteState.remoteMenuOpen(player(64, false)), "a menu without a block closes anywhere");
    }

    private Opener player(int chunkX, boolean ownBlock) throws Exception {
        Opener player = (Opener) unsafe().allocateInstance(Opener.class);
        AbstractContainerMenu menu = (AbstractContainerMenu) unsafe().allocateInstance(ChestMenu.class);
        set(Entity.class, player, "level", level);
        set(Entity.class, player, "chunkPosition", new ChunkPos(chunkX, 0));
        set(Player.class, player, "containerMenu", menu);
        player.anchor = new PlayerRemoteState.MenuAnchor(menu, null, level, new ChunkPos(0, 0).pack(), ownBlock,
                false, false);
        return player;
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> levels() {
        return (Map<Object, Object>) TestUnsafe.getUnchecked(RegionScheduler.class, null, "PER_LEVEL");
    }

    private static final class Opener extends ServerPlayer implements PlayerRemoteState.Access {
        PlayerRemoteState.MenuAnchor anchor;
        private Opener() { super(null, null, null, null); }
        @Override public PlayerRemoteState.MenuAnchor fabrolia$menuAnchor() { return anchor; }
    }
}
