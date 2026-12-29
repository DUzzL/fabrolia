package com.axalotl.fabrolia.common.regions;

import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractMountInventoryMenu;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.server.CompoundContainerAccessor;
import com.axalotl.fabrolia.common.mixin.server.MerchantMenuTraderAccessor;
import com.axalotl.fabrolia.common.mixin.server.MountMenuAccessor;
import com.axalotl.fabrolia.common.mixin.server.ServerPlayerGameModeDestroyAccessor;
import org.jspecify.annotations.Nullable;

import java.util.function.LongFunction;

/**
 * Tracks player-held references to world state outside their current island (open container menus
 * and block-break progress in {@code ServerPlayerGameMode}) so ticks and menu packets reaching
 * another island run on Main under the global fence, unless {@link RemoteLinks} mutually excludes
 * the two islands for read-only remote menu ticks.
 */
public final class PlayerRemoteState {

    public static final String FENCE_ENTITY_TICK = "player state in another island (entity tick)";
    public static final String FENCE_LISTENER_TICK = "player state in another island (listener tick)";
    public static final String FENCE_MENU_PACKET = "player state in another island (menu packet)";
    public static final String FENCE_REMOTE_MENU = "menu of a block in another island";

    private PlayerRemoteState() {}

    /** Play handlers may run later than their packet, after a loader hands them to Main. */
    public interface PayloadOwner {
        void fabrolia$ownMenuPayload(CustomPacketPayload payload, Runnable handler);
    }

    /** Duck interface of {@code ServerPlayerMixin}. */
    public interface Access {
        MenuAnchor fabrolia$menuAnchor();
    }

    /** Anchor of an open menu: its entity/block chunk (or last valid player chunk if unknown). */
    // Vanilla world-bound menus have a short range, so the last valid player chunk names the block's island.
    public record MenuAnchor(AbstractContainerMenu menu, @Nullable Entity entity, ServerLevel level, long chunk,
                             boolean ownBlock, boolean remote, boolean closing) {
        MenuAnchor current() {
            if (entity == null || !(entity.level() instanceof ServerLevel now)) return this;
            long place = entity.chunkPosition().pack();
            return place == chunk && now == level ? this
                    : new MenuAnchor(menu, entity, now, place, ownBlock, remote, closing);
        }
    }

    public static MenuAnchor opened(ServerPlayer player, MenuProvider provider, AbstractContainerMenu menu) {
        BlockEntity block = blockOf(provider, menu);
        if (block != null && block.getLevel() instanceof ServerLevel level) {
            return new MenuAnchor(menu, null, level, ChunkPos.pack(block.getBlockPos()), true,
                    inAnotherIsland(player, level, block), false);
        }
        Entity entity = provider instanceof Entity own ? own : entityOf(menu);
        if (entity != null && entity.level() instanceof ServerLevel level) {
            long chunk = entity.chunkPosition().pack();
            return new MenuAnchor(menu, entity, level, chunk, true, leftBehind(player, level, chunk), false);
        }
        return new MenuAnchor(menu, null, (ServerLevel) player.level(), player.chunkPosition().pack(),
                false, false, false);
    }

    public static MenuAnchor validated(ServerPlayer player, MenuAnchor last, AbstractContainerMenu menu) {
        if (last == null || last.menu() != menu) return opened(player, null, menu);
        ServerLevel level = (ServerLevel) player.level();
        if (last.ownBlock()) {
            MenuAnchor now = last.current();
            boolean remote = leftBehind(player, now.level(), now.chunk());
            return remote == now.remote() && !now.closing() ? now
                    : new MenuAnchor(menu, now.entity(), now.level(), now.chunk(), true, remote, false);
        }
        long chunk = player.chunkPosition().pack();
        return last.chunk() == chunk && last.level() == level ? last
                : new MenuAnchor(menu, null, level, chunk, false, false, false);
    }

    /** Returns a closing anchor to defer remote menu close to Main, or null to close immediately. */
    public static MenuAnchor closesOnMain(ServerPlayer player, MenuAnchor last, AbstractContainerMenu menu) {
        if (last == null || last.menu() != menu || !(Thread.currentThread() instanceof RegionWorkerThread)) return null;
        MenuAnchor now = last.current();
        return worksElsewhere(player, now)
                ? new MenuAnchor(menu, now.entity(), now.level(), now.chunk(), now.ownBlock(), true, true) : null;
    }

