package com.axalotl.fabrolia.common.utils;

import com.llamalad7.mixinextras.utils.MixinInternals;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.ClassInfo;
import org.spongepowered.asm.mixin.transformer.ext.IExtension;
import org.spongepowered.asm.mixin.transformer.ext.ITargetClassContext;
import org.spongepowered.asm.mixin.transformer.ext.extensions.ExtensionCheckClass;
import org.spongepowered.asm.mixin.transformer.ext.extensions.ExtensionCheckInterfaces;
import org.spongepowered.asm.mixin.transformer.ext.extensions.ExtensionClassExporter;

import java.util.Arrays;
import java.util.List;

/** Fuse just getAllPlayers().iterator(); never substitute a shared Set into mod code. */
public final class ProximityRosterTransform implements IExtension {
    private static final String MAP = "net.minecraft.server.level.PlayerMap";
    private static final String CHUNK_MAP = "net/minecraft/server/level/ChunkMap";
    private static final String OWNER = "net/minecraft/server/level/PlayerMap";
    private static final String ROSTER = "com/axalotl/fabrolia/common/utils/ProximityPlayerRoster";
    private static final String BOOLEAN_MAP = "it/unimi/dsi/fastutil/objects/Object2BooleanMap";
    private static final String OPEN_MAP = "it/unimi/dsi/fastutil/objects/Object2BooleanOpenHashMap";
    private static final String ITERATOR = "java/util/Iterator";
    private static final ProximityRosterTransform INSTANCE = new ProximityRosterTransform();
    private static volatile boolean registered;
    private static volatile boolean sawNativeMixin, sawForeignMixin;

    private ProximityRosterTransform() {}

    /** Register once during Mixin bootstrap instead of mutating Mixin's non-thread-safe
     * extension list during live classloading. Plugin postApply is too early: MixinExtras
     * still holds references to injection points until its extension completes. */
    public static synchronized void registerExtensionOnce() {
        if (registered) return;
        try {
            if (MixinEnvironment.getDefaultEnvironment().getActiveTransformer() == null) return;
            MixinInternals.registerExtension(INSTANCE);
            registered = true;
        } catch (LinkageError | RuntimeException ignored) {
            // Standalone unit tests invoke plugin hooks without a bootstrapped Mixin service.
        }
    }

    @Override public boolean checkActive(MixinEnvironment env) { return true; }
    @Override public void preApply(ITargetClassContext ctx) {
        IslandReadGuards.before(ctx.getClassNode());
    }
    @Override public void export(MixinEnvironment env, String name, boolean force, ClassNode node) {}

    @Override public void postApply(ITargetClassContext ctx) {
        ClassNode target = ctx.getClassNode();
        boolean last = lastWriter();
        IslandReadGuards.after(target, last);
        PushReadGuards.after(target, last);
        if (!last) return;
        if (CHUNK_MAP.equals(target.name)) fuseRead(target);
        else if ("net/minecraft/world/entity/Entity".equals(target.name)) fusePassengerIterator(target);
    }

    private boolean lastWriter() {
        var active = MixinInternals.getExtensions().getActiveExtensions();
        int i = active.indexOf(this);
        if (i < 0) return false;
        for (i++; i < active.size(); i++) {
            if (!isReadOnlyMixinExtension(active.get(i))) return false;
        }
        return true;
    }

    private static boolean isReadOnlyMixinExtension(IExtension extension) {
        Class<?> type = extension.getClass();
        return type == ExtensionCheckClass.class
                || type == ExtensionCheckInterfaces.class
                || type == ExtensionClassExporter.class;
    }

    /** MixinSquared visits the actual target list before preApply, including late plugin-supplied mixins. */
    public static void observeTargets(List<String> targets, String mixin) {
        for (String target : targets) IslandReadGuards.observe(target, mixin);
        if (!targets.contains(MAP)) return;
        if (mixin.equals("com.axalotl.fabrolia.common.mixin.server.PlayerMapMixin")) sawNativeMixin = true;
        else sawForeignMixin = true;
    }

