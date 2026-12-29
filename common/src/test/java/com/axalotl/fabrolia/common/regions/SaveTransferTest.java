package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.server.MinecraftServerMixin;
import com.axalotl.fabrolia.common.save.AsyncSaveWriter;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.*;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
class SaveTransferTest {
    @BeforeAll static void bootstrap() throws Exception {
        TickDomainsProductionPathTest.bootstrapMinecraft();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTransferCannotSplitPlayerAndContainerSnapshots(boolean deposit) throws Exception {
        try (var f = new RegionPreparationRoutedCommandTest.Fixture()) {
            var server = allocate(SavingServer.class);
            var player = allocate(ServerPlayer.class);
            var inventory = new Inventory(player, new EntityEquipment());
            set(Player.class, player, "inventory", inventory);
            var chest = new ChestBlockEntity(BlockPos.ZERO, Blocks.CHEST.defaultBlockState());
            server.from = deposit ? inventory : chest;
            server.to = deposit ? chest : inventory;
            server.from.setItem(0, new ItemStack(new Holder.Direct<>(Items.DIAMOND,
                    DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build()), 1));
            server.chest = chest;
            server.list = allocate(SavingPlayers.class);
            server.list.island = f.island;
            set(PlayerList.class, server.list, "players", List.of(player));
            var save = method(MinecraftServerMixin.class, "fabrolia$saveFromIslandTick",
                    boolean.class, boolean.class, boolean.class, Operation.class);
            Operation<Boolean> vanilla = args -> server.saveEverything((boolean) args[0], (boolean) args[1], (boolean) args[2]);
            assertEquals(true, invoke(save, new MinecraftServerMixin(), true, false, false, vanilla));
            assertEquals(1, server.list.saved.getCount() + server.saved.getCount(), "saved diamonds");
            server.attemptTransfer();
            assertEquals(1, server.to.getItem(0).getCount(), "the unit can run after the save");
        }
    }

    @Test
    void thePreviousPlayerWriteRunsBeforeTheWorldSaveStopsTheIslands() throws Exception {
        try (var f = new RegionPreparationRoutedCommandTest.Fixture()) {
            var server = allocate(SavingServer.class);
            server.list = allocate(SavingPlayers.class);
            server.list.island = f.island;
            set(PlayerList.class, server.list, "players", List.of());
            server.chest = new ChestBlockEntity(BlockPos.ZERO, Blocks.CHEST.defaultBlockState());
            server.from = server.to = server.chest;

            var writer = AsyncSaveWriter.INSTANCE;
            writer.awaitAll();
            var scheduled = new ArrayDeque<Runnable>();
            var previousExecutor = get(AsyncSaveWriter.class, writer, "executor");
            set(AsyncSaveWriter.class, writer, "executor", (Executor) scheduled::add);
            try {
                Path file = Path.of("players/data/save-transfer-test.dat");
                var oldWriteSawStoppedIsland = new ArrayList<Boolean>();
                writer.submit(file, () -> oldWriteSawStoppedIsland.add(f.island.mainInterest()
                        || f.island.unitClaim.get()));
                server.list.beforeSnapshots = () -> writer.submit(file, () -> {});
                var save = method(MinecraftServerMixin.class, "fabrolia$saveFromIslandTick",
                        boolean.class, boolean.class, boolean.class, Operation.class);
                Operation<Boolean> vanilla = args -> server.saveEverything((boolean) args[0], (boolean) args[1], (boolean) args[2]);
                assertEquals(true, invoke(save, new MinecraftServerMixin(), true, false, false, vanilla));
                assertEquals(List.of(false), oldWriteSawStoppedIsland, "old player I/O must finish before the cut");
            } finally {
                while (!scheduled.isEmpty()) scheduled.remove().run();
                set(AsyncSaveWriter.class, writer, "executor", previousExecutor);
            }
        }
    }

    private static class SavingPlayers extends DedicatedPlayerList {
        IslandRegistry.PIsland island;
        ItemStack saved;
        Runnable beforeSnapshots;
        private SavingPlayers() { super(null, null, null); }

        @Override public void saveAll() {
            if (beforeSnapshots != null) beforeSnapshots.run();
            var group = IslandSaveGroup.open(List.of(island), owner -> owner);
            try {
                super.saveAll();
            } finally {
                assertNull(group.close(null));
            }
        }

        @Override protected void save(ServerPlayer player) {
            boolean took = IslandCommands.mainClaimScoped(island);
            try {
                saved = player.getInventory().getItem(0).copy();
            } finally {
                if (took) IslandCommands.mainRelease(island);
            }
        }
    }

    private static class SavingServer extends DedicatedServer {
        SavingPlayers list;
        Container chest, from, to;
        ItemStack saved;
        private SavingServer() { super(null, null, null, null, null, null, null, null, null, null); }
        @Override public DedicatedPlayerList getPlayerList() { return list; }

        void attemptTransfer() {
            if (list.island.mainInterest() || !list.island.tryClaimAutonomousWork()) return;
            try {
                to.setItem(0, from.removeItem(0, 1));
            } finally {
                list.island.unitClaim.set(false);
            }
        }

        @Override public boolean saveAllChunks(boolean silent, boolean flush, boolean force) {
            attemptTransfer();
            boolean took = IslandCommands.quiesceAllExcept(null);
            try {
                saved = chest.getItem(0).copy();
                return true;
            } finally {
                if (took) IslandCommands.releaseAllExcept();
            }
        }

        @Override protected void warnOnLowDiskSpace() { assertNotNull(saved); }
    }
}
