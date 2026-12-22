package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.function.LongFunction;

/**
 * Player-held references into world state that the player's own tick and menu
 * packets resolve later, possibly after a same-level teleport moved the player to
 * another island:
 * <ul>
 *   <li>the open container menu. {@code ServerPlayer.tick} and {@code doTick}
 *   call {@code broadcastChanges} (reads the container) and {@code stillValid}
 *   (reads the block-entity map or block at the menu's block); once the player
 *   is out of range, {@code closeContainer} runs {@code menu.removed}, which
 *   writes there (barrel {@code open=false}, chest/shulker block event, trapped
 *   chest neighbour updates, merchant {@code setTradingPlayer(null)}). The menu
 *   packets (click, close, button, trade, recipe, rename, beacon) touch the same
 *   container;</li>
 *   <li>the block-break progress of {@code ServerPlayerGameMode}: every tick
 *   {@code gameMode.tick} reads the block at {@code destroyPos} or
 *   {@code delayedDestroyPos}, and a delayed destroy breaks that block when its
 *   progress completes, even with the player far away (vanilla does).</li>
 * </ul>
 * Vanilla resolves both on the player's next tick at its new position. When the
 * referenced chunk belongs to another island than the player's, that tick must
 * run where both islands are owned: the player gets no island venue
 * ({@code AsyncIslandPlayerTicks.eligible}) and every Main-side player body and
 * menu packet runs under the global island fence
 * ({@link RegionScheduler#runPlayerTickWithMainClaim}, the MAIN_SYNC drain,
 * {@code PlayerInteractionOwnerMixin}). The vanilla body itself is unchanged;
 * only the place of the player's tick within the tick moves to the fenced
 * MAIN_SYNC lane, like every other Main fallback tick.
 *
 * <p>The menu's own block or entity is not reachable through a common vanilla
 * API. When neither the code that opened it nor a slot names a block entity, the
 * anchor is the chunk the player stood in when the menu was last
 * known valid: when it was opened ({@code ServerPlayer.initMenu}) and whenever
 * {@code stillValid} passed. Every vanilla world-bound menu enforces its range
 * there (block interaction range + 4, entity range 4), and a position within
 * one 128-block cell of a populated cell belongs to that cell's island (core or
 * halo), so the anchor chunk names the island of the menu's block or entity. An
 * open menu without a record for exactly that menu counts as outside.
 *
 * <p><b>Remote menus.</b> A mod can open the menu of a block in another island or level and
 * keep it valid there (a wireless terminal). The menu opens and closes, and its packets run,
 * on Main under the fence. A fence in every tick of such a player would slow the whole server,
 * so once the two islands exclude each other ({@link RemoteLinks}) the player ticks on its own
 * island again: that tick only reads the storage.
 */
public final class PlayerRemoteState {

    /** Diagnostics names (regions debug fallbacks) of the fences taken for remote state. */
    public static final String FENCE_ENTITY_TICK = "player state in another island (entity tick)";
    public static final String FENCE_LISTENER_TICK = "player state in another island (listener tick)";
    public static final String FENCE_MENU_PACKET = "player state in another island (menu packet)";
    public static final String FENCE_REMOTE_MENU = "menu of a block in another island";

    private PlayerRemoteState() {}

    /** Duck interface of {@code ServerPlayerMixin}. */
    public interface Access {
        MenuAnchor fabrolia$menuAnchor();
    }

    /**
     * Where {@code menu} works.
     *
     * @param chunk     the chunk of the menu's block entity, or the chunk the player stood in
     *                  when the menu was last known valid
     * @param ownBlock  {@code chunk} is the chunk of the menu's block entity
     * @param remote    the menu is valid while its block is in another island than the player
     * @param closing   a worker found the remote menu invalid; Main closes it
     */
    public record MenuAnchor(AbstractContainerMenu menu, ServerLevel level, long chunk,
                             boolean ownBlock, boolean remote, boolean closing) {
    }

    /** {@code menu} is opened for {@code player}, by {@code provider} when that is known. */
    public static MenuAnchor opened(ServerPlayer player, MenuProvider provider, AbstractContainerMenu menu) {
        BlockEntity block = blockOf(provider, menu);
        if (block != null && block.getLevel() instanceof ServerLevel level) {
            return new MenuAnchor(menu, level, ChunkPos.pack(block.getBlockPos()), true,
                    inAnotherIsland(player, level, block), false);
        }
        return new MenuAnchor(menu, (ServerLevel) player.level(), player.chunkPosition().pack(), false, false, false);
    }

