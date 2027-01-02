package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.*;
import net.minecraft.network.protocol.cookie.ServerboundCookieResponsePacket;
import net.minecraft.network.protocol.game.*;
import net.minecraft.network.protocol.ping.ServerboundPingRequestPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;

import java.util.Map;
import java.util.Set;

/**
 * Exact-class ingress policy for an A5-owned play listener.
 *
 * <p>Only audited vanilla 26.3 handlers enter {@link Lane#ISLAND_FIFO}; new, subclassed, loader, or mod
 * packets fail closed to {@link Lane#MAIN_FIFO}. Class literals are required so Loom/NeoForge remap them
 * in bytecode (class-name strings would silently route everything to Main in production).
 *
 * <p>Callers classify and commit while holding the listener's {@code PlayerState} monitor. A Main entry
 * creates an ordered FIFO boundary blocking new island reservations until older island packets and the
 * consecutive Main prefix finish.
 */
public final class AsyncIslandPacketPolicy {
    public enum Lane { ISLAND_FIFO, MAIN_FIFO }

    private static final Lane I = Lane.ISLAND_FIFO;
    private static final Lane M = Lane.MAIN_FIFO;
    /** Vanilla's horizontal client position clamp. */
    private static final double MAX_POSITION = 3.0E7;

    /** All 61 declared + 5 inherited serverbound handlers on {@code ServerGamePacketListenerImpl} in 26.3. */
    private static final Map<Class<?>, Lane> AUDITED_26_3 = Map.ofEntries(
            Map.entry(ServerboundPlayerInputPacket.class, I),
            Map.entry(ServerboundMoveVehiclePacket.class, I),
            Map.entry(ServerboundAcceptTeleportationPacket.class, I),
            Map.entry(ServerboundPlayerLoadedPacket.class, I),

            Map.entry(ServerboundRecipeBookSeenRecipePacket.class, I),
            Map.entry(ServerboundSelectBundleItemPacket.class, I),
            Map.entry(ServerboundRecipeBookChangeSettingsPacket.class, I),
            Map.entry(ServerboundSeenAdvancementsPacket.class, I),

            // Commands and operator-controlled world state stay Main.
            Map.entry(ServerboundCommandSuggestionPacket.class, M),
            Map.entry(ServerboundSetCommandBlockPacket.class, M),
            Map.entry(ServerboundSetCommandMinecartPacket.class, M),

            // Pick/tag requests read arbitrary world state.
            Map.entry(ServerboundPickItemFromBlockPacket.class, M),
            Map.entry(ServerboundPickItemFromEntityPacket.class, M),

            Map.entry(ServerboundRenameItemPacket.class, I),
            Map.entry(ServerboundSetBeaconPacket.class, I),

            Map.entry(ServerboundSetGameRulePacket.class, M),
            Map.entry(ServerboundSetStructureBlockPacket.class, M),
            Map.entry(ServerboundSetTestBlockPacket.class, M),
            Map.entry(ServerboundTestInstanceBlockActionPacket.class, M),
            Map.entry(ServerboundSetJigsawBlockPacket.class, M),
            Map.entry(ServerboundJigsawGeneratePacket.class, M),

            Map.entry(ServerboundSelectTradePacket.class, I),

            // Async text filtering on server executor.
            Map.entry(ServerboundEditBookPacket.class, M),
            Map.entry(ServerboundEntityTagQueryPacket.class, M),
            Map.entry(ServerboundContainerSlotStateChangedPacket.class, I),
            Map.entry(ServerboundBlockEntityTagQueryPacket.class, M),

            // Concrete subclasses required because exact-class lookup does not match abstract MovePlayerPacket.
            Map.entry(ServerboundMovePlayerPacket.Pos.class, I),
            Map.entry(ServerboundMovePlayerPacket.Rot.class, I),
            Map.entry(ServerboundMovePlayerPacket.PosRot.class, I),
            Map.entry(ServerboundMovePlayerPacket.StatusOnly.class, I),
            Map.entry(ServerboundPlayerActionPacket.class, I),
            // Both are refined on the owner side before entering the handler.
            Map.entry(ServerboundUseItemOnPacket.class, I),
            Map.entry(ServerboundUseItemPacket.class, I),

            // Spectator/cross-world teleport can change spatial owner.
            Map.entry(ServerboundTeleportToEntityPacket.class, M),

            Map.entry(ServerboundPaddleBoatPacket.class, I),
            Map.entry(ServerboundSetCarriedItemPacket.class, I),

            // Signed chat state, commands, and broadcasts stay Main.
            Map.entry(ServerboundChatPacket.class, M),
            Map.entry(ServerboundChatCommandPacket.class, M),
            Map.entry(ServerboundChatCommandSignedPacket.class, M),
            Map.entry(ServerboundChatAckPacket.class, M),

            Map.entry(ServerboundPunchPacket.class, I),
            Map.entry(ServerboundPlayerCommandPacket.class, I),
            Map.entry(ServerboundPingRequestPacket.class, I),
            // Replay wrapper validates entity ID against claimed island; stale/foreign IDs are benign drops.
            Map.entry(ServerboundAttackPacket.class, I),
            Map.entry(ServerboundInteractPacket.class, I),

            Map.entry(ServerboundSpectatorActionPacket.class, M),
            Map.entry(ServerboundClientCommandPacket.class, M),

            Map.entry(ServerboundContainerClosePacket.class, I),
            Map.entry(ServerboundContainerClickPacket.class, I),
            Map.entry(ServerboundPlaceRecipePacket.class, I),
            Map.entry(ServerboundContainerButtonClickPacket.class, I),
            Map.entry(ServerboundSetCreativeModeSlotPacket.class, I),

            // Async sign text filtering.
            Map.entry(ServerboundSignUpdatePacket.class, M),
            Map.entry(ServerboundPlayerAbilitiesPacket.class, I),

            Map.entry(ServerboundClientInformationPacket.class, M),
            Map.entry(ServerboundChangeDifficultyPacket.class, M),
            Map.entry(ServerboundChangeGameModePacket.class, M),
            Map.entry(ServerboundLockDifficultyPacket.class, M),
            Map.entry(ServerboundChatSessionUpdatePacket.class, M),

            // Protocol/listener replacement must run on physical Main.
            Map.entry(ServerboundConfigurationAcknowledgedPacket.class, M),

            // Island records a bounded ACK intent; Main drains it at sendNextChunks before ChunkDelivery state.
            Map.entry(ServerboundChunkBatchReceivedPacket.class, I),

            // Keep requestedDebugSubscriptions writes on Main so LevelDebugSynchronizers.tick has no TOCTOU.
            Map.entry(ServerboundDebugSubscriptionRequestPacket.class, M),

            // Extensible mod hook.
            Map.entry(ServerboundCustomPayloadPacket.class, M),

            Map.entry(ServerboundClientTickEndPacket.class, I),

            // Inherited from ServerCommonPacketListenerImpl.
            Map.entry(ServerboundKeepAlivePacket.class, I),
            Map.entry(ServerboundPongPacket.class, I),
            Map.entry(ServerboundCustomClickActionPacket.class, M),
            Map.entry(ServerboundResourcePackPacket.class, M),
            Map.entry(ServerboundCookieResponsePacket.class, M)
    );

