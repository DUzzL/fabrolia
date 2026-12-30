package com.axalotl.fabrolia.common.compat.mobs;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.axalotl.fabrolia.common.compat.mobs.MobAnalysis.*;
import static org.objectweb.asm.Opcodes.*;

final class MobSavedData {
    static final int READ = 1, WRITE = 2, DIRTY = 4;
    private static final String STORAGE = MINECRAFT + "world/level/storage/SavedDataStorage";
    private static final String SERVER = MINECRAFT + "server/MinecraftServer";
    private static final String CODEC = "com/mojang/serialization/Codec";
    private final Map<String, Use> used = new LinkedHashMap<>();

    private static final class Use {
        int access, tick;
        Scope scope = Scope.UNKNOWN;
        boolean externalDirty;
    }

    void note(String owner, int access, boolean tick, boolean externalDirty) {
        var use = used.computeIfAbsent(owner, k -> new Use());
        use.access |= access;
        if (tick) use.tick |= access;
        use.externalDirty |= externalDirty;
    }

    static boolean lookup(MethodInsnNode call) {
        return call.owner.equals(STORAGE) && (call.name.equals("computeIfAbsent") || call.name.equals("get"));
    }

    void storage(String owner, MethodInsnNode access) {
        var use = used.computeIfAbsent(owner, k -> new Use());
        use.scope = scope(access, use.scope);
    }

    private static Scope scope(MethodInsnNode access, Scope result) {
        for (var op = access.getPrevious(); op != null; op = op.getPrevious()) {
            if (!(op instanceof MethodInsnNode call)) continue;
            if (lookup(call)) break;
            if (!call.name.equals("getDataStorage")) continue;
            var source = call.getPrevious();
            if (source instanceof VarInsnNode load && load.getOpcode() == ALOAD
                    && load.getPrevious() instanceof VarInsnNode store && store.getOpcode() == ASTORE
                    && store.var == load.var) source = store.getPrevious();
            boolean global = call.owner.equals(SERVER) || source instanceof MethodInsnNode world
                    && world.owner.equals(SERVER) && world.name.equals("overworld");
            Scope next = global ? Scope.GLOBAL : Scope.DIMENSION;
            return result == Scope.UNKNOWN || result == next ? next : Scope.MIXED;
        }
        return result;
    }

    List<DataUse> finish(MobAnalysis jar) {
        if (used.isEmpty()) return List.of();
        var result = new ArrayList<DataUse>();
        used.forEach((name, use) -> {
            var data = jar.own(name);
            for (var method : data.methods) {
                for (var op : method.instructions) {
                    if (op instanceof MethodInsnNode call && lookup(call)) use.scope = scope(call, use.scope);
                }
            }
            var refusal = use.externalDirty ? "dirty outside transaction" : prove(data).refusal();
            if (refusal == null && jar.splitDataAccess(data)) refusal = "split data access";
            result.add(new DataUse(name, use.scope, access(use.access), access(use.tick), refusal));
        });
        return List.copyOf(result);
    }

    private static String access(int flags) {
        if (flags == 0) return "none";
        String change = (flags & WRITE) != 0 ? "write" : "read";
        return (flags & DIRTY) != 0 ? change + "+dirty" : change;
    }

    static MobStateLock.Proof prove(ClassNode data) {
        for (var method : data.methods) {
            for (var op : method.instructions) {
                if (op instanceof MethodInsnNode call && call.owner.startsWith(MINECRAFT)) {
                    switch (call.name) {
                        case "getBiome", "getBlockState", "getChunk", "getBlockEntity" -> { return new MobStateLock.Proof("chunk: " + call.name); }
                        case "getEntity", "getPlayerList", "executeBlocking" -> { return new MobStateLock.Proof("world callback: " + call.name); }
                    }
                }
            }
        }
        if (!SAVED.equals(data.superName) || (data.access & ACC_FINAL) == 0 || data.nestHostClass != null
                || data.nestMembers != null && !data.nestMembers.isEmpty()) return new MobStateLock.Proof("open data class");
        for (var field : data.fields) {
            if ((field.access & ACC_STATIC) != 0) {
                if ((field.access & ACC_FINAL) == 0) return new MobStateLock.Proof("shared static");
            } else if ((field.access & ACC_PRIVATE) == 0 || field.desc.length() != 1) {
                return new MobStateLock.Proof("escaping or nested data");
            }
        }
        if (method(data, "isDirty", "()Z") != null || method(data, "setDirty", "()V") != null
                || method(data, "setDirty", "(Z)V") != null) return new MobStateLock.Proof("dirty callback");
        if (primitiveCodec(data) == null) return new MobStateLock.Proof("open codec");
        var sections = new ArrayList<MobStateLock.Section>();
        for (var method : data.methods) {
            if (method.name.equals("<clinit>") || method.name.equals("<init>")) continue;
            boolean touches = false;
            for (var op : method.instructions) {
                if (op instanceof FieldInsnNode f && f.owner.equals(data.name) && (f.getOpcode() == GETFIELD || f.getOpcode() == PUTFIELD)
                        || op instanceof MethodInsnNode call && dirty(data, call)) touches = true;
            }
            if (!touches) continue;
            if (!closed(data, method)) return new MobStateLock.Proof("may wait: " + method.name);
            sections.add(new MobStateLock.Section(method, method.instructions.getFirst(), method.instructions.getLast()));
        }
        return sections.isEmpty() ? new MobStateLock.Proof("no data access") : new MobStateLock.Proof(sections, null);
    }

