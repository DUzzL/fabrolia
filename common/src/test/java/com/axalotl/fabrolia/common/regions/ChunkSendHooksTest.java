package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.network.PlayerChunkSender;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.method;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** {@link ChunkSendHooks}: which part of vanilla's chunk sending has to run for which mixin. */
final class ChunkSendHooksTest {

    private static final String SENDER = "net/minecraft/server/network/PlayerChunkSender";

    /** Puzzles Lib (TAIL), Cardinal Components (RETURN). */
    private abstract static class AfterTheChunk {
        @Inject(method = "sendChunk", at = @At("TAIL"))
        private static void tail(CallbackInfo ci) { }

        @Inject(method = "sendChunk(Lnet/minecraft/server/network/ServerGamePacketListenerImpl;"
                + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/LevelChunk;)V", at = @At("RETURN"))
        private static void end(CallbackInfo ci) { }

        void ownMethod() { }
    }

    /** Polymer: the packet is built for each player, and a Forget may be kept back. */
    private abstract static class OwnPacket {
        @WrapOperation(method = "sendChunk", at = @At(value = "NEW", target = "()Ljava/lang/Object;"))
        private static Object packet(Operation<Object> original) { return null; }

        @WrapWithCondition(method = "dropChunk", at = @At(value = "INVOKE", target = "send"))
        private boolean forget(Object connection, Object packet) { return true; }
    }

    private abstract static class AtTheDrop {
        @Inject(method = "dropChunk", at = @At("HEAD"))
        private void head(CallbackInfo ci) { }
    }

    private abstract static class AroundTheChunk {
        @WrapOperation(method = "sendNextChunks", at = @At(value = "INVOKE", target = "sendChunk"))
        private void around(Operation<Void> original) { }
    }

    private abstract static class BeforeTheChunk {
        @Inject(method = "sendChunk", at = @At("HEAD"))
        private static void head(CallbackInfo ci) { }
    }

    private abstract static class AfterTheBatch {
        @Inject(method = {"sendChunk", "sendNextChunks"}, at = @At("TAIL"))
        private void tail(CallbackInfo ci) { }
    }

    private abstract static class AnyMethod {
        @Redirect(method = "*", at = @At(value = "INVOKE", target = "send"))
        private void anywhere() { }
    }

    private abstract static class OtherMethod {
        @Inject(method = "onChunkBatchReceivedByClient", at = @At("TAIL"))
        private void acknowledged(CallbackInfo ci) { }
    }

    @Test
    void codeAtTheEndOfAChunkRunsBehindTheBatchAndEverythingElseInVanillasOwn() throws Exception {
        assertEquals("", hooks(OtherMethod.class));
        assertEquals("after", hooks(AfterTheChunk.class));
        assertEquals("batch drop", hooks(OwnPacket.class));
        assertEquals("drop", hooks(AtTheDrop.class));
        assertEquals("batch", hooks(AroundTheChunk.class), "it may keep chunks back");
        assertEquals("batch", hooks(BeforeTheChunk.class), "what it sends comes before the chunk");
        assertEquals("batch", hooks(AfterTheBatch.class));
        assertEquals("batch drop", hooks(AnyMethod.class));
        assertEquals("after batch drop", hooks(AfterTheChunk.class, OwnPacket.class));
        assertEquals("", hooks());
    }

    @Test
    void fabricsAttachmentsAloneCostNothing() throws Exception {
        ClassNode fabric = readClass(AroundTheChunk.class);
        fabric.name = "net/fabricmc/fabric/mixin/attachment/PlayerChunkSenderMixin";
        assertEquals("attachments", text(ChunkSendHooks.read(List.of(fabric))));
    }

    /** The mixin answers these calls with {@code require = 0}: a new Minecraft version must not lose one silently. */
    @Test
    void vanillasSenderStillMakesTheCallsThatFabroliaAnswers() throws Exception {
        ClassNode sender = readClass(PlayerChunkSender.class);
        String longSet = "it/unimi/dsi/fastutil/longs/LongSet";
        String listener = "net/minecraft/server/network/ServerGamePacketListenerImpl";
        MethodNode next = method(sender, "sendNextChunks");
        assertEquals(1, callCount(next, longSet, "isEmpty", "()Z"));
        assertEquals(1, callCount(next, SENDER, "collectChunksToSend",
                "(Lnet/minecraft/server/level/ChunkMap;Lnet/minecraft/world/level/ChunkPos;)Ljava/util/List;"));
        assertEquals(2, callCount(next, listener, "send", "(Lnet/minecraft/network/protocol/Packet;)V"));
        assertEquals(1, callCount(next, SENDER, "sendChunk"));
        MethodNode chunk = method(sender, "sendChunk");
        assertEquals(1, callCount(chunk, listener, "send", "(Lnet/minecraft/network/protocol/Packet;)V"));
        assertEquals(1, callCount(chunk, "net/minecraft/network/protocol/game/ClientboundLevelChunkWithLightPacket", "<init>",
                "(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/world/level/lighting/LevelLightEngine;"
                        + "Ljava/util/BitSet;Ljava/util/BitSet;)V"));
        MethodNode drop = method(sender, "dropChunk");
        assertEquals(1, callCount(drop, longSet, "remove", "(J)Z"));
        assertEquals(1, callCount(drop, listener, "send"));
    }