    public static void markNativeMap(ClassNode node) {
        if (!sawNativeMixin || sawForeignMixin || node.fields.size() != 1 || node.methods.size() != 8) return;
        var field = node.fields.getFirst();
        if (!field.name.equals("players") || !field.desc.equals("L" + BOOLEAN_MAP + ";")
                || (field.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) != (Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) return;
        if (!node.methods.stream().allMatch(ProximityRosterTransform::nativeOperation)) return;
        // TargetClassContext rewrites Signature from ClassInfo after the plugin hooks.
        // Keep getGenericInterfaces() consistent with the interface used by instanceof.
        ClassInfo info = ClassInfo.forName(node.name);
        if (info == null) return;
        info.getSignature().addInterface(ROSTER);
        node.interfaces.add(ROSTER);
    }

    /** In particular, ignore/unIgnore must only replace the flag on an existing key. */
    private static boolean nativeOperation(MethodNode m) {
        if (!m.tryCatchBlocks.isEmpty()) return false;
        var ops = Arrays.stream(m.instructions.toArray()).filter(i -> i.getOpcode() >= 0).toList();
        int n = ops.size();
        if (m.name.equals("<init>")) {
            return n == 8 && m.desc.equals("()V") && load(ops.get(0), Opcodes.ALOAD, 0)
                    && call(ops.get(1), Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V")
                    && load(ops.get(2), Opcodes.ALOAD, 0) && ops.get(3) instanceof TypeInsnNode t
                    && t.getOpcode() == Opcodes.NEW && t.desc.equals(OPEN_MAP) && ops.get(4).getOpcode() == Opcodes.DUP
                    && call(ops.get(5), Opcodes.INVOKESPECIAL, OPEN_MAP, "<init>", "()V")
                    && players(ops.get(6), Opcodes.PUTFIELD) && ops.get(7).getOpcode() == Opcodes.RETURN;
        }
        if (n < 4 || !load(ops.getFirst(), Opcodes.ALOAD, 0) || !players(ops.get(1), Opcodes.GETFIELD)) return false;
        if (m.name.equals("getAllPlayers")) {
            return n == 4 && m.desc.equals("()Ljava/util/Set;") && ops.getLast().getOpcode() == Opcodes.ARETURN
                    && call(ops.get(2), Opcodes.INVOKEINTERFACE, BOOLEAN_MAP, "keySet", "()Lit/unimi/dsi/fastutil/objects/ObjectSet;");
        }
        if (!load(ops.get(2), Opcodes.ALOAD, 1)) return false;
        boolean writer = ops.getLast().getOpcode() == Opcodes.RETURN && ops.get(n - 2).getOpcode() == Opcodes.POP;
        boolean reader = ops.getLast().getOpcode() == Opcodes.IRETURN;
        String flag = "(Ljava/lang/Object;Z)Z", key = "(Ljava/lang/Object;)Z";
        return switch (m.name) {
            case "addPlayer" -> n == 7 && writer && load(ops.get(3), Opcodes.ILOAD, 2)
                    && call(ops.get(4), Opcodes.INVOKEINTERFACE, BOOLEAN_MAP, "put", flag);
            case "removePlayer" -> n == 6 && writer && call(ops.get(3), Opcodes.INVOKEINTERFACE, BOOLEAN_MAP, "removeBoolean", key);
            case "ignorePlayer", "unIgnorePlayer" -> n == 7 && writer
                    && ops.get(3).getOpcode() == (m.name.equals("ignorePlayer") ? Opcodes.ICONST_1 : Opcodes.ICONST_0)
                    && call(ops.get(4), Opcodes.INVOKEINTERFACE, BOOLEAN_MAP, "replace", flag);
            case "ignoredOrUnknown" -> n == 6 && reader && ops.get(3).getOpcode() == Opcodes.ICONST_1
                    && call(ops.get(4), Opcodes.INVOKEINTERFACE, BOOLEAN_MAP, "getOrDefault", flag);
            case "ignored" -> n == 5 && reader && call(ops.get(3), Opcodes.INVOKEINTERFACE, BOOLEAN_MAP, "getBoolean", key);
            default -> false;
        };
    }

    private static boolean players(AbstractInsnNode i, int opcode) {
        return i instanceof FieldInsnNode f && f.getOpcode() == opcode && f.owner.equals(OWNER)
                && f.name.equals("players") && f.desc.equals("L" + BOOLEAN_MAP + ";");
    }

    private static boolean load(AbstractInsnNode i, int opcode, int slot) {
        return i instanceof VarInsnNode v && v.getOpcode() == opcode && v.var == slot;
    }

    private static boolean proximityLoop(MethodNode m) {
        return switch (m.desc) {
            case "(Lnet/minecraft/core/BlockPos;I)Z" -> m.name.equals("anyPlayerCloseEnoughTo");
            case "(Lnet/minecraft/world/level/ChunkPos;)Z" -> m.name.equals("anyPlayerCloseEnoughForSpawningInternal");
            // MixinExtras has already moved the native loop out of the public
            // getPlayersCloseForSpawning wrapper by the time this extension runs.
            case "(Lnet/minecraft/world/level/ChunkPos;)Ljava/util/List;" ->
                    m.name.equals("getPlayersCloseForSpawning")
                            || ((m.access & Opcodes.ACC_PRIVATE) != 0
                            && m.name.startsWith("getPlayersCloseForSpawning$mixinextras$wrapped$"));
            case "(Ljava/util/function/ObjLongConsumer;)V" -> m.name.equals("fabrolia$forEachSpawnCountedPlayer");
            default -> false;
        };
    }

    /** Fuse only the native stream-to-iterator call, not getIndirectPassengers:
     * the Iterable remains lazy and a modded stream keeps its callbacks. */
    static void fusePassengerIterator(ClassNode entity) {
        MethodNode stream = null, lambda = null, helper = null;
        for (var m : entity.methods) {
            if (m.name.equals("getIndirectPassengersStream") && m.desc.equals("()Ljava/util/stream/Stream;")) stream = m;
            if (!m.desc.equals("()Ljava/util/Iterator;")) continue;
            if (m.name.equals("lambda$getIndirectPassengers$0")) lambda = m;
            if (m.name.equals("fabrolia$passengerIterator")) helper = m;
        }
        if (stream == null || lambda == null || helper == null || !stream.tryCatchBlocks.isEmpty()
                || (stream.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNCHRONIZED)) != Opcodes.ACC_PRIVATE) return;
        var ops = Arrays.stream(stream.instructions.toArray()).filter(i -> i.getOpcode() >= 0).toList();
        if (ops.size() != 6 || !load(ops.get(0), Opcodes.ALOAD, 0)
                || !(ops.get(1) instanceof FieldInsnNode f) || f.getOpcode() != Opcodes.GETFIELD
                || !f.owner.equals(entity.name) || !f.name.equals("passengers")
                || !call(ops.get(2), Opcodes.INVOKEVIRTUAL, "com/google/common/collect/ImmutableList", "stream", stream.desc)
                || ops.get(3).getOpcode() != Opcodes.INVOKEDYNAMIC
                || !call(ops.get(4), Opcodes.INVOKEINTERFACE, "java/util/stream/Stream", "flatMap",
                        "(Ljava/util/function/Function;)Ljava/util/stream/Stream;")
                || ops.get(5).getOpcode() != Opcodes.ARETURN) return;
        for (var op : lambda.instructions) {
            if (!call(op, Opcodes.INVOKEVIRTUAL, entity.name, stream.name, stream.desc)) continue;
            var next = op.getNext();
            if (!call(next, Opcodes.INVOKEINTERFACE, "java/util/stream/Stream", "iterator", helper.desc)) return;
            lambda.instructions.set(op, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, entity.name, helper.name, helper.desc));
            lambda.instructions.remove(next);
            return;
        }
    }