    /** {@code menu} passed {@code stillValid} at the player's position. */
    public static MenuAnchor validated(ServerPlayer player, MenuAnchor last, AbstractContainerMenu menu) {
        if (last == null || last.menu() != menu) return opened(player, null, menu);
        ServerLevel level = (ServerLevel) player.level();
        if (last.ownBlock()) {
            boolean remote = ownerOf(last.level(), last.chunk()) != ownerOf(level, player.chunkPosition().pack());
            return remote == last.remote() && !last.closing() ? last
                    : new MenuAnchor(menu, last.level(), last.chunk(), true, remote, false);
        }
        long chunk = player.chunkPosition().pack();
        return last.chunk() == chunk && last.level() == level ? last
                : new MenuAnchor(menu, level, chunk, false, false, false);
    }

    /**
     * {@code menu} failed {@code stillValid}. Closing it changes its block (a barrel's state, a
     * trapped chest's neighbours), which a worker must not do in another island: the returned
     * anchor sends the player's next tick to Main, which closes the menu there. Null: close it now.
     */
    public static MenuAnchor closesOnMain(MenuAnchor last, AbstractContainerMenu menu) {
        return last != null && last.menu() == menu && last.remote()
                && Thread.currentThread() instanceof RegionWorkerThread
                ? new MenuAnchor(menu, last.level(), last.chunk(), last.ownBlock(), true, true) : null;
    }

    /** The block entity {@code menu} works on, if the code that opened it or one of its slots names it. */
    private static BlockEntity blockOf(MenuProvider provider, AbstractContainerMenu menu) {
        if (provider instanceof BlockEntity block) return block;
        for (Slot slot : menu.slots) {
            if (slot.container instanceof BlockEntity block) return block;
        }
        return null;
    }

    private static boolean inAnotherIsland(ServerPlayer player, ServerLevel level, BlockEntity block) {
        return player.level() instanceof ServerLevel own
                && ownerOf(level, ChunkPos.pack(block.getBlockPos()))
                != ownerOf(own, player.chunkPosition().pack());
    }

    private static IslandRegistry.PIsland ownerOf(ServerLevel level, long chunk) {
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        return runtime == null || !runtime.asyncActive ? null : runtime.islandOwnerOfChunk(chunk);
    }

    private static MenuAnchor openAnchor(ServerPlayer player) {
        AbstractContainerMenu menu = player.containerMenu;
        if (menu == null || menu == player.inventoryMenu || !(player instanceof Access access)) return null;
        MenuAnchor anchor = access.fabrolia$menuAnchor();
        return anchor != null && anchor.menu() == menu ? anchor : null;
    }

    /** The open menu works in another island: its packets change that island's blocks. */
    static boolean remoteMenuOpen(ServerPlayer player) {
        MenuAnchor anchor = openAnchor(player);
        return anchor != null && anchor.remote();
    }

    /**
     * Opening a menu for a block of another island reads and writes there, and so does closing
     * such a menu before the next one opens. True when that happens later in this tick, on Main
     * under the fence; the caller then reports that no menu was opened.
     */
    public static boolean opensLater(ServerPlayer player, MenuProvider provider) {
        if (provider == null) return false;
        BlockEntity block = provider instanceof BlockEntity named ? named : null;
        boolean remote = block != null && block.getLevel() instanceof ServerLevel level
                && inAnotherIsland(player, level, block) || remoteMenuOpen(player);
        if (!remote || !RegionScheduler.asyncLive() || IslandCommands.fenceWindowHeld()) return false;
        var listener = player.connection;
        RegionScheduler.enqueueMainOnlyLater(() -> AsyncIslandPlayerTicks.runUnderConnectionLoop(listener,
                () -> AsyncIslandPlayerTicks.runFencedMainMutation(FENCE_REMOTE_MENU, () -> {
                    if (player.isRemoved() || player.hasDisconnected() || player.connection != listener
                            || block != null && block.isRemoved()) return;
                    player.openMenu(provider);
                })));
        return true;
    }

