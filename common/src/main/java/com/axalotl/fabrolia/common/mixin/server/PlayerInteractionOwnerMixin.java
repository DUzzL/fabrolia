package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.MainPacketBlockCorrections;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * WORLD-mutation handlers retain actual source and target island claims. Island
 * replay validates its exact already-claimed venue and never blocks on Main.
 * Raw Netty entry performs no lookup or claim; vanilla owns its normal requeue.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class PlayerInteractionOwnerMixin {

    @Shadow public ServerPlayer player;

    private boolean fabrolia$rawEntry() {
        return !AsyncIslandPlayerTicks.inPacketReplay()
                && !com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                .isPhysicalServerThread(((ServerCommonPacketListenerAccessor) this).fabrolia$getServer());
    }

    @WrapMethod(method = "handleUseItemOn")
    private void fabrolia$ownUseItemOn(ServerboundUseItemOnPacket packet, Operation<Void> original) {
        if (!fabrolia$rawEntry() && this.player.isSpectator()
                && !AsyncIslandPlayerTicks.inPacketReplay(this.player)) {
            // 26.3: a spectator's block use can walk through the clicked portal
            // (Portal#getPortalDestination + teleportToPortalDestination): a
            // destination-level portal search, block reads there and a
            // cross-dimension teleport, outside the handlePortal routing and
            // outside the clicked block's island. Spectator block use is rare;
            // run it under the all-island fence like other cross-world
            // spectator operations. Carpet's action pack never reaches this
            // branch: its USE action is preventSpectator.
            AsyncIslandPlayerTicks.runVanillaPacketBody(
                    body -> AsyncIslandPlayerTicks.runFencedMainMutation("spectator block use", body),
                    () -> original.call(packet));
            return;
        }
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOwner(ChunkPos.pack(packet.hitResult().getBlockPos()), true, body),
                () -> original.call(packet));
    }

    @WrapMethod(method = "handlePlayerAction")
    private void fabrolia$ownPlayerAction(ServerboundPlayerActionPacket packet, Operation<Void> original) {
        if (fabrolia$rawEntry()) {
            original.call(packet);
            return;
        }
        ServerboundPlayerActionPacket.Action action = packet.getAction();
        boolean destroy = fabrolia$isDestroyBlockAction(action);
        long owner = fabrolia$playerActionOwnerChunk(packet, action);
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOwner(owner, destroy, body), () -> original.call(packet));
    }

    /**
     * Exact 26.4 split: only the four destroy-block actions consume the packet
     * position. STAB, swap, drop, release-use and cancel-use mutate the source
     * player (and a dropped item at that player's location); their wire position
     * is a dummy value and must never be interpreted as an external island
     * target. 26.4 added CANCEL_USE_ITEM: ServerPlayer.cancelUsingItem is
     * stopUsingItem plus resetLastActionTime, the same player-local body as the
     * swap's stopUsingItem.
     */
    private long fabrolia$playerActionOwnerChunk(
            ServerboundPlayerActionPacket packet,
            ServerboundPlayerActionPacket.Action action) {
        if (fabrolia$isDestroyBlockAction(action)) {
            return ChunkPos.pack(packet.getPos());
        }
        if (action == ServerboundPlayerActionPacket.Action.STAB
                || action == ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND
                || action == ServerboundPlayerActionPacket.Action.DROP_ITEM
                || action == ServerboundPlayerActionPacket.Action.DROP_ALL_ITEMS
                || action == ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM
                || action == ServerboundPlayerActionPacket.Action.CANCEL_USE_ITEM) {
            return this.player.chunkPosition().pack();
        }
        throw com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks
                .packetInteractionFailure("unknown 26.4 player action owner: " + action);
    }

    /** The actions routed to ServerPlayerGameMode#handleBlockBreakAction, which
     *  range-checks and reads the block at the packet position. */
    private static boolean fabrolia$isDestroyBlockAction(
            ServerboundPlayerActionPacket.Action action) {
        return action == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK
                || action == ServerboundPlayerActionPacket.Action.CHANGE_DESTROY_DIRECTION
                || action == ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK
                || action == ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK;
    }

    @WrapMethod(method = "handleUseItem")
    private void fabrolia$ownUseItem(ServerboundUseItemPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(body -> {
            if (!fabrolia$routeFishingRetrieve(packet, body)) withPlayerOwner(body);
        }, () -> original.call(packet));
    }

    @WrapMethod(method = "handleInteract")
    private void fabrolia$ownInteract(ServerboundInteractPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withEntityOwner(packet.entityId(), body), () -> original.call(packet));
    }

    @WrapMethod(method = "handleContainerClick")
    private void fabrolia$ownContainerClick(ServerboundContainerClickPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    // ------------------------------------------------------------------
    // Task #32 coverage extension — every remaining main-venue handler that
    // mutates island-owned state (vehicle entities, target mobs, BE-backed
    // menus, world item drops) takes the owner claim like the five above.
    // The player's own chunk bounds the interaction in all cases except the
    // vehicle pair (claim the ridden vehicle's island) and the sign edit
    // (claim the sign's island — the write happens in a deferred main task
    // after async text filtering, see fabrolia$ownSignText).
    // ------------------------------------------------------------------

    /** 26.2 split attack out of ServerboundInteractPacket. */
    @WrapMethod(method = "handleAttack")
    private void fabrolia$ownAttack(net.minecraft.network.protocol.game.ServerboundAttackPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withEntityOwner(packet.entityId(), body), () -> original.call(packet));
    }

    @WrapMethod(method = "handleMoveVehicle")
    private void fabrolia$ownMoveVehicle(net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withVehicleOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handlePaddleBoat")
    private void fabrolia$ownPaddleBoat(net.minecraft.network.protocol.game.ServerboundPaddleBoatPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withVehicleOwner, () -> original.call(packet));
    }

    private void withVehicleOwner(Runnable body) {
        if (fabrolia$rawEntry()) {
            body.run();
            return;
        }
        Entity vehicle = this.player.getRootVehicle();
        Entity target = vehicle != null && vehicle != this.player ? vehicle : this.player;
        withOwner(target.chunkPosition().pack(), body);
    }

    /** Riding jump / custom vehicle screen / leave-bed all touch island state
     *  at the player's position. */
    @WrapMethod(method = "handlePlayerCommand")
    private void fabrolia$ownPlayerCommand(net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withPlayerOwner, () -> original.call(packet));
    }

    /** Reads block state + block-entity NBT (includeData) from the target. */
    @WrapMethod(method = "handlePickItemFromBlock")
    private void fabrolia$ownPickBlock(net.minecraft.network.protocol.game.ServerboundPickItemFromBlockPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOwner(ChunkPos.pack(packet.pos()), body), () -> original.call(packet));
    }

    @WrapMethod(method = "handlePickItemFromEntity")
    private void fabrolia$ownPickEntity(net.minecraft.network.protocol.game.ServerboundPickItemFromEntityPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withEntityOwner(packet.id(), body), () -> original.call(packet));
    }

    /** Main-owned NBT query still needs a coherent target snapshot. */
    @WrapMethod(method = "handleEntityTagQuery")
    private void fabrolia$ownEntityTagQuery(
            net.minecraft.network.protocol.game.ServerboundEntityTagQueryPacket packet,
            Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withEntityOwner(packet.getEntityId(), body), () -> original.call(packet));
    }

    /** May drop an item entity into the island world. */
    @WrapMethod(method = "handleSetCreativeModeSlot")
    private void fabrolia$ownCreativeSlot(net.minecraft.network.protocol.game.ServerboundSetCreativeModeSlotPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withPlayerOwner, () -> original.call(packet));
    }

    /** Menu ops whose containers are backed by island block entities /
     *  merchant entities: mutual exclusion with the island ticking them
     *  (a hopper pushing into the open chest, the villager restocking). */
    @WrapMethod(method = "handleContainerButtonClick")
    private void fabrolia$ownButtonClick(net.minecraft.network.protocol.game.ServerboundContainerButtonClickPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handleSelectTrade")
    private void fabrolia$ownSelectTrade(net.minecraft.network.protocol.game.ServerboundSelectTradePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handlePlaceRecipe")
    private void fabrolia$ownPlaceRecipe(net.minecraft.network.protocol.game.ServerboundPlaceRecipePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handleRenameItem")
    private void fabrolia$ownRenameItem(net.minecraft.network.protocol.game.ServerboundRenameItemPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    /** Writes BeaconBlockEntity effects. */
    @WrapMethod(method = "handleSetBeaconPacket")
    private void fabrolia$ownSetBeacon(net.minecraft.network.protocol.game.ServerboundSetBeaconPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    /** Menu close can drop the carried stack into the island world. */
    @WrapMethod(method = "handleContainerClose")
    private void fabrolia$ownContainerClose(net.minecraft.network.protocol.game.ServerboundContainerClosePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    /** The crafter's slot toggles are part of its block entity. */
    @WrapMethod(method = "handleContainerSlotStateChanged")
    private void fabrolia$ownSlotState(net.minecraft.network.protocol.game.ServerboundContainerSlotStateChangedPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    /**
     * The mouse wheel over a bundle in the menu rewrites the contents of that bundle from what it read
     * before. Without the island, items that another player took out of it in between came back.
     */
    @WrapMethod(method = "handleBundleItemSelectedPacket")
    private void fabrolia$ownBundleSelection(net.minecraft.network.protocol.game.ServerboundSelectBundleItemPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    /**
     * Buttons that mods add to a menu (sort, transfer, a storage terminal) send their own
     * packet, and its handler works on the container like a click. Other mod packets come
     * without an open menu, some of them many times per second; they wait only for an island
     * that they change ({@link ForeignMainWork}).
     */
    @WrapMethod(method = "handleCustomPayload")
    private void fabrolia$ownMenuPayload(net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(body -> {
            if (fabrolia$rawEntry() || this.player.containerMenu == this.player.inventoryMenu) body.run();
            else withMenuOwner(body);
        }, () -> ForeignMainWork.runPacket(packet.payload(), this.player, () -> original.call(packet)));
    }

    /** The sign write runs in a DEFERRED main task (after async chat
     *  filtering), not in handleSignUpdate itself — claim at the actual
     *  mutation point so the SignBlockEntity write is exclusive with the
     *  island that ticks it. */
    @WrapMethod(method = "updateSignText")
    private void fabrolia$ownSignText(net.minecraft.network.protocol.game.ServerboundSignUpdatePacket packet,
                                      java.util.List<net.minecraft.server.network.FilteredText> lines,
                                      Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOwner(ChunkPos.pack(packet.pos()), body), () -> original.call(packet, lines));
    }

    // The screens of operator blocks. Vanilla ignores these packets from everybody else, so nobody
    // else makes Main wait for an island.

    @WrapMethod(method = "handleSetCommandBlock")
    private void fabrolia$ownSetCommandBlock(ServerboundSetCommandBlockPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorBlock(packet.getPos(), body), () -> original.call(packet));
    }

    @WrapMethod(method = "handleSetTestBlock")
    private void fabrolia$ownSetTestBlock(ServerboundSetTestBlockPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorBlock(packet.position(), body), () -> original.call(packet));
    }

    @WrapMethod(method = "handleSetJigsawBlock")
    private void fabrolia$ownSetJigsaw(ServerboundSetJigsawBlockPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorBlock(packet.getPos(), body), () -> original.call(packet));
    }

    /** Debug screens and client mods ask for the contents of a block, some of them all the time. */
    @WrapMethod(method = "handleBlockEntityTagQuery")
    private void fabrolia$ownBlockTagQuery(ServerboundBlockEntityTagQueryPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorBlock(packet.getPos(), body), () -> original.call(packet));
    }

    /** SAVE, LOAD and DETECT read and write up to 48 blocks around the structure block. */
    @WrapMethod(method = "handleSetStructureBlock")
    private void fabrolia$fenceStructureBlock(ServerboundSetStructureBlockPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorFence("structure block screen", body), () -> original.call(packet));
    }

    @WrapMethod(method = "handleJigsawGenerate")
    private void fabrolia$fenceJigsawGenerate(ServerboundJigsawGeneratePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorFence("jigsaw block screen", body), () -> original.call(packet));
    }

    @WrapMethod(method = "handleTestInstanceBlockAction")
    private void fabrolia$fenceTestInstance(ServerboundTestInstanceBlockActionPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorFence("test instance block screen", body), () -> original.call(packet));
    }

    /** The cart may have left the island of the player since the screen opened. */
    @WrapMethod(method = "handleSetCommandMinecart")
    private void fabrolia$fenceCommandMinecart(ServerboundSetCommandMinecartPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorFence("command block minecart screen", body), () -> original.call(packet));
    }

    /** As {@code /gamerule}: a rule changes between two ticks of an island. */
    @WrapMethod(method = "handleSetGameRule")
    private void fabrolia$fenceGameRules(ServerboundSetGameRulePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorFence("game rule screen", body), () -> original.call(packet));
    }

    /** The game mode switcher (F3+F4), as {@code /gamemode}: it can also set down a parrot or freeze water. */
    @WrapMethod(method = "handleChangeGameMode")
    private void fabrolia$fenceGameMode(ServerboundChangeGameModePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorFence("game mode switcher", body), () -> original.call(packet));
    }

    /** The pause menu, as {@code /difficulty}: all mobs of a tick see the same difficulty. */
    @WrapMethod(method = "handleChangeDifficulty")
    private void fabrolia$fenceDifficulty(ServerboundChangeDifficultyPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withHostFence("difficulty screen", body), () -> original.call(packet));
    }

    @WrapMethod(method = "handleLockDifficulty")
    private void fabrolia$fenceDifficultyLock(ServerboundLockDifficultyPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withHostFence("difficulty screen", body), () -> original.call(packet));
    }

    /**
     * The statistics screen empties the list of changed statistics, to which the island adds: a mob that the
     * player's arrow kills counts there. A respawn ends with changes to the new player, which the islands may
     * already see.
     */
    @WrapMethod(method = "handleClientCommand")
    private void fabrolia$ownClientCommand(ServerboundClientCommandPacket packet, Operation<Void> original) {
        var action = packet.getAction();
        if (action == ServerboundClientCommandPacket.Action.REQUEST_STATS) {
            AsyncIslandPlayerTicks.runVanillaPacketBody(this::withPlayerOwner, () -> original.call(packet));
        } else if (action == ServerboundClientCommandPacket.Action.PERFORM_RESPAWN) {
            AsyncIslandPlayerTicks.runVanillaPacketBody(this::withRespawnFence, () -> original.call(packet));
        } else {
            original.call(packet);
        }
    }

    /** Vanilla ignores the button of a player who is alive. */
    private void withRespawnFence(Runnable body) {
        if (fabrolia$rawEntry() || !this.player.wonGame && this.player.getHealth() > 0.0F) body.run();
        else AsyncIslandPlayerTicks.runFencedMainMutation("a player's respawn", body);
    }

    /** The host of a singleplayer world may change the difficulty without cheats. */
    private void withHostFence(String operation, Runnable body) {
        if (fabrolia$rawEntry() || !fabrolia$operator()
                && !this.player.level().getServer().isSingleplayerOwner(this.player.nameAndId())) body.run();
        else AsyncIslandPlayerTicks.runFencedMainMutation(operation, body);
    }

    private void withOperatorBlock(BlockPos pos, Runnable body) {
        if (fabrolia$rawEntry() || !fabrolia$operator()) body.run();
        else withOwner(ChunkPos.pack(pos), body);
    }

    private void withOperatorFence(String operation, Runnable body) {
        if (fabrolia$rawEntry() || !fabrolia$operator()) body.run();
        else AsyncIslandPlayerTicks.runFencedMainMutation(operation, body);
    }

    /** Without this permission vanilla's handlers above change and answer nothing. */
    private boolean fabrolia$operator() {
        return this.player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
    }

    /**
     * A normal rod use is player-local. Reeling an existing hook is different:
     * FishingRodItem.use directly invokes player.fishing.retrieve(). The hook
     * venue cannot be classified safely before owning it, so every active reel
     * in async mode uses the already-established Main FIFO + all-island fence.
     */
    private boolean fabrolia$routeFishingRetrieve(
            ServerboundUseItemPacket packet, Runnable retrieve) {
        if (fabrolia$rawEntry()) return false;

        if (this.player.fishing == null
                || !(this.player.getItemInHand(packet.hand()).getItem()
                instanceof FishingRodItem)) {
            return false;
        }

        if (AsyncIslandPlayerTicks.inPacketReplay(this.player)) {
            throw AsyncIslandPlayerTicks.packetInteractionFailure(
                    "fishing retrieval entered an island packet body");
        }

        if (!IslandCommands.requiresMainFence()) {
            return false;
        }
        AsyncIslandPlayerTicks.runFencedMainMutation(
                "fishing-rod retrieve", retrieve);
        return true;
    }

    /**
     * Menu packets act on the open menu's container (block entity, block or
     * entity). A same-level teleport can leave that menu in another island until
     * the player's next tick closes it; vanilla still runs these packets against
     * it (stillValid read, close writes). Then only the global fence owns both
     * islands ({@link com.axalotl.fabrolia.common.regions.PlayerRemoteState}).
     * Island admission refuses such a player, so an island replay never sees it.
     * A menu can also reach other islands because a mod connects their storage.
     */
    private void withMenuOwner(Runnable body) {
        if (!fabrolia$rawEntry()
                && (com.axalotl.fabrolia.common.regions.PlayerRemoteState
                .reachesOutsideOwnIsland(this.player)
                || com.axalotl.fabrolia.common.regions.PlayerRemoteState
                .menuReachesLinkedIsland(this.player))) {
            if (AsyncIslandPlayerTicks.inPacketReplay(this.player)) {
                throw AsyncIslandPlayerTicks.packetInteractionFailure(
                        "A5 menu packet reached another island inside an island packet body");
            }
            AsyncIslandPlayerTicks.runFencedMainMutation(
                    com.axalotl.fabrolia.common.regions.PlayerRemoteState.FENCE_MENU_PACKET, body);
            return;
        }
        withPlayerOwner(body);
    }

    private void withPlayerOwner(Runnable body) {
        if (fabrolia$rawEntry()) {
            body.run();
            return;
        }
        withOwner(this.player.chunkPosition().pack(), body);
    }

    private void withOwner(long chunkPos, Runnable body) {
        withOwner(chunkPos, false, body);
    }

    private void withOwner(long chunkPos, boolean clientSelectedTarget, Runnable body) {
        if (fabrolia$rawEntry()) {
            body.run();
            return;
        }
        if (!(this.player.level() instanceof ServerLevel sl)) {
            body.run();
            return;
        }
        if (AsyncIslandPlayerTicks.inPacketReplay(this.player)) {
            if (!AsyncIslandPlayerTicks.ownsPacketInteractionTarget(this.player, chunkPos)) {
                if (clientSelectedTarget) {
                    // Vanilla rejects an out-of-reach BlockPos. The wire value is
                    // not an internal ownership invariant and must never select W.
                    return;
                }
                throw com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks
                        .packetInteractionFailure(
                                "A5 source-local packet left its claimed island");
            }
            body.run();
            return;
        }
        RegionizedServer runtime = RegionScheduler.forLevel(sl);
        if (runtime == null || !runtime.asyncActive) {
            RegionScheduler.runSuccessBodyIfHealthy(body);
            return;
        }
        if (runtime.currentThreadHoldsAllClaims()) {
            // Same ACK ordering as the claimed path below, while every island is held.
            MainPacketBlockCorrections.run(this.player, sl, () -> RegionScheduler.runSuccessBodyIfHealthy(body));
            return;
        }
        IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(chunkPos);
        if (owner == null) {
            RegionScheduler.runSuccessBodyIfHealthy(body);
            return;
        }
        // The claim wait can outlive this session (disconnect, respawn, level
        // change, island retire). Revalidate the exact player/listener/venue
        // binding after the claim before running the body. Mount/dismount of
        // the same live player is not a session change: the body still runs,
        // as vanilla would, so sequence acks and container state stay in sync.
        ServerPlayer expected = this.player;
        boolean release = IslandCommands.mainClaimScoped(owner);
        Throwable failure = null;
        try {
            if (this.player == expected
                    && expected.connection == (Object) this
                    && expected.level() == sl
                    && RegionScheduler.forLevel(sl) == runtime
                    && runtime.islandOwnerOfChunk(chunkPos) == owner
                    && !owner.retired) {
                // The island publishes its holders at its own chunk slot, which can come
                // after this listener's block-change ACK. While Main still holds the island,
                // publish only the marks this body introduced, to their watchers and the
                // actor. Publishing the island's pending holders here instead sent a moving
                // piston's final block at Main's phase, up to a tick early
                // (MainPacketBlockCorrections).
                MainPacketBlockCorrections.run(expected, sl, () -> RegionScheduler.runSuccessBodyIfHealthy(body));
            }
        } catch (Throwable bodyFailure) {
            failure = RegionScheduler.publishFatalAndSelectWinner(bodyFailure);
        }
        try {
            if (release) IslandCommands.mainRelease(owner);
        } catch (Throwable cleanupFailure) {
            failure = RegionScheduler.publishFatalAndSelectWinner(
                    FailStops.mergeFailure(failure, cleanupFailure));
        }
        if (failure != null) IslandCommands.publishAndPropagate(failure);
    }

    /**
     * Resolve client-selected entity ids in the venue that already owns the source
     * player. Raw Netty entry performs no lookup and reaches vanilla's requeue.
     * Island replay accepts only a stable target in the exact claimed island; stale
     * or foreign ids are benign input rejection. Physical Main retains source and
     * target claims and revalidates the resolved identity after a target wait.
     */
    private void withEntityOwner(int entityId, Runnable body) {
        if (fabrolia$rawEntry()) {
            body.run();
            return;
        }
        if (!(this.player.level() instanceof ServerLevel level)) {
            body.run();
            return;
        }
        if (AsyncIslandPlayerTicks.inPacketReplay(this.player)) {
            Entity target = level.getEntityOrPart(entityId);
            if (target == null) {
                // Vanilla still updates source-player interaction state for an
                // absent id; no world target exists outside the claimed venue.
                body.run();
                return;
            }
            if (target.level() != level
                    || !com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks
                    .ownsPacketInteractionTarget(
                            this.player, target.chunkPosition().pack())) {
                return;
            }
            Entity current = level.getEntityOrPart(entityId);
            if (current != target || current.level() != level
                    || this.player.level() != level
                    || !com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks
                    .ownsPacketInteractionTarget(
                            this.player, current.chunkPosition().pack())) {
                return;
            }
            if (current instanceof ServerPlayer) {
                throw AsyncIslandPlayerTicks.packetInteractionFailure(
                        "player-target interaction entered an island packet body");
            }
            body.run();
            return;
        }

        RegionizedServer runtime = RegionScheduler.forLevel(level);
        if (runtime == null || !runtime.asyncActive) {
            RegionScheduler.runSuccessBodyIfHealthy(body);
            return;
        }
        if (runtime.currentThreadHoldsAllClaims()) {
            Entity target = level.getEntityOrPart(entityId);
            if (target == null
                    || (target.level() == level
                    && runtime.islandOwnerOfChunk(target.chunkPosition().pack())
                    == runtime.islandOwnerOfChunk(this.player.chunkPosition().pack()))) {
                RegionScheduler.runSuccessBodyIfHealthy(body);
            }
            return;
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            Entity target = level.getEntityOrPart(entityId);
            if (target == null) {
                withPlayerOwner(body);
                return;
            }
            if (target.level() != level || this.player.level() != level) return;
            IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(target.chunkPosition().pack());
            IslandRegistry.PIsland playerOwner = runtime.islandOwnerOfChunk(this.player.chunkPosition().pack());
            if (owner != playerOwner) return;
            if (target instanceof ServerPlayer) {
                AsyncIslandPlayerTicks.runFencedMainMutation(
                        "player-target entity interaction", () -> withEntityOwner(entityId, body));
                return;
            }
            if (owner == null) {
                RegionScheduler.runSuccessBodyIfHealthy(body);
                return;
            }
            // Main may already hold this island (a batched Main drain): the
            // state is quiescent for us then, and a second claim never succeeds.
            boolean claimed = IslandCommands.mainClaimScoped(owner);
            boolean bodyRan = false;
            Throwable failure = null;
            try {
                Entity current = level.getEntityOrPart(entityId);
                if (current == target && current.level() == level && !owner.retired
                        && runtime.islandOwnerOfChunk(current.chunkPosition().pack()) == owner
                        && this.player.level() == level
                        && runtime.islandOwnerOfChunk(this.player.chunkPosition().pack()) == owner) {
                    RegionScheduler.runSuccessBodyIfHealthy(body);
                    bodyRan = true;
                }
            } catch (Throwable bodyFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(bodyFailure);
            }
            if (claimed) {
                try {
                    IslandCommands.mainRelease(owner);
                } catch (Throwable cleanupFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(
                            FailStops.mergeFailure(failure, cleanupFailure));
                }
            }
            if (failure != null) IslandCommands.publishAndPropagate(failure);
            if (bodyRan) return;
        }
    }
}
