package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bytecode pins for the chunk-delivery session lifecycle: where a session is
 * created and retired, the vanilla 26.4 orders those hooks rely on, and the
 * sender's player binding.
 */
class ChunkDeliveryLifecycleWiringTest {

    private static final String LISTENER =
            "net/minecraft/server/network/ServerGamePacketListenerImpl";
    private static final String SENDER = "net/minecraft/server/network/PlayerChunkSender";
    private static final String PLAYER = "net/minecraft/server/level/ServerPlayer";
    private static final String CHUNK_MAP = "net/minecraft/server/level/ChunkMap";
    private static final String PLAYER_LIST = "net/minecraft/server/players/PlayerList";
    private static final String SERVER_LEVEL = "net/minecraft/server/level/ServerLevel";
    private static final String CONNECTION = "net/minecraft/network/Connection";
    private static final String LISTENER_MIXIN =
            "com/axalotl/fabrolia/common/mixin/server/FabroliaChunkAckMixin";
    private static final String SENDER_MIXIN =
            "com/axalotl/fabrolia/common/mixin/server/FabroliaPlayerChunkSenderMixin";
    private static final String CHUNK_MAP_MIXIN =
            "com/axalotl/fabrolia/common/mixin/server/ChunkMapMixin";
    private static final String NETHER_MAP_MIXIN =
            "com/axalotl/fabrolia/common/mixin/server/NetherChunkMapMetadataMixin";
    private static final String OPERATION = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";
    private static final String DELIVERY = "com/axalotl/fabrolia/common/regions/ChunkDelivery";
    private static final String DELIVERY_LISTENER =
            "com/axalotl/fabrolia/common/regions/FabroliaDeliveryListener";
    private static final String SENDER_DUCK =
            "com/axalotl/fabrolia/common/regions/FabroliaSenderPlayer";
    private static final String PROCESSOR = "com/axalotl/fabrolia/common/ParallelProcessor";
    private static final String SCHEDULER = "com/axalotl/fabrolia/common/regions/RegionScheduler";
    private static final String MAP = "java/util/concurrent/ConcurrentHashMap";

    @Test
    void vanillaTeardownOrdersTheRetirementHooksRelyOn() throws Exception {
        ClassNode listener = readClass(LISTENER);
        // switchToConfig: the hook runs right after removePlayerFromWorld, so the
        // removal's drops ran against the live session and StartConfiguration and the
        // protocol switch are still ahead.
        MethodNode switchToConfig = method(listener, "switchToConfig", "()V");
        int wait = fieldIndex(switchToConfig, Opcodes.PUTFIELD, LISTENER, "waitingForSwitchToConfig");
        int remove = callIndex(switchToConfig, LISTENER, "removePlayerFromWorld");
        int send = callIndex(switchToConfig, LISTENER, "send");
        int protocol = callIndex(switchToConfig, CONNECTION, "setupOutboundProtocol");
        assertTrue(wait >= 0 && wait < remove && remove < send && send < protocol,
                "26.4 switchToConfig: wait flag -> removePlayerFromWorld -> StartConfiguration -> protocol");
        assertEquals(1, callCount(switchToConfig, LISTENER, "removePlayerFromWorld"));

        // onDisconnect retires at HEAD: removePlayerFromWorld is its only world exit,
        // and the player is marked disconnected before PlayerList.remove drops its chunks.
        MethodNode onDisconnect = method(listener, "onDisconnect",
                "(Lnet/minecraft/network/DisconnectionDetails;)V");
        assertEquals(1, callCount(onDisconnect, LISTENER, "removePlayerFromWorld"));
        MethodNode removeFromWorld = method(listener, "removePlayerFromWorld", "()V");
        int disconnect = callIndex(removeFromWorld, PLAYER, "disconnect");
        int listRemove = callIndex(removeFromWorld, PLAYER_LIST, "remove");
        assertTrue(disconnect >= 0 && disconnect < listRemove,
                "26.4 removePlayerFromWorld: ServerPlayer.disconnect before PlayerList.remove");

        // A normal onDisconnect runs on a closed channel only, so vanilla's
        // disconnect-time Forget sends never reach the client.
        MethodNode handle = method(readClass(CONNECTION), "handleDisconnection", "(Z)V");
        int open = callIndex(handle, "io/netty/channel/Channel", "isOpen");
        int listenerCall = callIndex(handle, "net/minecraft/network/PacketListener", "onDisconnect");
        assertTrue(open >= 0 && open < listenerCall,
                "26.4 handleDisconnection checks the channel before onDisconnect");
    }

