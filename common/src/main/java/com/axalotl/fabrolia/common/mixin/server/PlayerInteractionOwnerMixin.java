package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.MainPacketBlockCorrections;
import com.axalotl.fabrolia.common.regions.PlayerRemoteState;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.FilteredText;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

/**
 * World-mutation packet handlers retain source/target island claims. Island replay validates its
 * already-claimed venue and never blocks on Main; raw Netty entry defers to vanilla requeue.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class PlayerInteractionOwnerMixin implements PlayerRemoteState.PayloadOwner {

    @Shadow public ServerPlayer player;

    private boolean fabrolia$rawEntry() {
        return !AsyncIslandPlayerTicks.inPacketReplay()
                && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(
                        ((ServerCommonPacketListenerAccessor) this).fabrolia$getServer());
    }

    @WrapMethod(method = "handleUseItemOn")
    private void fabrolia$ownUseItemOn(ServerboundUseItemOnPacket packet, Operation<Void> original) {
        if (!fabrolia$rawEntry() && this.player.isSpectator()
                && !AsyncIslandPlayerTicks.inPacketReplay(this.player)) {
            // Spectator block use can trigger a cross-dimension portal teleport outside the clicked island.
            AsyncIslandPlayerTicks.runVanillaPacketBody(
                    body -> AsyncIslandPlayerTicks.runFencedMainMutation("spectator block use", body),
                    () -> original.call(packet));
            return;
        }
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOwner(ChunkPos.pack(packet.hitResult().getBlockPos()), true, body),
                () -> original.call(packet));
    }

    /** Spectator teleports arrive in MAIN phase where player-lifecycle fencing is a no-op; fence lookup and teleport. */
    @WrapMethod(method = "handleTeleportToEntityPacket")
    private void fabrolia$fenceTeleportToEntity(
            ServerboundTeleportToEntityPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(body -> {
            if (fabrolia$rawEntry() || !this.player.isSpectator()) body.run();
            else AsyncIslandPlayerTicks.runFencedMainMutation("spectator entity teleport", body);
        }, () -> original.call(packet));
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

    /** Only destroy-block actions use packet.getPos(); all other actions are player-local (dummy wire pos). */
    private long fabrolia$playerActionOwnerChunk(
            ServerboundPlayerActionPacket packet, ServerboundPlayerActionPacket.Action action) {
        if (fabrolia$isDestroyBlockAction(action)) return ChunkPos.pack(packet.getPos());
        if (action == ServerboundPlayerActionPacket.Action.STAB
                || action == ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND
                || action == ServerboundPlayerActionPacket.Action.DROP_ITEM
                || action == ServerboundPlayerActionPacket.Action.DROP_ALL_ITEMS
                || action == ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM
                || action == ServerboundPlayerActionPacket.Action.CANCEL_USE_ITEM) {
            return this.player.chunkPosition().pack();
        }
        throw AsyncIslandPlayerTicks.packetInteractionFailure("unknown 26.4 player action owner: " + action);
    }

    private static boolean fabrolia$isDestroyBlockAction(ServerboundPlayerActionPacket.Action action) {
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

    @WrapMethod(method = "handleAttack")
    private void fabrolia$ownAttack(ServerboundAttackPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withEntityOwner(packet.entityId(), body), () -> original.call(packet));
    }

    @WrapMethod(method = "handleMoveVehicle")
    private void fabrolia$ownMoveVehicle(ServerboundMoveVehiclePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withVehicleOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handlePaddleBoat")
    private void fabrolia$ownPaddleBoat(ServerboundPaddleBoatPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withVehicleOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handlePlayerInput")
    private void fabrolia$ownPlayerInput(ServerboundPlayerInputPacket packet, Operation<Void> original) {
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

    @WrapMethod(method = "handlePlayerCommand")
    private void fabrolia$ownPlayerCommand(ServerboundPlayerCommandPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withPlayerOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handlePickItemFromBlock")
    private void fabrolia$ownPickBlock(ServerboundPickItemFromBlockPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOwner(ChunkPos.pack(packet.pos()), body), () -> original.call(packet));
    }

    @WrapMethod(method = "handlePickItemFromEntity")
    private void fabrolia$ownPickEntity(ServerboundPickItemFromEntityPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withEntityOwner(packet.id(), body), () -> original.call(packet));
    }

    @WrapMethod(method = "handleEntityTagQuery")
    private void fabrolia$ownEntityTagQuery(ServerboundEntityTagQueryPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withEntityOwner(packet.getEntityId(), body), () -> original.call(packet));
    }

    @WrapMethod(method = "handleSetCreativeModeSlot")
    private void fabrolia$ownCreativeSlot(ServerboundSetCreativeModeSlotPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withPlayerOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handleContainerButtonClick")
    private void fabrolia$ownButtonClick(ServerboundContainerButtonClickPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handleSelectTrade")
    private void fabrolia$ownSelectTrade(ServerboundSelectTradePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handlePlaceRecipe")
    private void fabrolia$ownPlaceRecipe(ServerboundPlaceRecipePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handleRenameItem")
    private void fabrolia$ownRenameItem(ServerboundRenameItemPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handleSetBeaconPacket")
    private void fabrolia$ownSetBeacon(ServerboundSetBeaconPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handleContainerClose")
    private void fabrolia$ownContainerClose(ServerboundContainerClosePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    @WrapMethod(method = "handleContainerSlotStateChanged")
    private void fabrolia$ownSlotState(ServerboundContainerSlotStateChangedPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    /** Rewrites the bundle from an earlier read: unowned, items another player took out meanwhile would come back. */
    @WrapMethod(method = "handleBundleItemSelectedPacket")
    private void fabrolia$ownBundleSelection(ServerboundSelectBundleItemPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(this::withMenuOwner, () -> original.call(packet));
    }

    /** Claim menu island for mod payloads while a container menu is open; others claim on demand via
     *  {@link ForeignMainWork}. */
    @WrapMethod(method = "handleCustomPayload")
    private void fabrolia$guardPayload(ServerboundCustomPayloadPacket packet, Operation<Void> original) {
        fabrolia$ownMenuPayload(packet.payload(), () -> original.call(packet));
    }

    @Override
    public void fabrolia$ownMenuPayload(CustomPacketPayload payload, Runnable handler) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(body -> {
            if (fabrolia$rawEntry() || this.player.containerMenu == this.player.inventoryMenu) body.run();
            else withMenuOwner(body);
        }, () -> ForeignMainWork.runPacket(payload, this.player, handler));
    }

    /** Claim at the deferred main-thread sign write after async chat filtering, not in handleSignUpdate. */
    @WrapMethod(method = "updateSignText")
    private void fabrolia$ownSignText(
            ServerboundSignUpdatePacket packet, List<FilteredText> lines, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOwner(ChunkPos.pack(packet.pos()), body), () -> original.call(packet, lines));
    }

    // Operator-only handlers: non-operators are ignored by vanilla, so only operators claim/fence.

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

    @WrapMethod(method = "handleBlockEntityTagQuery")
    private void fabrolia$ownBlockTagQuery(ServerboundBlockEntityTagQueryPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorBlock(packet.getPos(), body), () -> original.call(packet));
    }

    /** SAVE, LOAD and DETECT reach up to 48 blocks around the structure block. */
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

    /** The cart may have left the player's island since the screen opened. */
    @WrapMethod(method = "handleSetCommandMinecart")
    private void fabrolia$fenceCommandMinecart(ServerboundSetCommandMinecartPacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorFence("command block minecart screen", body), () -> original.call(packet));
    }

    @WrapMethod(method = "handleSetGameRule")
    private void fabrolia$fenceGameRules(ServerboundSetGameRulePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorFence("game rule screen", body), () -> original.call(packet));
    }

    @WrapMethod(method = "handleChangeGameMode")
    private void fabrolia$fenceGameMode(ServerboundChangeGameModePacket packet, Operation<Void> original) {
        AsyncIslandPlayerTicks.runVanillaPacketBody(
                body -> withOperatorFence("game mode switcher", body), () -> original.call(packet));
    }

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

    /** The statistics screen empties the changed set that the island adds to; a respawn ends with changes to a new
     *  player that islands may already see. */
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

    private void withRespawnFence(Runnable body) {
        if (fabrolia$rawEntry() || !this.player.wonGame && this.player.getHealth() > 0.0F) body.run();
        else AsyncIslandPlayerTicks.runFencedMainMutation("a player's respawn", body);
    }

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

    private boolean fabrolia$operator() {
        return this.player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
    }

    /** Active hook retrieve can touch a hook in another island; fence it on Main. */
    private boolean fabrolia$routeFishingRetrieve(ServerboundUseItemPacket packet, Runnable retrieve) {
        if (fabrolia$rawEntry()) return false;
        if (this.player.fishing == null
                || !(this.player.getItemInHand(packet.hand()).getItem() instanceof FishingRodItem)) {
            return false;
        }
        if (AsyncIslandPlayerTicks.inPacketReplay(this.player)) {
            throw AsyncIslandPlayerTicks.packetInteractionFailure(
                    "fishing retrieval entered an island packet body");
        }
        if (!IslandCommands.requiresMainFence()) return false;
        AsyncIslandPlayerTicks.runFencedMainMutation("fishing-rod retrieve", retrieve);
        return true;
    }

    /** Fence menu packets whose open container reaches outside the player's own island: a same-level teleport leaves
     *  the menu open until the next player tick, and mods link storage. Island admission refuses such a player. */
    private void withMenuOwner(Runnable body) {
        if (!fabrolia$rawEntry()
                && (PlayerRemoteState.reachesOutsideOwnIsland(this.player)
                || PlayerRemoteState.menuReachesLinkedIsland(this.player))) {
            if (AsyncIslandPlayerTicks.inPacketReplay(this.player)) {
                throw AsyncIslandPlayerTicks.packetInteractionFailure(
                        "A5 menu packet reached another island inside an island packet body");
            }
            AsyncIslandPlayerTicks.runFencedMainMutation(PlayerRemoteState.FENCE_MENU_PACKET, body);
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
                // Vanilla rejects an out-of-reach position: a client value must never stop the server.
                if (clientSelectedTarget) return;
                throw AsyncIslandPlayerTicks.packetInteractionFailure(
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
            MainPacketBlockCorrections.run(this.player, sl, () -> RegionScheduler.runSuccessBodyIfHealthy(body));
            return;
        }
        IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(chunkPos);
        if (owner == null) {
            RegionScheduler.runSuccessBodyIfHealthy(body);
            return;
        }
        // Revalidate session/level/owner after claim wait; mount/dismount still runs as in vanilla.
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
                // Before the ACK, publish only the marks of this body: the island's own pending holders wait for
                // its chunk slot, or a moving piston's final block would go out up to a tick early.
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
     * Resolve client entity ids under source/target ownership: island replay accepts only stable
     * targets in the claimed island; Main claims and revalidates after waiting.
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
                // Vanilla still updates the player's interaction state for an absent id.
                body.run();
                return;
            }
            if (target.level() != level
                    || !AsyncIslandPlayerTicks.ownsPacketInteractionTarget(
                            this.player, target.chunkPosition().pack())) {
                return;
            }
            Entity current = level.getEntityOrPart(entityId);
            if (current != target || current.level() != level
                    || this.player.level() != level
                    || !AsyncIslandPlayerTicks.ownsPacketInteractionTarget(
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
