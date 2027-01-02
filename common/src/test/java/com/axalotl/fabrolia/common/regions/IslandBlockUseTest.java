package com.axalotl.fabrolia.common.regions;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IslandBlockUseTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void vanillaPlacementsIncludeMachinesAndMultipleBlocksButNeverSignOrOperatorScreens() {
        var stone = stack(Items.STONE);
        stone.set(DataComponents.CUSTOM_NAME, Component.literal("named"));
        assertTrue(IslandBlockUse.placement(stone));
        for (var item : new Item[]{Items.BED.red(), Items.OAK_DOOR, Items.WATER_BUCKET, Items.CHEST,
                Items.OBSERVER, Items.PISTON, Items.HOPPER, Items.REDSTONE, Items.REPEATER, Items.RAIL}) {
            assertTrue(IslandBlockUse.placement(stack(item)), item.toString());
        }
        for (var item : new Item[]{Items.OAK_SIGN, Items.OAK_HANGING_SIGN, Items.STICK, Items.ARMOR_STAND,
                Items.COMMAND_BLOCK, Items.STRUCTURE_BLOCK, Items.JIGSAW}) {
            assertFalse(IslandBlockUse.placement(stack(item)), item.toString());
        }
        assertFalse(IslandBlockUse.placement(ItemStack.EMPTY));
    }

    private static ItemStack stack(Item item) {
        return new ItemStack(new Holder.Direct<>(item, DataComponentMap.EMPTY), 1);
    }

    @Test
    void clicksEnterTheMainLaneWhileAnotherModListensToThem() throws Exception {
        var click = allocate(ServerboundUseItemOnPacket.class);
        assertFalse(AsyncIslandPacketPolicy.usesMainFifo(click));
        var before = ForeignMainWork.listensToBlockUse;
        ForeignMainWork.listensToBlockUse = () -> true;
        try {
            assertTrue(AsyncIslandPacketPolicy.usesMainFifo(click));
        } finally {
            ForeignMainWork.listensToBlockUse = before;
        }
    }

    @Test
    void aSecondaryUsePlacesAgainstTheMachineInsteadOfOpeningItsMenu() {
        assertTrue(IslandBlockUse.localClick(Blocks.STONE, true, false));
        assertTrue(IslandBlockUse.localClick(Blocks.OBSERVER, true, false));
        assertFalse(IslandBlockUse.localClick(Blocks.HOPPER, true, false));
        assertFalse(IslandBlockUse.localClick(Blocks.CHEST, true, false));
        assertTrue(IslandBlockUse.localClick(Blocks.HOPPER, true, true));
        assertFalse(IslandBlockUse.localClick(Blocks.OAK_SIGN, true, true));
        assertFalse(IslandBlockUse.localClick(Blocks.COMMAND_BLOCK, true, true));
        assertFalse(IslandBlockUse.localClick(Blocks.BED.red(), true, false));
    }

    @Test
    void controlsCanRunWithoutAPlacementButMenusAndBedsCannot() {
        for (Block block : new Block[]{Blocks.LEVER, Blocks.STONE_BUTTON, Blocks.OAK_DOOR, Blocks.OAK_TRAPDOOR,
                Blocks.OAK_FENCE_GATE, Blocks.REPEATER, Blocks.COMPARATOR, Blocks.NOTE_BLOCK}) {
            assertTrue(IslandBlockUse.localClick(block, false, false), block.toString());
        }
        for (Block block : new Block[]{Blocks.HOPPER, Blocks.CHEST, Blocks.CRAFTING_TABLE, Blocks.BED.red(),
                Blocks.COMMAND_BLOCK, Blocks.OAK_SIGN, Blocks.LECTERN}) {
            assertFalse(IslandBlockUse.localClick(block, false, false), block.toString());
            assertFalse(IslandBlockUse.localClick(block, false, true), block.toString());
        }
    }

    @Test
    void theWholeRingMustBeLoadedAndOwnedBeforeAnySiteRead() throws Exception {
        var grid = new RegionGrid(2);
        var runtime = new RegionizedServer(allocate(NestedMainCommandTaskTest.TestLevel.class), grid);
        var home = new IslandRegistry.PIsland(1, 0);
        var chunks = allocate(Chunks.class);
        chunks.loaded = allocate(LevelChunk.class);
        var target = new BlockPos(0, 62, 32);
        runtime.regionizer().regionForGridKey(grid.keyFor(0, 2)).domain = home.domain;
        assertFalse(IslandBlockUse.ownsFootprint(runtime, home, chunks, target), "gap west of x=0");
        var west = runtime.regionizer().regionForGridKey(grid.keyFor(-1, 2));
        west.domain = new IslandRegistry.PIsland(2, 0).domain;
        assertFalse(IslandBlockUse.ownsFootprint(runtime, home, chunks, target), "different owner");
        west.domain = home.domain;
        home.cells.add(grid.keyFor(0, 2));
        assertFalse(IslandBlockUse.ownsFootprint(runtime, home, chunks, target), "halo cell");
        home.cells.add(grid.keyFor(-1, 2));
        assertTrue(IslandBlockUse.ownsFootprint(runtime, home, chunks, target), "owned cell boundary");
        chunks.missingCorner = true;
        assertFalse(IslandBlockUse.ownsFootprint(runtime, home, chunks, target), "unloaded diagonal");
    }

    private static final class Chunks extends ServerChunkCache {
        LevelChunk loaded;
        boolean missingCorner;
        private Chunks() { super(null, null, null, null, null, null, 0, 0, false, null); }
        @Override public LevelChunk getChunkNow(int x, int z) {
            return missingCorner && x == -1 && z == 3 ? null : loaded;
        }
    }
}