    @Test
    void vanillaNeverDropsForARespawnedPredecessor() throws Exception {
        ClassNode chunkMap = readClass(CHUNK_MAP);
        // PlayerChunkSender.dropChunk has one vanilla caller, and that caller has one
        // caller: the applyChunkTrackingView lambda.
        assertEquals(List.of(CHUNK_MAP + ".dropChunk"), callers(chunkMap, SENDER, "dropChunk"));
        List<String> mapDrops = callers(chunkMap, CHUNK_MAP, "dropChunk");
        assertEquals(1, mapDrops.size(), String.valueOf(mapDrops));
        assertTrue(mapDrops.getFirst().startsWith(CHUNK_MAP + ".lambda$applyChunkTrackingView$"),
                String.valueOf(mapDrops));

        // Respawn: the old player leaves its map (all its drops) before the replacement
        // exists, and the replacement joins its map (beginTrackingLevel) afterwards.
        MethodNode respawn = method(readClass(PLAYER_LIST), "respawn",
                "(L" + PLAYER + ";ZLnet/minecraft/world/entity/Entity$RemovalReason;)L" + PLAYER + ";");
        int removeOld = callIndex(respawn, SERVER_LEVEL, "removePlayerImmediately");
        int construct = typeIndex(respawn, Opcodes.NEW, PLAYER);
        int addNew = callIndex(respawn, SERVER_LEVEL, "addRespawnedPlayer");
        assertTrue(removeOld >= 0 && removeOld < construct && construct < addNew,
                "26.4 respawn: remove old -> construct replacement -> add replacement");

        // The listener names the replacement only after respawn returned.
        MethodNode command = method(readClass(LISTENER), "handleClientCommand",
                "(Lnet/minecraft/network/protocol/game/ServerboundClientCommandPacket;)V");
        int respawnCall = callIndex(command, PLAYER_LIST, "respawn");
        int rebind = fieldIndexAfter(command, Opcodes.PUTFIELD, LISTENER, "player", respawnCall);
        assertTrue(respawnCall >= 0 && rebind > respawnCall);
    }