    public static @Nullable Entity mountOrTraderOf(Object menu) {
        if (menu instanceof AbstractMountInventoryMenu) return ((MountMenuAccessor) menu).fabrolia$mount();
        return menu instanceof MerchantMenu
                && ((MerchantMenuTraderAccessor) menu).fabrolia$trader() instanceof Entity trader ? trader : null;
    }

    private static @Nullable Entity entityOf(AbstractContainerMenu menu) {
        Entity named = mountOrTraderOf(menu);
        if (named != null) return named;
        for (Slot slot : menu.slots) {
            if (slot.container instanceof Entity entity) return entity;
        }
        return null;
    }

    private static BlockEntity blockOf(MenuProvider provider, AbstractContainerMenu menu) {
        if (provider instanceof BlockEntity block) return block;
        for (Slot slot : menu.slots) {
            // Both halves of a double chest are always in one island.
            Container container = slot.container instanceof CompoundContainer chest
                    ? ((CompoundContainerAccessor) chest).fabrolia$first() : slot.container;
            if (container instanceof BlockEntity block) return block;
        }
        return null;
    }

    private static boolean inAnotherIsland(ServerPlayer player, ServerLevel level, BlockEntity block) {
        return leftBehind(player, level, ChunkPos.pack(block.getBlockPos()));
    }

    private static boolean leftBehind(ServerPlayer player, ServerLevel level, long chunk) {
        return player.level() instanceof ServerLevel own
                && ownerOf(level, chunk) != ownerOf(own, player.chunkPosition().pack());
    }

    private static IslandRegistry.PIsland ownerOf(ServerLevel level, long chunk) {
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        return runtime == null || !runtime.asyncActive ? null : runtime.islandOwnerOfChunk(chunk);
    }

    private static MenuAnchor openAnchor(ServerPlayer player) {
        AbstractContainerMenu menu = player.containerMenu;
        if (menu == null || menu == player.inventoryMenu || !(player instanceof Access access)) return null;
        MenuAnchor anchor = access.fabrolia$menuAnchor();
        return anchor != null && anchor.menu() == menu ? anchor.current() : null;
    }

    static boolean remoteMenuOpen(ServerPlayer player) {
        MenuAnchor anchor = openAnchor(player);
        return anchor != null && worksElsewhere(player, anchor);
    }

    private static boolean worksElsewhere(ServerPlayer player, MenuAnchor anchor) {
        return anchor.remote() || anchor.ownBlock() && leftBehind(player, anchor.level(), anchor.chunk());
    }

    /** Defers opening a menu touching another island to Main under fence; returns true if deferred. */
    public static boolean opensLater(ServerPlayer player, MenuProvider provider) {
        return provider != null && opensLater(player, provider, () -> player.openMenu(provider));
    }

    public static boolean opensLater(ServerPlayer player, Object source, Runnable open) {
        BlockEntity block = source instanceof BlockEntity named ? named : null;
        Entity entity = source instanceof Entity named ? named : null;
        boolean remote = block != null && block.getLevel() instanceof ServerLevel level
                && inAnotherIsland(player, level, block)
                || entity != null && entity.level() instanceof ServerLevel there
                && leftBehind(player, there, entity.chunkPosition().pack())
                || remoteMenuOpen(player);
        if (!remote || !RegionScheduler.asyncLive() || IslandCommands.fenceWindowHeld()) return false;
        var listener = player.connection;
        RegionScheduler.enqueueMainOnlyLater(() -> AsyncIslandPlayerTicks.runUnderConnectionLoop(listener,
                () -> AsyncIslandPlayerTicks.runFencedMainMutation(FENCE_REMOTE_MENU, () -> {
                    if (player.isRemoved() || player.hasDisconnected() || player.connection != listener
                            || block != null && block.isRemoved()
                            || entity != null && entity.isRemoved()) return;
                    open.run();
                })));
        return true;
    }

    public static boolean menuReachesLinkedIsland(ServerPlayer player) {
        if (openAnchor(player) == null || Thread.currentThread() instanceof RegionWorkerThread
                || !(player.level() instanceof ServerLevel level)) return false;
        IslandRegistry.PIsland island = ownerOf(level, player.chunkPosition().pack());
        return island != null && RemoteLinks.linked(island);
    }

    /** True when {@code player}'s tick or menu packets would touch a chunk not owned by {@code island}. */
    public static boolean reachesOutsideIsland(ServerPlayer player, RegionizedServer runtime,
                                               IslandRegistry.PIsland island) {
        return reachesOutsideIsland(player, runtime, island, false);
    }

