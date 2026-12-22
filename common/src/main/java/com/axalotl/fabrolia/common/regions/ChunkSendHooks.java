package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.platform.PlatformUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.PlayerChunkSender;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The code that the loader and other mods have in vanilla's {@link PlayerChunkSender}, found in the
 * finished class. {@link ChunkDelivery} does that class's work, so none of it would run by itself;
 * {@link VanillaChunkSends} runs it where there is some.
 */
public final class ChunkSendHooks {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Delivery");

    private static final Set<String> SEND_METHODS = Set.of("sendNextChunks", "collectChunksToSend", "sendChunk");
    private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
    /** In every Fabric API; does nothing until a mod registers an attachment that clients get. */
    private static final String FABRIC_ATTACHMENTS = "net.fabricmc.fabric.mixin.attachment.";
    /** Mixin does not export the annotation to other modules, but its text names the mixin. */
    private static final Pattern MERGED_MIXIN = Pattern.compile("MixinMerged\\(.*?mixin=\"([^\"]+)\"");

    /** Mods add to what follows a chunk: they may run once the chunk is on its way. */
    final boolean afterChunk;
    /** Mods change what a player gets: only vanilla's own body sends the right thing. */
    final boolean inBatch;
    final boolean atDrop;
    final boolean fabricAttachments;

    private ChunkSendHooks(boolean afterChunk, boolean inBatch, boolean atDrop, boolean fabricAttachments) {
        this.afterChunk = afterChunk;
        this.inBatch = inBatch;
        this.atDrop = atDrop;
        this.fabricAttachments = fabricAttachments;
    }

    /** Read when the first chunk is sent: every mixin has been applied by then. */
    private static final class Installed {
        static final ChunkSendHooks HOOKS = readInstalled();
        static final Set<?> FABRIC_SYNCED = HOOKS.fabricAttachments ? syncedFabricAttachments() : Set.of();
    }

    /** Whether something is to run after a chunk of this level was sent. */
    static boolean followChunks(ServerLevel level) {
        return PlatformUtils.firesChunkSent() || Installed.HOOKS.afterChunk || !Installed.FABRIC_SYNCED.isEmpty()
                // Vanilla's own: the first values for an operator's debug renderer.
                || level.debugSynchronizers() instanceof DebugSynchronizersAccess debug && debug.fabrolia$awake();
    }

    /** Whether vanilla's own body has to build and send the batches. */
    public static boolean changeBatches() {
        return Installed.HOOKS.inBatch;
    }

    /** Whether mods have code in {@code dropChunk}. */
    public static boolean followDrops() {
        return Installed.HOOKS.atDrop;
    }

    private static ChunkSendHooks readInstalled() {
        Set<String> mixins = new TreeSet<>();
        for (Method method : PlayerChunkSender.class.getDeclaredMethods()) {
            String mixin = mergedMixin(method);
            if (mixin == null || mixin.startsWith("com.axalotl.fabrolia.")) continue;
            if (method.getName().equals("dropChunk") || SEND_METHODS.contains(method.getName())) {
                // An overwrite: the calls that Fabrolia answers in vanilla's body may be gone.
                LOGGER.warn("{} replaces PlayerChunkSender.{}; Fabrolia sends the chunks, so its code does not run",
                        mixin, method.getName());
                return new ChunkSendHooks(false, false, false, false);
            }
            mixins.add(mixin);
        }
        List<ClassNode> nodes = new ArrayList<>();
        for (String mixin : mixins) {
            nodes.add(readMixin(mixin));
        }
        ChunkSendHooks hooks = read(nodes);
        if (hooks.afterChunk || hooks.inBatch || hooks.atDrop) {
            LOGGER.info("Chunk sending runs code of {}{}", String.join(", ", mixins),
                    hooks.inBatch ? " (chunk packets are built for each player on the server thread)" : "");
        }
        return hooks;
    }

    private static String mergedMixin(Method method) {
        for (Annotation annotation : method.getDeclaredAnnotations()) {
            Matcher merged = MERGED_MIXIN.matcher(annotation.toString());
            if (merged.find()) return merged.group(1);
        }
        return null;
    }