    @Test
    void listenerMixinCarriesTheTombstoneAndRetiresOnBothExits() throws Exception {
        ClassNode mixin = readClass(LISTENER_MIXIN);
        assertTrue(mixin.interfaces.contains(DELIVERY_LISTENER));
        FieldNode tombstone = mixin.fields.stream()
                .filter(field -> field.name.equals("fabrolia$deliveryRetired"))
                .findFirst().orElseThrow();
        assertNotEquals(0, tombstone.access & Opcodes.ACC_VOLATILE, "the tombstone is read off Main");

        MethodNode quit = method(mixin, "fabrolia$quit",
                "(Lnet/minecraft/network/DisconnectionDetails;"
                        + "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V");
        List<String> quitAnnotations = annotationStrings(quit);
        assertTrue(quitAnnotations.contains("onDisconnect"));
        assertTrue(quitAnnotations.contains("HEAD"));
        assertDiscardThen(quit, "quit");

        MethodNode leave = method(mixin, "fabrolia$leaveForConfiguration",
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V");
        List<String> leaveAnnotations = annotationStrings(leave);
        assertTrue(leaveAnnotations.contains("switchToConfig"));
        assertTrue(leaveAnnotations.contains("INVOKE"));
        assertTrue(leaveAnnotations.contains("L" + LISTENER + ";removePlayerFromWorld()V"));
        assertTrue(leaveAnnotations.contains("AFTER"), String.valueOf(leaveAnnotations));
        assertDiscardThen(leave, "leaveForConfiguration");
    }

    @Test
    void onlyOpenSessionCreatesASessionAndRetirementSetsTheTombstoneFirst() throws Exception {
        ClassNode delivery = readClass(DELIVERY);
        List<String> creators = new ArrayList<>();
        for (MethodNode method : delivery.methods) {
            if (fieldIndex(method, Opcodes.GETSTATIC, DELIVERY, "PLAYERS") < 0) continue;
            for (String insert : List.of("computeIfAbsent", "put", "putIfAbsent", "compute", "merge")) {
                if (callCount(method, MAP, insert) > 0) creators.add(method.name + ":" + insert);
            }
        }
        assertEquals(List.of("openSession:computeIfAbsent"), creators,
                "a session is created only by openSession");
        assertEquals(0, delivery.methods.stream().filter(m -> m.name.equals("join") || m.name.equals("ps")).count(),
                "no create-on-first-use lookup may come back");
        String mainCheck = RegionalPlayerEntityTicksV2.class.getName().replace('.', '/');
        MethodNode open = delivery.methods.stream()
                .filter(m -> m.name.equals("openSession")).findFirst().orElseThrow();
        int tombstone = callIndex(open, DELIVERY, "retired");
        int disconnected = callIndex(open, PLAYER, "hasDisconnected");
        int main = callIndex(open, DELIVERY, "requirePhysicalMain");
        int create = callIndex(open, MAP, "computeIfAbsent");
        assertTrue(tombstone >= 0 && tombstone < disconnected && disconnected < main && main < create,
                "tombstone/disconnect guards -> physical Main -> create");
        List<String> openers = new ArrayList<>();
        for (MethodNode method : delivery.methods) {
            if (callCount(method, DELIVERY, "openSession") > 0) openers.add(method.name);
        }
        openers.sort(null);
        assertEquals(List.of("beginTrackingLevel", "track"), openers,
                "the membership, and a mark on Main that comes before it (Carpet shadow)");

        // A mark looks the session up first; only on physical Main may it open one.
        MethodNode track = method(delivery, "track",
                "(L" + PLAYER + ";Lnet/minecraft/world/level/chunk/LevelChunk;)V");
        assertEquals(1, callCount(track, MAP, "get"));
        assertEquals(1, callCount(track, DELIVERY, "retired"));
        int trackLookup = callIndex(track, MAP, "get");
        int trackTombstone = callIndex(track, DELIVERY, "retired");
        int trackMain = callIndex(track, mainCheck, "isPhysicalServerThread");
        int trackOpen = callIndex(track, DELIVERY, "openSession");
        assertTrue(trackLookup < trackTombstone && trackTombstone < trackMain && trackMain < trackOpen,
                "lookup -> tombstone -> physical Main (fail-stop otherwise) -> open");

        MethodNode begin = method(delivery, "beginTrackingLevel",
                "(L" + PLAYER + ";L" + SERVER_LEVEL + ";)V");
        // Every branch of the membership is a Main edge, and every Main edge publishes its
        // fatal before the rethrow (a bare throw can die in a vanilla future callback).
        int beginMain = callIndex(begin, DELIVERY, "requirePhysicalMain");
        int connectionRead = fieldIndex(begin, Opcodes.GETFIELD, PLAYER, "connection");
        assertTrue(beginMain >= 0 && beginMain < connectionRead, "the Main check comes before every branch");
        for (String edge : List.of("beginTrackingLevel", "leaveForConfiguration", "changeLevel", "openSession")) {
            MethodNode node = delivery.methods.stream().filter(m -> m.name.equals(edge)).findFirst().orElseThrow();
            assertEquals(1, callCount(node, DELIVERY, "requirePhysicalMain"), edge);
            assertEquals(0, callCount(node, mainCheck, "isPhysicalServerThread"), edge + ": no unpublished check");
            for (AbstractInsnNode instruction : node.instructions) {
                assertNotEquals(Opcodes.ATHROW, instruction.getOpcode(), edge + ": a bare throw");
            }
        }
        MethodNode require = delivery.methods.stream()
                .filter(m -> m.name.equals("requirePhysicalMain")).findFirst().orElseThrow();
        int check = callIndex(require, mainCheck, "isPhysicalServerThread");
        int publish = callIndex(require, DELIVERY, "publishFatalPreserving");
        int rethrow = callIndex(require, "com/axalotl/fabrolia/common/regions/FailStops", "rethrow");
        assertTrue(check >= 0 && check < publish && publish < rethrow, "check -> publish -> rethrow");
        int beginDisconnected = callIndex(begin, PLAYER, "hasDisconnected");
        int beginRetire = callIndex(begin, DELIVERY, "retireListener");
        int lookup = callIndex(begin, MAP, "get");
        int beginOpen = callIndex(begin, DELIVERY, "openSession");
        assertTrue(beginDisconnected >= 0 && beginDisconnected < beginRetire && beginRetire < lookup
                        && lookup < beginOpen,
                "a disconnected player's listener is retired (session included) before the lookup -> open");

        MethodNode quit = method(delivery, "quit", "(L" + PLAYER + ";)V");
        assertEquals(1, callCount(quit, DELIVERY, "retireListener"));
        MethodNode retire = delivery.methods.stream()
                .filter(m -> m.name.equals("retireListener")).findFirst().orElseThrow();
        int mark = callIndex(retire, DELIVERY_LISTENER, "fabrolia$markDeliveryRetired");
        int remove = callIndex(retire, MAP, "remove");
        assertTrue(mark >= 0 && mark < remove, "tombstone before the removal");

        ClassNode processor = readClass(PROCESSOR);
        MethodNode stop = method(processor, "stop", "()V");
        assertEquals(1, callCount(stop, DELIVERY, "retireAllForServerStop"));
        // Also after a failed stop: stopServerRuntime runs stop() whatever RegionScheduler.stop()
        // threw, and stop() runs the retirement in a try block of its own in the cleanup tail.
        MethodNode runtime = method(processor, "stopServerRuntime", "()V");
        int schedulerStop = callIndex(runtime, SCHEDULER, "stop");
        int processorStop = callIndex(runtime, PROCESSOR, "stop");
        assertTrue(schedulerStop >= 0 && schedulerStop < processorStop);
        assertTrue(covered(runtime, schedulerStop) && covered(runtime, processorStop),
                "a failing scheduler stop still reaches the cleanup tail");
        assertTrue(covered(stop, callIndex(stop, DELIVERY, "retireAllForServerStop")));
        MethodNode stopAll = method(delivery, "retireAllForServerStop", "()V");
        assertEquals(1, callCount(stopAll, DELIVERY, "retireListener"));
        assertEquals(1, callCount(stopAll, "java/util/concurrent/ConcurrentHashMap", "clear"), "CACHE.clear()");
        assertEquals(1, callCount(stopAll, "java/util/concurrent/atomic/AtomicLong", "set"), "CACHE_BYTES.set(0)");
        assertTrue(fieldIndex(stopAll, Opcodes.GETSTATIC, DELIVERY, "CACHE") >= 0);
        assertTrue(fieldIndex(stopAll, Opcodes.GETSTATIC, DELIVERY, "CACHE_BYTES") >= 0);
        // Island units publish into the cache off Main; after a pre-quiescence stop failure
        // their workers still run, so the cache is dropped only behind the termination check.
        int terminated = callIndex(stopAll, SCHEDULER, "workerPoolsTerminated");
        assertTrue(terminated >= 0, "the cache drop is gated on terminated worker pools");
        assertTrue(terminated < callIndex(stopAll, "java/util/concurrent/ConcurrentHashMap", "clear"));
        assertTrue(terminated < callIndex(stopAll, "java/util/concurrent/atomic/AtomicLong", "set"));
    }

    @Test
    void senderBindsItsPlayerOnlyFromTheListenerItsMembershipAndItsSendSlot() throws Exception {
        ClassNode sender = readClass(SENDER_MIXIN);
        List<String> writers = new ArrayList<>();
        for (MethodNode method : sender.methods) {
            if (fieldIndex(method, Opcodes.PUTFIELD, SENDER_MIXIN, "fabrolia$player") >= 0) {
                writers.add(method.name);
            }
        }
        assertEquals(List.of("fabrolia$setPlayer", "fabrolia$send"), writers,
                "a drop for any player must not rebind the sender");
        MethodNode untrack = method(sender, "fabrolia$untrack",
                "(L" + PLAYER + ";Lnet/minecraft/world/level/ChunkPos;"
                        + "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V");
        assertEquals(1, callCount(untrack, DELIVERY, "untrack"));

        // The membership begins inside the Nether capture's updatePlayerStatus wrap, before the
        // wrapped body: VMP's HEAD handler on that body marks the joining view immediately, so a
        // HEAD injection would come after the first marks (seen live with VMP 26.4 beta.7.239).
        ClassNode netherMap = readClass(NETHER_MAP_MIXIN);
        MethodNode wrap = netherMap.methods.stream()
                .filter(method -> method.name.equals("fabrolia$orderedWatchedPlayerStatus"))
                .findFirst().orElseThrow();
        List<String> annotations = annotationStrings(wrap);
        assertTrue(annotations.contains("Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;"));
        assertTrue(annotations.contains("updatePlayerStatus"));
        MethodNode body = netherMap.methods.stream()
                .filter(method -> method.name.equals("fabrolia$membershipBody"))
                .findFirst().orElseThrow();
        int begin = callIndex(body, DELIVERY, "beginTrackingLevel");
        int original = callIndex(body, OPERATION, "call");
        assertTrue(begin >= 0 && begin < original, "membership begins before the wrapped body");
        assertEquals(1, callCount(body, DELIVERY, "beginTrackingLevel"));
        int sites = 0;
        for (String owner : List.of(CHUNK_MAP_MIXIN, NETHER_MAP_MIXIN)) {
            for (MethodNode method : readClass(owner).methods) sites += callCount(method, DELIVERY, "beginTrackingLevel");
        }
        assertEquals(1, sites, "one membership site");
    }

    @Test
    void membershipWrapSitsInsideTheChunkMapMonitorAndOutsideDefaultPriorityModWraps() throws Exception {
        // MixinExtras nests the @WrapMethods of one target by mixin priority, the higher one
        // outside (live: ChunkMapMixin's monitor wrap outside the Nether wrap). The membership
        // must begin before any default-priority (1000) mod wrap of updatePlayerStatus can mark
        // the joining view, and still under ChunkMap's monitor. FullModpackMixinExportVerifierTest
        // checks the woven chain of a real export.
        int nether = mixinPriority(readClass(NETHER_MAP_MIXIN));
        int chunkMap = mixinPriority(readClass(CHUNK_MAP_MIXIN));
        assertEquals(1499, nether);
        assertEquals(1500, chunkMap);
        assertTrue(1000 < nether && nether < chunkMap, "default mod wraps < membership wrap < monitor wrap");
        ClassNode netherMap = readClass(NETHER_MAP_MIXIN);
        for (String target : List.of("updatePlayerStatus", "move")) {
            assertEquals(1, netherMap.methods.stream()
                    .filter(m -> annotationStrings(m).contains(target)
                            && annotationStrings(m).contains("Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;"))
                    .count(), target);
        }
    }

    /** The @Mixin priority of a mixin class (Mixin's default is 1000). */
    private static int mixinPriority(ClassNode mixin) {
        List<AnnotationNode> annotations = new ArrayList<>();
        if (mixin.invisibleAnnotations != null) annotations.addAll(mixin.invisibleAnnotations);
        if (mixin.visibleAnnotations != null) annotations.addAll(mixin.visibleAnnotations);
        for (AnnotationNode annotation : annotations) {
            if (!annotation.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;") || annotation.values == null) continue;
            for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
                if ("priority".equals(annotation.values.get(i))) return (Integer) annotation.values.get(i + 1);
            }
            return 1000;
        }
        throw new AssertionError("not a mixin: " + mixin.name);
    }

    private static void assertDiscardThen(MethodNode hook, String retirement) {
        int discard = callIndex(hook, SENDER_DUCK, "fabrolia$discardChunkBatchAcks");
        int retire = callIndex(hook, DELIVERY, retirement);
        assertTrue(discard >= 0 && discard < retire, hook.name + ": ACK mailbox closes before " + retirement);
        assertEquals(1, callCount(hook, DELIVERY, retirement));
    }

    /** Whether the instruction at {@code index} lies inside some try block of {@code method}. */
    private static boolean covered(MethodNode method, int index) {
        if (index < 0 || method.tryCatchBlocks == null) return false;
        for (var block : method.tryCatchBlocks) {
            int start = method.instructions.indexOf(block.start);
            int end = method.instructions.indexOf(block.end);
            if (start <= index && index < end) return true;
        }
        return false;
    }

    private static ClassNode readClass(String internalName) throws Exception {
        try (InputStream in = ChunkDeliveryLifecycleWiringTest.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            if (in == null) throw new AssertionError("missing class: " + internalName);
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, 0);
            return node;
        }
    }

