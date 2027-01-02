package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.GameMasterBlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.ComparatorBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.GameMasterBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.TrapDoorBlock;

/** The same ownership rule as breaking. Call vanilla, including its hooks, once on the chosen venue. */
final class IslandBlockUse {
    private static final boolean MAIN_ONLY = !Boolean.parseBoolean(System.getProperty("fabrolia.islandBlockUse", "true"));

    private IslandBlockUse() {}

    /** Other mods' listeners expect the server thread. */
    static boolean onMain() {
        return MAIN_ONLY || ForeignMainWork.listensToBlockUse.getAsBoolean();
    }

    // A clicked block can consume the click before placement. Do not call its menu or use methods
    // speculatively: even asking for a menu provider can open a chest or run foreign code.
    private static final ClassValue<Boolean> PASSIVE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                for (Class<?> c = type; c != Block.class; c = c.getSuperclass()) {
                    for (var method : c.getDeclaredMethods()) {
                        switch (method.getName()) {
                            case "useItemOn", "useWithoutItem", "getMenuProvider" -> { return false; }
                        }
                    }
                }
                return true;
            } catch (LinkageError | SecurityException unavailable) {
                return false;
            }
        }
    };

    static boolean local(ServerboundUseItemOnPacket packet, ServerPlayer player, IslandRegistry.PIsland island) {
        if (onMain() || player.isSpectator() || player.containerMenu != player.inventoryMenu
                || player.connection.getClass() != ServerGamePacketListenerImpl.class
                || player.gameMode.getClass() != ServerPlayerGameMode.class) return false;
        ItemStack stack = player.getItemInHand(packet.hand());
        // The items of a stack share the cache of what they can be placed on in adventure mode.
        if (!stack.isEmpty() && !player.mayBuild()) return false;
        boolean placing = placement(stack);
        if (!placing && !stack.isEmpty() && (stack.getItem().getClass() != Item.class
                || stack.get(DataComponents.BLOCK_TRANSFORMER) != null
                || !BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace().equals("minecraft"))) return false;
        var level = player.level();
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (runtime == null || island == null || island.retired || island.domainLevel() != level) return false;
        var hit = packet.hitResult();
        BlockPos clicked = hit.getBlockPos();
        BlockPos target = clicked.relative(hit.getDirection());
        // The ring includes both possible positions, the other half of a bed or door, the
        // piston push limit and dust range. Further updates have the whole halo around it.
        return !level.isOutsideBuildHeight(target)
                && ownsFootprint(runtime, island, level.getChunkSource(), target)
                && localClick(level.getBlockState(clicked).getBlock(), placing, player.isSecondaryUseActive())
                && ordinary(level.getBlockState(target).getBlock());
    }

    static boolean ownsFootprint(RegionizedServer runtime, IslandRegistry.PIsland island,
                                 ServerChunkCache chunks, BlockPos target) {
        int cx = target.getX() >> 4, cz = target.getZ() >> 4;
        var grid = runtime.regionizer().grid;
        for (int x = cx - 1; x <= cx + 1; x++) {
            for (int z = cz - 1; z <= cz + 1; z++) {
                long cell = grid.keyFor(x, z);
                if (!island.cells.contains(cell) || runtime.islandOwnerOfCell(cell) != island
                        || chunks.getChunkNow(x, z) == null) return false;
            }
        }
        return true;
    }

    static boolean placement(ItemStack stack) {
        if (stack.isEmpty() || stack.get(DataComponents.BLOCK_TRANSFORMER) != null) return false;
        var item = stack.getItem();
        // Buckets finish via the following use-in-air packet. Keep that pair on the same clock.
        if (item == Items.WATER_BUCKET) return true;
        return item instanceof BlockItem block && !(item instanceof GameMasterBlockItem)
                && item.getClass().getName().startsWith("net.minecraft.world.item.")
                && BuiltInRegistries.ITEM.getKey(item).getNamespace().equals("minecraft")
                && stack.get(DataComponents.BLOCK_ENTITY_DATA) == null && ordinary(block.getBlock());
    }

    static boolean localWater(ServerPlayer player, IslandRegistry.PIsland island) {
        // This ray follows the rotation in use-in-air, not the previous click. Leave room for
        // the adjacent fluid cell and its neighbours even from the very edge of the chunk.
        if (onMain() || !player.mayBuild() || !(player.blockInteractionRange() <= 14)) return false;
        RegionizedServer runtime = RegionScheduler.forLevel(player.level());
        return runtime != null && ownsFootprint(runtime, island, player.level().getChunkSource(), player.blockPosition());
    }

    private static boolean ordinary(Block block) {
        return !(block instanceof SignBlock || block instanceof GameMasterBlock)
                && block.getClass().getName().startsWith("net.minecraft.world.level.block.")
                && BuiltInRegistries.BLOCK.getKey(block).getNamespace().equals("minecraft");
    }

    static boolean localClick(Block clicked, boolean placing, boolean secondaryUse) {
        if (!ordinary(clicked)) return false;
        if (placing && (secondaryUse || PASSIVE.get(clicked.getClass()))) return true;
        return clicked instanceof LeverBlock || clicked instanceof ButtonBlock || clicked instanceof DoorBlock
                || clicked instanceof TrapDoorBlock || clicked instanceof FenceGateBlock
                || clicked instanceof RepeaterBlock || clicked instanceof ComparatorBlock || clicked instanceof NoteBlock;
    }
}