    private static final Set<Class<?>> MENU_PACKETS = Set.of(
            ServerboundContainerClickPacket.class, ServerboundContainerClosePacket.class,
            ServerboundContainerButtonClickPacket.class, ServerboundContainerSlotStateChangedPacket.class,
            ServerboundSelectTradePacket.class, ServerboundPlaceRecipePacket.class,
            ServerboundRenameItemPacket.class, ServerboundSetBeaconPacket.class,
            ServerboundSelectBundleItemPacket.class);

    private AsyncIslandPacketPolicy() {}

    public static Lane classify(Packet<?> packet) {
        // Refusing a click later would hand the whole tick of the player to Main.
        if (packet instanceof ServerboundUseItemOnPacket && IslandBlockUse.onMain()) return M;
        return packet == null ? M : classifyType(packet.getClass());
    }

    /** Exact-class lookup (not assignability) is the fail-closed boundary. */
    public static Lane classifyType(Class<?> packetType) {
        return packetType == null ? M : AUDITED_26_3.getOrDefault(packetType, M);
    }

    public static boolean usesMainFifo(Packet<?> packet) {
        return classify(packet) == M;
    }

    /**
     * Owner-only refinement just before {@code packet.handle}, never at Netty ingress.
     * Cross-player interactions, remote fishing rods, remote-block menus, and steps leaving {@code island}
     * require a whole fenced Main packet.
     */
    static boolean requiresMainInteraction(Packet<?> packet, ServerPlayer player, IslandRegistry.PIsland island) {
        if (packet instanceof ServerboundMovePlayerPacket move) {
            return move.hasPosition()
                    // Vanilla ignores movement until the client acknowledges a pending teleport.
                    && !(player.connection instanceof AsyncIslandListenerAccess listener && listener.fabrolia$awaitsTeleport())
                    && leavesIsland(move.getX(0.0), move.getZ(0.0), player, island);
        }
        if (packet instanceof ServerboundAcceptTeleportationPacket answer) {
            return leavesIsland(answer.x(), answer.z(), player, island);
        }
        if (MENU_PACKETS.contains(packet.getClass())) return PlayerRemoteState.remoteMenuOpen(player);
        if (packet instanceof ServerboundUseItemOnPacket use) {
            return !IslandBlockUse.local(use, player, island);
        }
        if (packet instanceof ServerboundUseItemPacket use) {
            if (AsyncIslandPlayerTicks.inPacketReplay(player)
                    && player.getItemInHand(use.hand()).getItem() == Items.WATER_BUCKET) {
                return !IslandBlockUse.localWater(player, island);
            }
            return player.fishing != null && player.getItemInHand(use.hand()).getItem() instanceof FishingRodItem;
        }
        if (packet instanceof ServerboundInteractPacket interact) {
            return player.level() instanceof ServerLevel level
                    && level.getEntityOrPart(interact.entityId()) instanceof ServerPlayer;
        }
        if (packet instanceof ServerboundAttackPacket attack) {
            return player.level() instanceof ServerLevel level
                    && level.getEntityOrPart(attack.entityId()) instanceof ServerPlayer;
        }
        return false;
    }

    /**
     * Even a refused or game-rule-exempt client step reads its target chunk and lands on its block,
     * so any move outside {@code island} is handed to Main.
     */
    private static boolean leavesIsland(double x, double z, ServerPlayer player, IslandRegistry.PIsland island) {
        RegionizedServer runtime = RegionScheduler.forLevel(player.level());
        return runtime == null || runtime.islandOwnerOfChunk(ChunkPos.pack(
                SectionPos.posToSectionCoord(Math.clamp(x, -MAX_POSITION, MAX_POSITION)),
                SectionPos.posToSectionCoord(Math.clamp(z, -MAX_POSITION, MAX_POSITION)))) != island;
    }

    static Map<Class<?>, Lane> auditedPolicies() {
        return AUDITED_26_3;
    }

    static Set<Class<?>> auditedPacketTypes() {
        return AUDITED_26_3.keySet();
    }

    static Set<Class<?>> menuPackets() {
        return MENU_PACKETS;
    }
}