    static void fuseRead(ClassNode chunkMap) {
        for (MethodNode m : chunkMap.methods) {
            if (!proximityLoop(m)) continue;
            for (AbstractInsnNode n : m.instructions) {
                if (!call(n, Opcodes.INVOKEVIRTUAL, OWNER, "getAllPlayers", "()Ljava/util/Set;")) continue;
                // Raw adjacency: no alternate entry, saved Set or hook on the returned Set.
                var iterator = n.getNext();
                if (!call(iterator, Opcodes.INVOKEINTERFACE, "java/util/Set", "iterator", "()Ljava/util/Iterator;")) continue;
                if (!(instruction(iterator.getNext()) instanceof VarInsnNode store) || store.getOpcode() != Opcodes.ASTORE) continue;
                if (!forwardOnly(m, store)) continue;
                m.instructions.set(n, new MethodInsnNode(Opcodes.INVOKESTATIC, ROSTER, "iterator",
                        "(L" + OWNER + ";)Ljava/util/Iterator;", true));
                m.instructions.remove(iterator);
                break;
            }
        }
    }

    private static boolean forwardOnly(MethodNode m, VarInsnNode store) {
        for (AbstractInsnNode i : m.instructions) {
            if (!(i instanceof VarInsnNode v) || v == store || v.var != store.var) continue;
            if (v.getOpcode() != Opcodes.ALOAD) return false;
            var use = instruction(v.getNext());
            if (!call(use, Opcodes.INVOKEINTERFACE, ITERATOR, "hasNext", "()Z")
                    && !call(use, Opcodes.INVOKEINTERFACE, ITERATOR, "next", "()Ljava/lang/Object;")) return false;
        }
        return true;
    }

    private static AbstractInsnNode instruction(AbstractInsnNode n) {
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }

    private static boolean call(AbstractInsnNode n, int opcode, String owner, String name, String desc) {
        return n instanceof MethodInsnNode m && m.getOpcode() == opcode && m.owner.equals(owner)
                && m.name.equals(name) && m.desc.equals(desc);
    }
}
