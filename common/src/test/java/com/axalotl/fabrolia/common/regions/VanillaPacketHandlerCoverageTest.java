package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.security.MessageDigest;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClassBytes;

/**
 * Exact Minecraft 26.3 packet-entry census. This is deliberately two-way:
 * adding, removing, renaming or changing the descriptor of any handler fails
 * until its vanilla threading/ordering policy is reviewed and classified.
 */
class VanillaPacketHandlerCoverageTest {

    private enum Policy { ENSURED_MAIN, INTENTIONAL_DIRECT }

    private record Expected(String descriptor, Policy policy) {}

    private static final String GAME = "net/minecraft/network/protocol/game/";
    private static final String COMMON = "net/minecraft/network/protocol/common/";

    private static final String DECLARED = """
            handlePlayerInput|net/minecraft/network/protocol/game/ServerboundPlayerInputPacket|E
            handleMoveVehicle|net/minecraft/network/protocol/game/ServerboundMoveVehiclePacket|E
            handleAcceptTeleportPacket|net/minecraft/network/protocol/game/ServerboundAcceptTeleportationPacket|E
            handleAcceptPlayerLoad|net/minecraft/network/protocol/game/ServerboundPlayerLoadedPacket|E
            handleRecipeBookSeenRecipePacket|net/minecraft/network/protocol/game/ServerboundRecipeBookSeenRecipePacket|E
            handleBundleItemSelectedPacket|net/minecraft/network/protocol/game/ServerboundSelectBundleItemPacket|E
            handleRecipeBookChangeSettingsPacket|net/minecraft/network/protocol/game/ServerboundRecipeBookChangeSettingsPacket|E
            handleSeenAdvancements|net/minecraft/network/protocol/game/ServerboundSeenAdvancementsPacket|E
            handleCustomCommandSuggestions|net/minecraft/network/protocol/game/ServerboundCommandSuggestionPacket|D
            handleSetCommandBlock|net/minecraft/network/protocol/game/ServerboundSetCommandBlockPacket|E
            handleSetCommandMinecart|net/minecraft/network/protocol/game/ServerboundSetCommandMinecartPacket|E
            handlePickItemFromBlock|net/minecraft/network/protocol/game/ServerboundPickItemFromBlockPacket|E
            handlePickItemFromEntity|net/minecraft/network/protocol/game/ServerboundPickItemFromEntityPacket|E
            handleRenameItem|net/minecraft/network/protocol/game/ServerboundRenameItemPacket|E
            handleSetBeaconPacket|net/minecraft/network/protocol/game/ServerboundSetBeaconPacket|E
            handleSetGameRule|net/minecraft/network/protocol/game/ServerboundSetGameRulePacket|E
            handleSetStructureBlock|net/minecraft/network/protocol/game/ServerboundSetStructureBlockPacket|E
            handleSetTestBlock|net/minecraft/network/protocol/game/ServerboundSetTestBlockPacket|E
            handleTestInstanceBlockAction|net/minecraft/network/protocol/game/ServerboundTestInstanceBlockActionPacket|E
            handleSetJigsawBlock|net/minecraft/network/protocol/game/ServerboundSetJigsawBlockPacket|E
            handleJigsawGenerate|net/minecraft/network/protocol/game/ServerboundJigsawGeneratePacket|E
            handleSelectTrade|net/minecraft/network/protocol/game/ServerboundSelectTradePacket|E
            handleEditBook|net/minecraft/network/protocol/game/ServerboundEditBookPacket|D
            handleEntityTagQuery|net/minecraft/network/protocol/game/ServerboundEntityTagQueryPacket|E
            handleContainerSlotStateChanged|net/minecraft/network/protocol/game/ServerboundContainerSlotStateChangedPacket|E
            handleBlockEntityTagQuery|net/minecraft/network/protocol/game/ServerboundBlockEntityTagQueryPacket|E
            handleMovePlayer|net/minecraft/network/protocol/game/ServerboundMovePlayerPacket|E
            handlePlayerAction|net/minecraft/network/protocol/game/ServerboundPlayerActionPacket|E
            handleUseItemOn|net/minecraft/network/protocol/game/ServerboundUseItemOnPacket|E
            handleUseItem|net/minecraft/network/protocol/game/ServerboundUseItemPacket|E
            handleTeleportToEntityPacket|net/minecraft/network/protocol/game/ServerboundTeleportToEntityPacket|E
            handlePaddleBoat|net/minecraft/network/protocol/game/ServerboundPaddleBoatPacket|E
            handleSetCarriedItem|net/minecraft/network/protocol/game/ServerboundSetCarriedItemPacket|E
            handleChat|net/minecraft/network/protocol/game/ServerboundChatPacket|D
            handleChatCommand|net/minecraft/network/protocol/game/ServerboundChatCommandPacket|D
            handleSignedChatCommand|net/minecraft/network/protocol/game/ServerboundChatCommandSignedPacket|D
            handleChatAck|net/minecraft/network/protocol/game/ServerboundChatAckPacket|D
            handlePunch|net/minecraft/network/protocol/game/ServerboundPunchPacket|E
            handlePlayerCommand|net/minecraft/network/protocol/game/ServerboundPlayerCommandPacket|E
            handlePingRequest|net/minecraft/network/protocol/ping/ServerboundPingRequestPacket|D
            handleAttack|net/minecraft/network/protocol/game/ServerboundAttackPacket|E
            handleInteract|net/minecraft/network/protocol/game/ServerboundInteractPacket|E
            handleSpectatorAction|net/minecraft/network/protocol/game/ServerboundSpectatorActionPacket|E
            handleClientCommand|net/minecraft/network/protocol/game/ServerboundClientCommandPacket|E
            handleContainerClose|net/minecraft/network/protocol/game/ServerboundContainerClosePacket|E
            handleContainerClick|net/minecraft/network/protocol/game/ServerboundContainerClickPacket|E
            handlePlaceRecipe|net/minecraft/network/protocol/game/ServerboundPlaceRecipePacket|E
            handleContainerButtonClick|net/minecraft/network/protocol/game/ServerboundContainerButtonClickPacket|E
            handleSetCreativeModeSlot|net/minecraft/network/protocol/game/ServerboundSetCreativeModeSlotPacket|E
            handleSignUpdate|net/minecraft/network/protocol/game/ServerboundSignUpdatePacket|D
            handlePlayerAbilities|net/minecraft/network/protocol/game/ServerboundPlayerAbilitiesPacket|E
            handleClientInformation|net/minecraft/network/protocol/common/ServerboundClientInformationPacket|E
            handleChangeDifficulty|net/minecraft/network/protocol/game/ServerboundChangeDifficultyPacket|E
            handleChangeGameMode|net/minecraft/network/protocol/game/ServerboundChangeGameModePacket|E
            handleLockDifficulty|net/minecraft/network/protocol/game/ServerboundLockDifficultyPacket|E
            handleChatSessionUpdate|net/minecraft/network/protocol/game/ServerboundChatSessionUpdatePacket|E
            handleConfigurationAcknowledged|net/minecraft/network/protocol/game/ServerboundConfigurationAcknowledgedPacket|D
            handleChunkBatchReceived|net/minecraft/network/protocol/game/ServerboundChunkBatchReceivedPacket|E
            handleDebugSubscriptionRequest|net/minecraft/network/protocol/game/ServerboundDebugSubscriptionRequestPacket|E
            handleCustomPayload|net/minecraft/network/protocol/common/ServerboundCustomPayloadPacket|E
            handleClientTickEnd|net/minecraft/network/protocol/game/ServerboundClientTickEndPacket|E
            """;