    /**
     * On Main: whether a mod connects the storage of the player's island with that of others.
     * The open menu can then change a chest there, and with it the comparators next to it.
     */
    public static boolean menuReachesLinkedIsland(ServerPlayer player) {
        if (openAnchor(player) == null || Thread.currentThread() instanceof RegionWorkerThread
                || !(player.level() instanceof ServerLevel level)) return false;
        IslandRegistry.PIsland island = ownerOf(level, player.chunkPosition().pack());
        return island != null && RemoteLinks.linked(island);
    }

    /**
     * True when the tick or menu packets of {@code player} would touch a chunk
     * that {@code island} does not own. {@code island} is the island whose
     * ownership the caller holds or is about to take (null: none, the player is
     * in the global lane).
     */
    public static boolean reachesOutsideIsland(ServerPlayer player, RegionizedServer runtime,
                                               IslandRegistry.PIsland island) {
        return reachesOutsideIsland(player, runtime, island, false);
    }

    /**
     * Whether the next tick of {@code player} cannot run on the island it stands in. Unlike
     * {@link #reachesOutsideOwnIsland}, a remote menu does not keep it away once a unit of this
     * island and one of the menu's island never run at the same time.
     */
    public static boolean leavesIslandVenue(ServerPlayer player) {
        if (player == null || !(player.level() instanceof ServerLevel level)) return false;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        return runtime != null && reachesOutsideIsland(player, runtime,
                runtime.islandOwnerOfChunk(player.chunkPosition().pack()), true);
    }

    /** The remote menu's island cannot tick while {@code island} does. Asking keeps that so. */
    private static boolean excludedFrom(IslandRegistry.PIsland island, ServerPlayer player, MenuAnchor anchor) {
        IslandRegistry.PIsland owner = ownerOf(anchor.level(), anchor.chunk());
        if (island == null || owner == null || owner == island) return owner == island;
        RemoteLinks.keep((ServerLevel) player.level(), player.chunkPosition().pack(), anchor.level(), anchor.chunk());
        return RemoteLinks.excludes(island, owner);
    }

    private static boolean reachesOutsideIsland(ServerPlayer player, RegionizedServer runtime,
                                                IslandRegistry.PIsland island, boolean venue) {
        if (runtime == null || player == null) return false;
        AbstractContainerMenu menu = player.containerMenu;
        boolean menuOpen = menu != null && menu != player.inventoryMenu;
        // Both duck types are mixed into every live player; an object built without
        // its constructor or mixins (unit tests) carries no such state.
        boolean destroying = false;
        boolean delayed = false;
        long destroyChunk = 0L;
        long delayedChunk = 0L;
        if (player.gameMode
                instanceof com.axalotl.fabrolia.common.mixin.server.ServerPlayerGameModeDestroyAccessor
                gameMode) {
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
            // Chunk keys do not name their level, and a menu can outlast a change of the level.
            else if (anchor.level() != runtime.level && ownerOf(anchor.level(), anchor.chunk()) != island) return true;
        }
        return reachesOutside(island, runtime::islandOwnerOfChunk,
                menuOpen, anchorKnown, anchorKnown ? anchor.chunk() : 0L,
                destroying, destroyChunk, delayed, delayedChunk);
    }

    /** {@link #reachesOutsideIsland} for the island that owns the player's chunk. */
    public static boolean reachesOutsideOwnIsland(ServerPlayer player) {
        if (player == null || !(player.level() instanceof ServerLevel level)) return false;
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (runtime == null) return false;
        return reachesOutsideIsland(player, runtime,
                runtime.islandOwnerOfChunk(player.chunkPosition().pack()));
    }

    /**
     * True when a player of {@code root}'s ride tree reaches outside the island
     * that owns {@code root}'s chunk, the claim a Main body of that tree takes.
     */
    public static boolean treeReachesOutsideIsland(Entity root) {
        if (root == null || !(root.level() instanceof ServerLevel level)) return false;
        if (!com.axalotl.fabrolia.common.ParallelProcessor.containsServerPlayerTick(root)) return false;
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

    /**
     * Pure decision. A reference reaches outside when its chunk's owner is not
     * {@code island}; an open menu whose anchor is unknown counts as outside.
     */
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