    /**
     * Every mixin into the sender in the given jars. A new one belongs into this list once somebody has
     * looked at it. Run with {@code -Pfabrolia.modJars=<directory>[:<directory>]}.
     */
    @Test
    void theModsThatAreKnownToUseTheSender() throws Exception {
        String directories = System.getProperty("fabrolia.modJars");
        Assumptions.assumeTrue(directories != null, "the mod jars are optional");
        Map<String, String> found = new TreeMap<>();
        for (String directory : directories.split(File.pathSeparator)) {
            for (File jar : new File(directory).listFiles((dir, name) -> name.endsWith(".jar"))) {
                if (jar.getName().startsWith("fabrolia")) continue;
                try (InputStream in = new FileInputStream(jar)) {
                    readSenderMixins(in, found);
                }
            }
        }
        Map<String, String> known = Map.of(
                // The speed of the sending only.
                "com/ishland/c2me/notickvd/mixin/MixinChunkDataSender", "",
                "eu/pb4/polymer/core/mixin/block/PlayerChunkSenderMixin", "batch drop",
                "eu/pb4/polymer/virtualentity/mixin/ChunkDataSenderMixin", "after drop",
                "fuzs/puzzleslib/fabric/mixin/PlayerChunkSenderFabricMixin", "after",
                "net/fabricmc/fabric/mixin/attachment/PlayerChunkSenderMixin", "attachments",
                "org/ladysnake/cca/mixin/chunk/common/MixinPlayerChunkSender", "after",
                "org/ladysnake/cca/mixin/block/common/MixinPlayerChunkSender", "after");
        System.out.println("mixins into PlayerChunkSender: " + found);
        assertFalse(found.isEmpty());
        found.forEach((mixin, hooks) -> assertEquals(known.get(mixin), hooks, mixin));
    }

    private static void readSenderMixins(InputStream jar, Map<String, String> found) throws IOException {
        ZipInputStream zip = new ZipInputStream(jar);
        for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
            if (entry.getName().endsWith(".jar")) {
                readSenderMixins(zip, found);
            } else if (entry.getName().endsWith(".class") && entry.getName().toLowerCase().contains("mixin")) {
                ClassNode node = new ClassNode();
                try {
                    new ClassReader(zip.readAllBytes()).accept(node, ClassReader.SKIP_CODE);
                } catch (IllegalArgumentException newerJava) {
                    continue;
                }
                AnnotationNode mixin = TestAsm.annotation(node, "Lorg/spongepowered/asm/mixin/Mixin;");
                if (mixin != null && targets(mixin).contains(SENDER)) {
                    found.put(node.name, text(ChunkSendHooks.read(List.of(node))));
                }
            }
        }
    }

    private static List<String> targets(AnnotationNode mixin) {
        List<String> targets = new ArrayList<>();
        for (int i = 1; mixin.values != null && i < mixin.values.size(); i += 2) {
            for (Object target : mixin.values.get(i) instanceof List<?> list ? list : List.of()) {
                targets.add(target instanceof Type type ? type.getInternalName() : target.toString().replace('.', '/'));
            }
        }
        return targets;
    }

    private static String hooks(Class<?>... mixins) throws IOException {
        List<ClassNode> nodes = new ArrayList<>();
        for (Class<?> mixin : mixins) nodes.add(readClass(mixin));
        return text(ChunkSendHooks.read(nodes));
    }

    private static String text(ChunkSendHooks hooks) {
        return ((hooks.afterChunk ? "after " : "") + (hooks.inBatch ? "batch " : "") + (hooks.atDrop ? "drop " : "")
                + (hooks.fabricAttachments ? "attachments" : "")).trim();
    }
}