    private static final String INHERITED = """
            handleKeepAlive|net/minecraft/network/protocol/common/ServerboundKeepAlivePacket|D
            handlePong|net/minecraft/network/protocol/common/ServerboundPongPacket|D
            handleCustomClickAction|net/minecraft/network/protocol/common/ServerboundCustomClickActionPacket|E
            handleResourcePackResponse|net/minecraft/network/protocol/common/ServerboundResourcePackPacket|E
            handleCookieResponse|net/minecraft/network/protocol/cookie/ServerboundCookieResponsePacket|D
            """;

    @Test
    void exactDeclaredHandlersAndThreadPoliciesMatchMinecraft263() throws Exception {
        byte[] bytes = readClassBytes(ServerGamePacketListenerImpl.class);
        assertEquals("77904e59bac5ec870a6bad205ce6caf9b75d04f991e141ed5d450dbad5c0f848",
                hex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                "resolved ServerGamePacketListenerImpl is not the audited 26.4 class");

        ClassNode node = readClass(bytes);
        Map<String, Expected> expected = parse(DECLARED);
        Map<String, MethodNode> actual = publicPacketHandlers(node);
        assertEquals(61, actual.size());
        assertEquals(expected.keySet(), actual.keySet(),
                "new/removed/changed public handler requires explicit classification");

        for (Map.Entry<String, Expected> entry : expected.entrySet()) {
            MethodNode method = actual.get(entry.getKey());
            boolean ensures = callsPacketUtils(method);
            assertEquals(entry.getValue().policy == Policy.ENSURED_MAIN, ensures,
                    entry.getKey() + " vanilla PacketUtils policy changed");
        }
        // 26.3: command suggestions are queued to ServerCommandSuggestionsProvider
        // (drained from SGPLI.tick) instead of ensureRunningOnSameThread.
        // 26.4: handleCustomPayload ensures the server thread (the common handler
        // records the brand and mod list in ClientDebugInfo); Fabrolia's lane for it
        // was already MAIN_FIFO.
        assertEquals(52, expected.values().stream()
                .filter(e -> e.policy == Policy.ENSURED_MAIN).count());
        assertEquals(9, expected.values().stream()
                .filter(e -> e.policy == Policy.INTENTIONAL_DIRECT).count());
    }