    /** True when {@code player}'s next tick cannot run on its island (allows mutually excluded remote menus). */
    public static boolean leavesIslandVenue(ServerPlayer player) {
        if (player == null || !(player.level() instanceof ServerLevel level)) return false;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        return runtime != null && reachesOutsideIsland(player, runtime,
                runtime.islandOwnerOfChunk(player.chunkPosition().pack()), true);
    }

    // Mutual exclusion, not a fence: a fence in every tick of a remote-menu player would slow the whole server.
    private static boolean excludedFrom(IslandRegistry.PIsland island, ServerPlayer player, MenuAnchor anchor) {
        IslandRegistry.PIsland owner = ownerOf(anchor.level(), anchor.chunk());
        if (island == null || owner == null || owner == island) return owner == island;
        RemoteLinks.keep((ServerLevel) player.level(), player.chunkPosition().pack(), anchor.level(), anchor.chunk());
        return Thread.currentThread() instanceof RegionWorkerThread
                ? RemoteLinks.excludes(island, owner) : RemoteLinks.lastAdmissionCovered(island, owner);
    }

    private static boolean reachesOutsideIsland(ServerPlayer player, RegionizedServer runtime,
                                                IslandRegistry.PIsland island, boolean venue) {
        if (runtime == null || player == null) return false;
        AbstractContainerMenu menu = player.containerMenu;
        boolean menuOpen = menu != null && menu != player.inventoryMenu;
        boolean destroying = false;
        boolean delayed = false;
        long destroyChunk = 0L;
        long delayedChunk = 0L;
        if (player.gameMode instanceof ServerPlayerGameModeDestroyAccessor gameMode) {
            destroying = gameMode.fabrolia$isDestroyingBlock();
            delayed = gameMode.fabrolia$hasDelayedDestroy();
            if (destroying) destroyChunk = ChunkPos.pack(gameMode.fabrolia$destroyPos());
            if (delayed) delayedChunk = ChunkPos.pack(gameMode.fabrolia$delayedDestroyPos());
        }
        if (!menuOpen && !destroying && !delayed) return false;
        MenuAnchor anchor = menuOpen ? openAnchor(player) : null;
        boolean anchorKnown = anchor != null;
        if (anchorKnown) {
            if (anchor.closing()) return true;
            if (venue && anchor.remote() && excludedFrom(island, player, anchor)) menuOpen = false;
            // Chunk keys name no level, and a menu can outlast a level change.
            else if (anchor.level() != runtime.level && ownerOf(anchor.level(), anchor.chunk()) != island) return true;
        }
        return reachesOutside(island, runtime::islandOwnerOfChunk,
                menuOpen, anchorKnown, anchorKnown ? anchor.chunk() : 0L,
                destroying, destroyChunk, delayed, delayedChunk);
    }

    public static boolean reachesOutsideOwnIsland(ServerPlayer player) {
        if (player == null || !(player.level() instanceof ServerLevel level)) return false;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (runtime == null) return false;
        return reachesOutsideIsland(player, runtime,
                runtime.islandOwnerOfChunk(player.chunkPosition().pack()));
    }

    public static boolean treeReachesOutsideIsland(Entity root) {
        if (root == null || !(root.level() instanceof ServerLevel level)) return false;
        if (!ParallelProcessor.containsServerPlayerTick(root)) return false;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (runtime == null) return false;
        return treeReachesOutside(root, runtime,
                runtime.islandOwnerOfChunk(root.chunkPosition().pack()));
    }

    private static boolean treeReachesOutside(Entity entity, RegionizedServer runtime,
                                              IslandRegistry.PIsland island) {
        if (entity instanceof ServerPlayer player
                && reachesOutsideIsland(player, runtime, island)) {
            return true;
        }
        for (Entity passenger : entity.getPassengers()) {
            if (treeReachesOutside(passenger, runtime, island)) return true;
        }
        return false;
    }

    static <I> boolean reachesOutside(I island, LongFunction<I> ownerOfChunk,
                                      boolean menuOpen, boolean menuAnchorKnown,
                                      long menuAnchorChunk,
                                      boolean destroying, long destroyChunk,
                                      boolean delayedDestroy, long delayedDestroyChunk) {
        if (menuOpen && (!menuAnchorKnown || ownerOfChunk.apply(menuAnchorChunk) != island)) {
            return true;
        }
        if (destroying && ownerOfChunk.apply(destroyChunk) != island) return true;
        return delayedDestroy && ownerOfChunk.apply(delayedDestroyChunk) != island;
    }
}