    private static boolean dirty(ClassNode owner, MethodInsnNode call) {
        return (call.owner.equals(owner.name) || call.owner.equals(SAVED)) && call.name.equals("setDirty") && call.desc.equals("()V");
    }

    private static boolean closed(ClassNode owner, MethodNode method) {
        if ((method.access & (ACC_STATIC | ACC_SYNCHRONIZED)) != 0 || !method.tryCatchBlocks.isEmpty()
                || Type.getReturnType(method.desc).getSort() >= Type.ARRAY) return false;
        for (var arg : Type.getArgumentTypes(method.desc)) if (arg.getSort() >= Type.ARRAY) return false;
        for (var op : method.instructions) {
            if (op instanceof FieldInsnNode f) {
                if (!f.owner.equals(owner.name) || f.getOpcode() != GETFIELD && f.getOpcode() != PUTFIELD) return false;
            } else if (op instanceof MethodInsnNode call) {
                if (!dirty(owner, call)) return false;
            } else if (op instanceof JumpInsnNode jump) {
                if (method.instructions.indexOf(jump.label) <= method.instructions.indexOf(op)) return false;
            } else if (op.getOpcode() >= 0 && !(op instanceof InsnNode && op.getOpcode() < GETSTATIC || op instanceof VarInsnNode
                    || op instanceof IincInsnNode || op instanceof IntInsnNode && op.getOpcode() != NEWARRAY
                    || op instanceof LdcInsnNode c && c.cst instanceof Number)) return false;
        }
        return true;
    }

    static void bindCodec(ClassNode data, String hash) {
        var init = method(data, "<clinit>", "()V");
        var codec = primitiveCodec(data);
        var bind = new InsnList();
        bind.add(new LdcInsnNode(Type.getObjectType(data.name)));
        bind.add(new FieldInsnNode(GETSTATIC, data.name, codec.name, codec.desc));
        bind.add(new LdcInsnNode(hash));
        bind.add(new MethodInsnNode(INVOKESTATIC, Type.getInternalName(MobStateLock.class), "bind",
                "(Ljava/lang/Class;Ljava/lang/Object;Ljava/lang/String;)V"));
        init.instructions.insert(codec, bind);
        init.maxStack += 3;
    }

    private static FieldInsnNode primitiveCodec(ClassNode data) {
        var init = method(data, "<clinit>", "()V");
        if (init == null) return null;
        FieldInsnNode mapped = null;
        for (var op : init.instructions) {
            if (!(op instanceof FieldInsnNode field) || field.getOpcode() != PUTSTATIC || !field.desc.equals("L" + CODEC + ";")) continue;
            if (mapped != null || !field.owner.equals(data.name)
                    || !(op.getPrevious() instanceof MethodInsnNode map) || !map.name.equals("xmap")
                    || !(map.getPrevious() instanceof InvokeDynamicInsnNode encode)
                    || !(encode.getPrevious() instanceof InvokeDynamicInsnNode decode)
                    || !(decode.getPrevious() instanceof FieldInsnNode primitive) || !primitive.owner.equals(CODEC)
                    || !primitive.desc.equals("Lcom/mojang/serialization/codecs/PrimitiveCodec;")
                    || !encode.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory") || encode.bsmArgs.length < 2
                    || !(encode.bsmArgs[1] instanceof Handle h) || !h.getOwner().equals(data.name)) return null;
            var getter = method(data, h.getName(), h.getDesc());
            if (getter == null || !closed(data, getter)) return null;
            mapped = field;
        }
        return mapped;
    }
}