    @Test
    void privateHelpersAndEffectiveInheritedSurfaceAreAlsoPinned() throws Exception {
        ClassNode game = readClass(readClassBytes(ServerGamePacketListenerImpl.class));
        Map<String, String> privateHandleMethods = new TreeMap<>();
        for (MethodNode method : game.methods) {
            if (method.name.startsWith("handle") && (method.access & Opcodes.ACC_PUBLIC) == 0) {
                privateHandleMethods.put(method.name, method.desc);
            }
        }
        // 26.3 extracted handleMovePlayer's body into handlePlayerPositionChange
        // (also reached from handleAcceptTeleportPacket).
        assertEquals(Map.of(
                "handleMessageDecodeFailure",
                "(Lnet/minecraft/network/chat/SignedMessageChain$DecodeException;)V",
                "handlePlayerKnownMovement", "(Lnet/minecraft/world/phys/Vec3;)V",
                "handlePlayerPositionChange", "(DDDFFZZ)V"),
                privateHandleMethods);

        ClassNode common = readClass(readClassBytes(ServerCommonPacketListenerImpl.class));
        Map<String, MethodNode> declared = publicPacketHandlers(game);
        Map<String, MethodNode> inherited = publicPacketHandlers(common);
        inherited.keySet().removeAll(declared.keySet());
        Map<String, Expected> expectedInherited = parse(INHERITED);
        assertEquals(expectedInherited.keySet(), inherited.keySet());
        assertEquals(66, declared.size() + inherited.size(),
                "effective public packet surface changed");
        for (Map.Entry<String, Expected> entry : expectedInherited.entrySet()) {
            assertEquals(entry.getValue().policy == Policy.ENSURED_MAIN,
                    callsPacketUtils(inherited.get(entry.getKey())), entry.getKey());
        }
    }

    /** A handler of the server thread that changes a block, or reads what is in it, takes the block's island. */
    @Test
    void everyHandlerThatTouchesABlockAsksForItsIsland() throws Exception {
        java.util.Set<String> touching = new java.util.TreeSet<>();
        for (MethodNode handler : publicPacketHandlers(readClass(readClassBytes(ServerGamePacketListenerImpl.class))).values()) {
            for (AbstractInsnNode insn : handler.instructions) {
                if (insn instanceof MethodInsnNode call && java.util.Set.of("getBlockEntity", "setBlock",
                        "sendBlockUpdated").contains(call.name)) touching.add(handler.name);
            }
        }
        assertEquals(java.util.Set.of("handleSetCommandBlock", "handleSetStructureBlock", "handleSetTestBlock",
                "handleTestInstanceBlockAction", "handleSetJigsawBlock", "handleJigsawGenerate",
                "handleBlockEntityTagQuery"), touching);

        touching.removeAll(ownerWraps().keySet());
        assertEquals(java.util.Set.of(), touching, "these run beside the island that ticks the block");
    }

