package com.axalotl.fabrolia.common.regions;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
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
    void aSecondaryUsePlacesAgainstTheMachineInsteadOfOpeningItsMenu() {
        assertTrue(IslandBlockUse.placeAgainst(Blocks.STONE, false));
        assertTrue(IslandBlockUse.placeAgainst(Blocks.OBSERVER, false));
        assertFalse(IslandBlockUse.placeAgainst(Blocks.HOPPER, false));
        assertFalse(IslandBlockUse.placeAgainst(Blocks.CHEST, false));
        assertTrue(IslandBlockUse.placeAgainst(Blocks.HOPPER, true));
        assertFalse(IslandBlockUse.placeAgainst(Blocks.OAK_SIGN, true));
        assertFalse(IslandBlockUse.placeAgainst(Blocks.COMMAND_BLOCK, true));
        assertFalse(IslandBlockUse.placeAgainst(Blocks.BED.red(), false));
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