    /** The mixin as its mod ships it: the finished class no longer says where a handler was injected. */
    private static ClassNode readMixin(String name) {
        ClassNode node = new ClassNode();
        node.name = name.replace('.', '/');
        try (InputStream in = PlayerChunkSender.class.getClassLoader().getResourceAsStream(node.name + ".class")) {
            if (in != null) {
                new ClassReader(in).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
                return node;
            }
        } catch (Exception failure) {
            LOGGER.debug("Could not read {}", name, failure);
        }
        // Unknown code: vanilla's own body is right for all of it.
        LOGGER.warn("Fabrolia cannot read {}, which changes PlayerChunkSender", name);
        MethodNode unknown = new MethodNode();
        unknown.visibleAnnotations = List.of(new AnnotationNode("unknown"));
        unknown.visibleAnnotations.getFirst().values = List.of("method", List.of("*"));
        node.methods.add(unknown);
        return node;
    }

    static ChunkSendHooks read(Collection<ClassNode> mixins) {
        boolean afterChunk = false;
        boolean inBatch = false;
        boolean atDrop = false;
        boolean fabricAttachments = false;
        for (ClassNode mixin : mixins) {
            boolean attachments = mixin.name.replace('/', '.').startsWith(FABRIC_ATTACHMENTS);
            fabricAttachments |= attachments;
            for (MethodNode method : mixin.methods) {
                for (AnnotationNode injector : annotations(method)) {
                    Object targets = value(injector, "method");
                    if (targets == null) continue;
                    atDrop |= targets(targets, "dropChunk");
                    if (attachments || SEND_METHODS.stream().noneMatch(name -> targets(targets, name))) continue;
                    if (injector.desc.equals(INJECT) && targets(targets, "sendChunk")
                            && !targets(targets, "sendNextChunks") && !targets(targets, "collectChunksToSend")
                            && atEnd(value(injector, "at"))) {
                        afterChunk = true;
                    } else {
                        inBatch = true;
                    }
                }
            }
        }
        return new ChunkSendHooks(afterChunk, inBatch, atDrop, fabricAttachments);
    }

    private static List<AnnotationNode> annotations(MethodNode method) {
        List<AnnotationNode> all = new ArrayList<>();
        if (method.visibleAnnotations != null) all.addAll(method.visibleAnnotations);
        if (method.invisibleAnnotations != null) all.addAll(method.invisibleAnnotations);
        return all;
    }

    private static Object value(AnnotationNode annotation, String name) {
        List<Object> values = annotation.values;
        for (int i = 0; values != null && i + 1 < values.size(); i += 2) {
            if (values.get(i).equals(name)) return values.get(i + 1);
        }
        return null;
    }

    /** {@code name}, {@code name(desc)}, {@code Lowner;name(desc)} or a pattern that may mean it. */
    private static boolean targets(Object selectors, String name) {
        for (Object selector : selectors instanceof List<?> list ? list : List.of(selectors)) {
            String text = selector.toString();
            if (text.contains("*") || text.startsWith("/")) return true;
            int arguments = text.indexOf('(');
            String member = arguments < 0 ? text : text.substring(0, arguments);
            if (member.substring(member.lastIndexOf(';') + 1).equals(name)) return true;
        }
        return false;
    }

    private static boolean atEnd(Object points) {
        for (Object point : points instanceof List<?> list ? list : List.of()) {
            Object where = value((AnnotationNode) point, "value");
            if (!"TAIL".equals(where) && !"RETURN".equals(where)) return false;
        }
        return points instanceof List<?> list && !list.isEmpty();
    }

    /** Fabric's live view of the attachment types that clients get. */
    private static Set<?> syncedFabricAttachments() {
        try {
            return (Set<?>) Class.forName("net.fabricmc.fabric.impl.attachment.AttachmentRegistryImpl")
                    .getMethod("getSyncableAttachments").invoke(null);
        } catch (ReflectiveOperationException | ClassCastException changed) {
            LOGGER.warn("Fabrolia does not know this version of Fabric's attachment API; attachments of chunks"
                    + " are looked for with every chunk", changed);
            return Set.of("unknown");
        }
    }
}