    /**
     * A chest next to a player in a boat: Main handles that player's packets, the island those of the player
     * beside it. Two of them in the same menu at once make items or lose them.
     */
    @Test
    void everyHandlerOfTheOpenMenuAsksForItsIsland() throws Exception {
        java.util.Set<String> handlers = new java.util.TreeSet<>();
        java.util.Set<String> packets = new java.util.TreeSet<>();
        for (MethodNode handler : publicPacketHandlers(readClass(readClassBytes(ServerGamePacketListenerImpl.class))).values()) {
            for (AbstractInsnNode insn : handler.instructions) {
                if (insn instanceof org.objectweb.asm.tree.FieldInsnNode field && field.name.equals("containerMenu")
                        || insn instanceof MethodInsnNode call && call.name.equals("doCloseContainer")) {
                    handlers.add(handler.name);
                    packets.add(org.objectweb.asm.Type.getArgumentTypes(handler.desc)[0].getClassName());
                }
            }
        }
        assertTrue(handlers.contains("handleContainerClick") && handlers.contains("handleContainerClose")
                && handlers.contains("handleBundleItemSelectedPacket"), handlers.toString());

        Map<String, MethodNode> wraps = ownerWraps();
        for (String handler : handlers) {
            MethodNode wrap = wraps.get(handler);
            assertTrue(wrap != null, handler + " runs beside the island of the menu");
            boolean menuOwner = false;
            for (AbstractInsnNode insn : wrap.instructions) {
                if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode body) {
                    for (Object arg : body.bsmArgs) {
                        menuOwner |= arg instanceof org.objectweb.asm.Handle handle && handle.getName().equals("withMenuOwner");
                    }
                }
            }
            assertTrue(menuOwner, handler + " does not take the island of the menu");
        }
        java.util.Set<String> routed = new java.util.TreeSet<>();
        for (Class<?> packet : AsyncIslandPacketPolicy.menuPackets()) routed.add(packet.getName());
        assertEquals(packets, routed, "a menu of another island goes to Main");
    }

    /**
     * What Main handles beside the running islands. A new handler here needs a reason, or a wrapper in
     * {@code PlayerInteractionOwnerMixin}.
     */
    @Test
    void theHandlersThatRunBesideTheIslandsAreKnown() throws Exception {
        java.util.Set<String> unowned = new java.util.TreeSet<>();
        for (MethodNode handler : publicPacketHandlers(readClass(readClassBytes(ServerGamePacketListenerImpl.class))).values()) {
            Class<?> packet = Class.forName(org.objectweb.asm.Type.getArgumentTypes(handler.desc)[0].getClassName());
            // The four movement packets extend an abstract one.
            if (callsPacketUtils(handler) && !java.lang.reflect.Modifier.isAbstract(packet.getModifiers())
                    && AsyncIslandPacketPolicy.classifyType(packet) == AsyncIslandPacketPolicy.Lane.MAIN_FIFO) {
                unowned.add(handler.name);
            }
        }
        unowned.removeAll(ownerWraps().keySet());
        assertEquals(java.util.Set.of(
                // Its teleport takes the fence itself.
                "handleTeleportToEntityPacket",
                // Only the camera of a spectator.
                "handleSpectatorAction",
                // Fields that are written whole, and synced data whose change marks come last.
                "handleClientInformation",
                // Only updates requestedDebugSubscriptions on Main, avoiding a TOCTOU with LevelDebugSynchronizers.tick.
                "handleDebugSubscriptionRequest",
                // Chat keys: Main's alone.
                "handleChatSessionUpdate"), unowned);
    }

    /** Behind a packet that needs Main these run there too, and no wrapper of their handlers claims the island. */
    @Test
    void movementAndHotbarOnMainHoldTheIslandOfThePlayer() throws Exception {
        String ticks = com.axalotl.fabrolia.common.testsupport.TestSources.fabroliaSourceOrThrow(
                "common/regions/AsyncIslandPlayerTicks.java");
        int from = ticks.indexOf("private static boolean isOwnVenueIngressHead(");
        String heads = ticks.substring(from, ticks.indexOf("\n    }\n", from));
        for (String packet : java.util.List.of("ServerboundMovePlayerPacket", "ServerboundAcceptTeleportationPacket",
                "ServerboundSetCarriedItemPacket", "ServerboundMoveVehiclePacket", "ServerboundPaddleBoatPacket")) {
            assertTrue(heads.contains("packet instanceof " + packet), packet);
        }
        assertTrue(!heads.contains("isPassenger()"), "a rider's look sets the position, too");
        String claim = ticks.substring(ticks.indexOf("while (venue != null && venueClaim == null"),
                ticks.indexOf("Runnable body = () -> {", ticks.indexOf("while (venue != null && venueClaim == null")));
        int moved = claim.indexOf("IslandRegistry.PIsland now = ownVenueIsland(inbound, listener);");
        assertTrue(moved > claim.indexOf("IslandCommands.mainClaim(venue);")
                && claim.indexOf("venue = now;") > claim.indexOf("IslandCommands.mainRelease(venue);", moved),
                "a player whom the wait moved is handled under the claim of the new island");
        assertTrue(!heads.contains("ServerboundClientTickEndPacket"), "the end of a client tick waits for no island");
        assertTrue(ticks.contains("if (venueClaim != null && venueClaim != venue && !endsClientTick(inbound)) {"),
                "but it keeps the claim of the movement before it");
    }

    /** The handlers that {@code PlayerInteractionOwnerMixin} wraps. */
    private static Map<String, MethodNode> ownerWraps() throws Exception {
        Map<String, MethodNode> wrapped = new TreeMap<>();
        ClassNode owner = com.axalotl.fabrolia.common.testsupport.TestAsm.readClass(
                com.axalotl.fabrolia.common.mixin.server.PlayerInteractionOwnerMixin.class);
        for (MethodNode method : owner.methods) {
            var annotations = new java.util.ArrayList<org.objectweb.asm.tree.AnnotationNode>();
            if (method.visibleAnnotations != null) annotations.addAll(method.visibleAnnotations);
            if (method.invisibleAnnotations != null) annotations.addAll(method.invisibleAnnotations);
            for (var annotation : annotations) {
                if (annotation.desc.endsWith("/WrapMethod;")) {
                    for (Object name : (java.util.List<?>) annotation.values.get(1)) wrapped.put((String) name, method);
                }
            }
        }
        return wrapped;
    }

    private static Map<String, Expected> parse(String table) {
        Map<String, Expected> result = new TreeMap<>();
        for (String line : table.strip().split("\\R")) {
            String[] columns = line.strip().split("\\|");
            String descriptor = "(L" + columns[1] + ";)V";
            Expected old = result.put(columns[0] + descriptor,
                    new Expected(descriptor, columns[2].equals("E")
                            ? Policy.ENSURED_MAIN : Policy.INTENTIONAL_DIRECT));
            assertEquals(null, old, "duplicate policy row " + line);
        }
        return result;
    }

    private static Map<String, MethodNode> publicPacketHandlers(ClassNode node) {
        Map<String, MethodNode> result = new TreeMap<>();
        for (MethodNode method : node.methods) {
            if ((method.access & Opcodes.ACC_PUBLIC) != 0
                    && (method.access & Opcodes.ACC_STATIC) == 0
                    && method.name.startsWith("handle")
                    && method.desc.startsWith("(Lnet/minecraft/network/protocol/")
                    && method.desc.endsWith(";)V")) {
                result.put(method.name + method.desc, method);
            }
        }
        return result;
    }

    private static boolean callsPacketUtils(MethodNode method) {
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode call
                    && call.owner.equals("net/minecraft/network/protocol/PacketUtils")
                    && call.name.equals("ensureRunningOnSameThread")) {
                return true;
            }
        }
        return false;
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value));
        return result.toString();
    }
}
