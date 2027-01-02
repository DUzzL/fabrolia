package com.axalotl.fabrolia.common.utils;

import com.llamalad7.mixinextras.utils.MixinInternals;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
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
    private static final String ENTITY = "net/minecraft/world/entity/Entity";
    private static final String ENTITY_LOOKUP = "net/minecraft/world/level/entity/EntityLookup";
    private static final String OWNER = "net/minecraft/server/level/PlayerMap";
    private static final String ROSTER = "com/axalotl/fabrolia/common/utils/ProximityPlayerRoster";
    private static final String PLAIN_WALK = "com/axalotl/fabrolia/common/parallelised/utils/SelectorTypeTag$PlainWalk";
    private static final String FUNCTION_TAGS = "com/axalotl/fabrolia/common/regions/FunctionTags";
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
    @Override public void preApply(ITargetClassContext ctx) {}
    @Override public void export(MixinEnvironment env, String name, boolean force, ClassNode node) {}

    @Override public void postApply(ITargetClassContext ctx) {
        ClassNode target = ctx.getClassNode();
        if (!CHUNK_MAP.equals(target.name) && !ENTITY_LOOKUP.equals(target.name) && !ENTITY.equals(target.name)) return;
        if (!isLastMutatingExtension(MixinInternals.getExtensions().getActiveExtensions(), this)) return;
        switch (target.name) {
            case CHUNK_MAP -> fuseRead(target);
            case ENTITY_LOOKUP -> markPlainTypeWalk(target);
            case ENTITY -> {
                markPlainTypeWalk(target);
                trackCommandTags(target);
            }
        }
    }

    static boolean isLastMutatingExtension(List<IExtension> active, IExtension self) {
        int i = active.indexOf(self);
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

    /** Opt into type-narrowed selector walks only after MixinExtras confirms vanilla lookup/type bytecode. */
    public static void markPlainTypeWalk(ClassNode target) {
        boolean plain = ENTITY_LOOKUP.equals(target.name) ? plainLookup(target)
                : ENTITY.equals(target.name) && plainEntityType(target);
        if (!plain || target.interfaces.contains(PLAIN_WALK)) return;
        target.interfaces.add(PLAIN_WALK);
        if (target.signature != null) target.signature += "L" + PLAIN_WALK + ";";
    }

    /** Only the vanilla tag set and plain getters prove negative type and tag hints. */
    public static void trackCommandTags(ClassNode entity) {
        if (!plainGetter(entity, "entityTags", "()Ljava/util/Set;", "tags", "Ljava/util/Set;")
                || !plainGetter(entity, "getType", "()Lnet/minecraft/world/entity/EntityType;",
                        "type", "Lnet/minecraft/world/entity/EntityType;")) return;
        for (MethodNode method : entity.methods) {
            if (!method.name.equals("<init>")) continue;
            for (AbstractInsnNode node : method.instructions) {
                if (node instanceof FieldInsnNode store && store.getOpcode() == Opcodes.PUTFIELD
                        && store.owner.equals(entity.name) && store.name.equals("tags")
                        && store.getPrevious() instanceof MethodInsnNode init && init.owner.equals("java/util/HashSet")
                        && init.name.equals("<init>") && init.desc.equals("()V")
                        && init.getPrevious() != null && init.getPrevious().getOpcode() == Opcodes.DUP
                        && init.getPrevious().getPrevious() instanceof TypeInsnNode make
                        && make.getOpcode() == Opcodes.NEW && make.desc.equals(init.owner)) {
                    make.desc = init.owner = FUNCTION_TAGS;
                }
            }
        }
    }

    private static boolean plainEntityType(ClassNode entity) {
        if (!plainGetter(entity, "getType", "()Lnet/minecraft/world/entity/EntityType;",
                "type", "Lnet/minecraft/world/entity/EntityType;")) return false;
        MethodNode holder = uniqueNamed(entity, "typeHolder", "()Lnet/minecraft/core/Holder;");
        if (holder == null || hasTryCatch(holder)) return false;
        var ops = Arrays.stream(holder.instructions.toArray()).filter(i -> i.getOpcode() >= 0).toList();
        return ops.size() == 4
                && load(ops.get(0), Opcodes.ALOAD, 0)
                && field(ops.get(1), Opcodes.GETFIELD, entity.name, "type", "Lnet/minecraft/world/entity/EntityType;")
                && call(ops.get(2), Opcodes.INVOKEVIRTUAL, "net/minecraft/world/entity/EntityType",
                        "builtInRegistryHolder", "()Lnet/minecraft/core/Holder$Reference;")
                && ops.get(3).getOpcode() == Opcodes.ARETURN;
    }

    private static boolean plainGetter(ClassNode owner, String name, String desc, String field, String fieldDesc) {
        MethodNode m = uniqueNamed(owner, name, desc);
        if (m == null || hasTryCatch(m)) return false;
        var ops = Arrays.stream(m.instructions.toArray()).filter(i -> i.getOpcode() >= 0).toList();
        return ops.size() == 3
                && load(ops.get(0), Opcodes.ALOAD, 0)
                && field(ops.get(1), Opcodes.GETFIELD, owner.name, field, fieldDesc)
                && ops.get(2).getOpcode() == Opcodes.ARETURN;
    }

    private static boolean hasTryCatch(MethodNode m) {
        return m.tryCatchBlocks != null && !m.tryCatchBlocks.isEmpty();
    }

    private static MethodNode uniqueNamed(ClassNode owner, String name, String desc) {
        MethodNode found = null;
        for (MethodNode m : owner.methods) {
            if (!m.name.equals(name)) continue;
            if (!m.desc.equals(desc) || found != null) return null;
            found = m;
        }
        return found;
    }

    private static boolean field(AbstractInsnNode n, int opcode, String owner, String name, String desc) {
        return n instanceof FieldInsnNode f && f.getOpcode() == opcode && f.owner.equals(owner)
                && f.name.equals(name) && f.desc.equals(desc);
    }

    /** Only Fabrolia's two iterator setup wrappers may differ from vanilla in EntityLookup.getEntities. */
    private static boolean plainLookup(ClassNode lookup) {
        MethodNode walk = uniqueNamed(lookup, "getEntities",
                "(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/util/AbortableIterationConsumer;)V");
        if (walk == null || hasTryCatch(walk)) return false;
        int step = 0;
        for (AbstractInsnNode insn : walk.instructions) {
            if (insn.getOpcode() < 0) continue;
            if (insn instanceof MethodInsnNode call) {
                if (step == 0 && (call.owner.equals(lookup.name) && (call.name.contains("fabrolia$oldestFirst")
                        || call.name.contains("fabrolia$select"))
                        || call.owner.startsWith("com/llamalad7/mixinextras/sugar/")
                        || isLookupCollectionCall(call))) continue;
                String expected = switch (step++) {
                    case 0 -> "java/util/Iterator.hasNext()Z";
                    case 1 -> "java/util/Iterator.next()Ljava/lang/Object;";
                    case 2 -> "net/minecraft/world/level/entity/EntityTypeTest.tryCast(Ljava/lang/Object;)Ljava/lang/Object;";
                    case 3 -> "net/minecraft/util/AbortableIterationConsumer.accept(Ljava/lang/Object;)Lnet/minecraft/util/Continuation;";
                    case 4 -> "net/minecraft/util/Continuation.shouldAbort()Z";
                    default -> null;
                };
                if (!(call.owner + "." + call.name + call.desc).equals(expected)) return false;
            } else if (insn instanceof InvokeDynamicInsnNode indy) {
                if (step != 0 || !plainLookupOperation(lookup, indy)) return false;
            } else if (step == 0) {
                if (field(insn, Opcodes.GETFIELD, lookup.name, "byId", "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;")) continue;
                if (insn instanceof TypeInsnNode make && make.getOpcode() == Opcodes.NEW
                        && make.desc.startsWith("com/llamalad7/mixinextras/sugar/")) continue;
                switch (insn.getOpcode()) {
                    case Opcodes.ALOAD, Opcodes.ASTORE, Opcodes.CHECKCAST, Opcodes.DUP -> { }
                    default -> { return false; }
                }
            } else {
                switch (insn.getOpcode()) {
                    case Opcodes.ALOAD, Opcodes.ASTORE, Opcodes.CHECKCAST, Opcodes.IFEQ, Opcodes.IFNULL,
                         Opcodes.GOTO, Opcodes.RETURN -> { }
                    default -> { return false; }
                }
            }
        }
        return step == 5;
    }

    private static boolean isLookupCollectionCall(MethodInsnNode call) {
        return call(call, Opcodes.INVOKEINTERFACE, "it/unimi/dsi/fastutil/ints/Int2ObjectMap",
                "values", "()Lit/unimi/dsi/fastutil/objects/ObjectCollection;")
                || call(call, Opcodes.INVOKEINTERFACE, "it/unimi/dsi/fastutil/objects/ObjectCollection",
                "iterator", "()Lit/unimi/dsi/fastutil/objects/ObjectIterator;");
    }

    /** Reject another mod's @WrapOperation nested inside Fabrolia's Operation bridge. */
    private static boolean plainLookupOperation(ClassNode owner, InvokeDynamicInsnNode indy) {
        if (!"call".equals(indy.name) || indy.bsmArgs == null || indy.bsmArgs.length < 2
                || !(indy.bsmArgs[1] instanceof Handle target) || !owner.name.equals(target.getOwner())) return false;
        MethodNode bridge = null;
        for (MethodNode m : owner.methods) {
            if (m.name.equals(target.getName()) && m.desc.equals(target.getDesc())) {
                bridge = m;
                break;
            }
        }
        if (bridge == null || hasTryCatch(bridge)) return false;
        int calls = 0;
        for (AbstractInsnNode insn : bridge.instructions) {
            if (insn.getOpcode() < 0) continue;
            if (insn instanceof MethodInsnNode call) {
                if (call(call, Opcodes.INVOKESTATIC,
                        "com/llamalad7/mixinextras/injector/wrapoperation/WrapOperationRuntime",
                        "checkArgumentCount", "([Ljava/lang/Object;ILjava/lang/String;)V")) continue;
                if (!isLookupCollectionCall(call) || ++calls > 1) return false;
            } else {
                switch (insn.getOpcode()) {
                    case Opcodes.ALOAD, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.BIPUSH, Opcodes.LDC,
                         Opcodes.DUP, Opcodes.SWAP, Opcodes.POP, Opcodes.AALOAD, Opcodes.CHECKCAST,
                         Opcodes.ARETURN -> { }
                    default -> { return false; }
                }
            }
        }
        return calls == 1;
    }
}
