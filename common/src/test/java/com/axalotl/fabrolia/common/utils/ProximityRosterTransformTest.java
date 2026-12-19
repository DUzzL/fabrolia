package com.axalotl.fabrolia.common.utils;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.io.IOException;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProximityRosterTransformTest {
    private static final String PLAYER_MAP = "net/minecraft/server/level/PlayerMap";
    private static final String ROSTER = "com/axalotl/fabrolia/common/utils/ProximityPlayerRoster";
    private static final String ITERATOR = "java/util/Iterator";

    @Test
    void spawnQueriesAvoidCopyingThePublicSetAfterWrapping() throws IOException {
        var chunkMap = vanillaChunkMap();
        var wrapped = wrapSpawnListBody(chunkMap);
        var any = method(chunkMap, "anyPlayerCloseEnoughForSpawningInternal");

        ProximityRosterTransform.fuseRead(chunkMap);

        assertUsesRoster(wrapped);
        assertUsesRoster(any);
    }

    @Test
    void aSpawnLoopThatRemovesFromItsIteratorKeepsTheDetachedSet() throws IOException {
        var chunkMap = vanillaChunkMap();
        var wrapped = wrapSpawnListBody(chunkMap);
        var next = calls(wrapped, ITERATOR, "next").findFirst().orElseThrow();
        var cursor = new VarInsnNode(Opcodes.ALOAD, ((VarInsnNode) next.getPrevious()).var);
        wrapped.instructions.insert(next, cursor);
        wrapped.instructions.insert(cursor,
                new MethodInsnNode(Opcodes.INVOKEINTERFACE, ITERATOR, "remove", "()V", true));

        ProximityRosterTransform.fuseRead(chunkMap);

        assertTrue(calls(wrapped, PLAYER_MAP, "getAllPlayers").findAny().isPresent());
        assertFalse(calls(wrapped, ROSTER, "iterator").findAny().isPresent());
    }

    @Test
    void aModdedBlockReadInvalidatesTheShellProofButAnAttachmentDoesNot() throws IOException {
        ClassNode chunk = com.axalotl.fabrolia.common.testsupport.TestAsm.readClass(
                "net/minecraft/world/level/chunk/LevelChunk");
        var original = IslandReadGuards.readBodies(chunk);
        chunk.methods.add(new MethodNode(Opcodes.ACC_PRIVATE, "attachment", "()V", null, null));
        assertTrue(Arrays.equals(original, IslandReadGuards.readBodies(chunk)));
        method(chunk, "getBlockState").instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC,
                "mod/BlockEvents", "onRead", "()V"));
        assertFalse(Arrays.equals(original, IslandReadGuards.readBodies(chunk)));
    }

    private static void assertUsesRoster(MethodNode body) {
        assertTrue(calls(body, ROSTER, "iterator").findAny().isPresent(), body.name);
        assertFalse(calls(body, PLAYER_MAP, "getAllPlayers").findAny().isPresent(), body.name);
    }

    private static MethodNode wrapSpawnListBody(ClassNode chunkMap) {
        // @WrapMethod moves the original instructions into a private method with this suffix.
        var body = method(chunkMap, "getPlayersCloseForSpawning");
        body.name += "$mixinextras$wrapped$194";
        body.access = Opcodes.ACC_PRIVATE;
        return body;
    }

    private static MethodNode method(ClassNode cls, String name) {
        return cls.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
    }

    private static Stream<MethodInsnNode> calls(MethodNode body, String owner, String name) {
        return Arrays.stream(body.instructions.toArray())
                .filter(MethodInsnNode.class::isInstance).map(MethodInsnNode.class::cast)
                .filter(call -> call.owner.equals(owner) && call.name.equals(name));
    }

    private static ClassNode vanillaChunkMap() throws IOException {
        try (var input = ProximityRosterTransformTest.class.getResourceAsStream(
                "/net/minecraft/server/level/ChunkMap.class")) {
            assertNotNull(input);
            var node = new ClassNode();
            new ClassReader(input).accept(node, 0);
            return node;
        }
    }
}