    private static MethodNode method(ClassNode owner, String name, String desc) {
        return owner.methods.stream()
                .filter(method -> name.equals(method.name) && desc.equals(method.desc))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing " + owner.name + "." + name + desc));
    }

    /** "owner.method" of every method in {@code in} that calls {@code owner.name}. */
    private static List<String> callers(ClassNode in, String owner, String name) {
        List<String> result = new ArrayList<>();
        for (MethodNode method : in.methods) {
            if (callCount(method, owner, name) > 0) result.add(in.name + "." + method.name);
        }
        return result;
    }

    private static int callCount(MethodNode method, String owner, String name) {
        int count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call
                    && owner.equals(call.owner) && name.equals(call.name)) count++;
        }
        return count;
    }

    private static int callIndex(MethodNode method, String owner, String name) {
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call
                    && owner.equals(call.owner) && name.equals(call.name)) return index;
            index++;
        }
        return -1;
    }

    private static int typeIndex(MethodNode method, int opcode, String type) {
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof TypeInsnNode node
                    && node.getOpcode() == opcode && type.equals(node.desc)) return index;
            index++;
        }
        return -1;
    }

    private static int fieldIndex(MethodNode method, int opcode, String owner, String name) {
        return fieldIndexAfter(method, opcode, owner, name, -1);
    }

    private static int fieldIndexAfter(MethodNode method, int opcode, String owner, String name, int after) {
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (index > after && instruction instanceof FieldInsnNode field
                    && field.getOpcode() == opcode
                    && owner.equals(field.owner) && name.equals(field.name)) return index;
            index++;
        }
        return -1;
    }

    private static List<String> annotationStrings(MethodNode method) {
        ArrayList<String> result = new ArrayList<>();
        collect(result, method.visibleAnnotations);
        collect(result, method.invisibleAnnotations);
        return result;
    }

    private static void collect(List<String> result, List<AnnotationNode> annotations) {
        if (annotations == null) return;
        for (AnnotationNode annotation : annotations) {
            result.add(annotation.desc);
            collectValues(result, annotation.values);
        }
    }

    private static void collectValues(List<String> result, List<Object> values) {
        if (values == null) return;
        for (Object value : values) {
            if (value instanceof String string) result.add(string);
            else if (value instanceof String[] enumValue) result.add(enumValue[1]);
            else if (value instanceof AnnotationNode annotation) {
                result.add(annotation.desc);
                collectValues(result, annotation.values);
            } else if (value instanceof List<?> list) {
                List<Object> nested = new ArrayList<>(list);
                collectValues(result, nested);
            }
        }
    }
}
