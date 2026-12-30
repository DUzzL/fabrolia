package com.axalotl.fabrolia.common.compat.mobs;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import com.axalotl.fabrolia.common.compat.mobs.MobAnalysis.Transform;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import static org.objectweb.asm.Opcodes.*;

/** Only private, non-escaping fields. Reject the entire class before applying any partial plan. */
public final class MobRewrite {
    private static final Map<String, Transform> APPLIED = new ConcurrentHashMap<>();
    private static final String LOCAL = "Ljava/lang/ThreadLocal;";
    private static final int PRIVATE_STATIC = ACC_PRIVATE | ACC_STATIC;
    private static final Map<String, String> CONTAINERS = Map.of(
            "java/util/HashMap", "java/util/Map", "java/util/HashSet", "java/util/Set", "java/util/ArrayList", "java/util/List",
            "it/unimi/dsi/fastutil/ints/Int2IntOpenHashMap", "it/unimi/dsi/fastutil/ints/Int2IntMap",
            "it/unimi/dsi/fastutil/longs/Long2LongOpenHashMap", "it/unimi/dsi/fastutil/longs/Long2LongMap",
            "it/unimi/dsi/fastutil/ints/IntOpenHashSet", "it/unimi/dsi/fastutil/ints/IntSet",
            "it/unimi/dsi/fastutil/longs/LongOpenHashSet", "it/unimi/dsi/fastutil/longs/LongSet");
    private static final Set<String> SCRATCH = Set.of("org/joml/Vector3f", "org/joml/Vector3d", "net/minecraft/core/BlockPos$MutableBlockPos");

    private MobRewrite() {}

    public static Transform combine(Transform first, Transform second) {
        if (first.mode() != MobAnalysis.Mode.ROUTE) return first;
        if (second.mode() != MobAnalysis.Mode.ROUTE) return second;
        if (first.equals(second)) return first;
        var union = new TreeSet<>(first.fields());
        union.addAll(second.fields());
        return new Transform(first.target(), first.origin(), first.hash(), first.mode(), List.copyOf(union));
    }

    static boolean applied(Transform change) {
        var receipt = APPLIED.get(change.target());
        return change.equals(receipt) || change.mode() == MobAnalysis.Mode.ROUTE && receipt != null
                && receipt.mode() == change.mode() && receipt.origin().equals(change.origin())
                && receipt.fields().containsAll(change.fields());
    }

    static boolean canApply(ClassNode node, List<String> fields) {
        return plan(node, fields, new ArrayList<>());
    }

    public static boolean apply(ClassNode node, Transform change) {
        if (!node.name.replace('/', '.').equals(change.target())) return false;
        if (change.mode() == MobAnalysis.Mode.ROUTE) {
            if (!MobEffects.apply(node, change.fields())) return false;
        } else if (change.mode() == MobAnalysis.Mode.REWRITE) {
            var edits = new ArrayList<Runnable>();
            if (!plan(node, change.fields(), edits)) return false;
            edits.forEach(Runnable::run);
        } else {
            var proof = change.mode() == MobAnalysis.Mode.SAVED_DATA
                    ? MobSavedData.prove(node) : MobStateLock.prove(node, change.fields());
            if (proof.refusal() != null) return false;
            if (change.mode() == MobAnalysis.Mode.SAVED_DATA) MobSavedData.bindCodec(node, change.hash());
            MobStateLock.apply(proof.sections(), change.hash());
        }
        APPLIED.put(change.target(), change);
        return true;
    }

    private static boolean plan(ClassNode node, List<String> fields, List<Runnable> edits) {
        if (fields.isEmpty() || node.nestHostClass != null || node.nestMembers != null && !node.nestMembers.isEmpty()) return false;
        for (String name : fields) {
            var field = node.fields.stream().filter(f -> f.name.equals(name)).findFirst().orElse(null);
            if (field == null || (field.access & PRIVATE_STATIC) != PRIVATE_STATIC) return false;
            boolean number = field.desc.equals("I") || field.desc.equals("J");
            if (number ? !counter(node, field, edits) : !object(node, field, edits)) return false;
        }
        return true;
    }

    private static boolean matches(AbstractInsnNode op, ClassNode owner, FieldNode field) {
        return op instanceof FieldInsnNode f && f.owner.equals(owner.name) && f.name.equals(field.name) && f.desc.equals(field.desc);
    }

    /** No observed old or new value, no reset, and no conditional update. */
    private static boolean counter(ClassNode owner, FieldNode field, List<Runnable> edits) {
        if (field.value != null || (field.access & ACC_FINAL) != 0) return false;
        boolean wide = field.desc.equals("J");
        String atomic = "java/util/concurrent/atomic/Atomic" + (wide ? "Long" : "Integer");
        String desc = "L" + atomic + ";";
        boolean found = false;
        for (var method : owner.methods) {
            for (var op = method.instructions.getFirst(); op != null; op = op.getNext()) {
                if (!matches(op, owner, field)) continue;
                if (op.getOpcode() != GETSTATIC) return false;
                FieldInsnNode get = (FieldInsnNode) op;
                var one = op.getNext();
                if (one.getOpcode() == (wide ? LRETURN : IRETURN)) {
                    edits.add(() -> {
                        get.desc = desc;
                        method.instructions.insert(get, new MethodInsnNode(INVOKEVIRTUAL, atomic, "get", "()" + field.desc));
                    });
                    continue;
                }
                if (one.getOpcode() != (wide ? LCONST_1 : ICONST_1)) return false;
                var add = one.getNext();
                var put = add.getNext();
                if (add.getOpcode() != (wide ? LADD : IADD) || !matches(put, owner, field) || put.getOpcode() != PUTSTATIC) return false;
                found = true;
                edits.add(() -> {
                    get.desc = desc;
                    method.instructions.set(one, new MethodInsnNode(INVOKEVIRTUAL, atomic, "incrementAndGet", "()" + field.desc));
                    method.instructions.set(add, new InsnNode(wide ? POP2 : POP));
                    method.instructions.remove(put);
                });
                op = put;
            }
        }
        if (!found) return false;
        edits.add(() -> {
            field.desc = desc;
            field.access |= ACC_FINAL;
            var init = MobAnalysis.method(owner, "<clinit>", "()V");
            if (init == null) {
                init = new MethodNode(ACC_STATIC, "<clinit>", "()V", null, null);
                init.instructions.add(new InsnNode(RETURN));
                owner.methods.add(init);
            }
            var code = new InsnList();
            code.add(new TypeInsnNode(NEW, atomic));
            code.add(new InsnNode(DUP));
            code.add(new MethodInsnNode(INVOKESPECIAL, atomic, "<init>", "()V"));
            code.add(new FieldInsnNode(PUTSTATIC, owner.name, field.name, desc));
            init.instructions.insert(code);
            init.maxStack = Math.max(2, init.maxStack);
        });
        return true;
    }

    private static boolean object(ClassNode owner, FieldNode field, List<Runnable> edits) {
        if ((field.access & ACC_FINAL) == 0 || !field.desc.startsWith("L")) return false;
        String type = Type.getType(field.desc).getInternalName();
        boolean scratch = SCRATCH.contains(type);
        String api = CONTAINERS.getOrDefault(type, type);
        if (!scratch && !CONTAINERS.containsValue(api)) return false;
        String desc = scratch ? LOCAL : "L" + api + ";";
        boolean initialized = false;
        for (var method : owner.methods) {
            boolean reset = false;
            boolean straight = method.tryCatchBlocks.isEmpty();
            if (scratch) {
                for (var op : method.instructions) {
                    if (op instanceof JumpInsnNode || op instanceof TableSwitchInsnNode || op instanceof LookupSwitchInsnNode) straight = false;
                }
            }
            for (var op : method.instructions) {
                if (!matches(op, owner, field)) {
                    if (op instanceof InvokeDynamicInsnNode
                            || op instanceof MethodInsnNode call && !call.owner.equals(type)) reset = false;
                    continue;
                }
                FieldInsnNode access = (FieldInsnNode) op;
                if (op.getOpcode() == PUTSTATIC) {
                    if (initialized || !method.name.equals("<clinit>") || !(op.getPrevious() instanceof MethodInsnNode init)
                            || init.getOpcode() != INVOKESPECIAL || !init.name.equals("<init>") || !init.desc.equals("()V")
                            || init.getPrevious().getOpcode() != DUP || !(init.getPrevious().getPrevious() instanceof TypeInsnNode alloc)
                            || alloc.getOpcode() != NEW || !alloc.desc.equals(init.owner)) return false;
                    if (scratch ? !type.equals(init.owner) : !api.equals(CONTAINERS.get(init.owner))) return false;
                    initialized = true;
                    edits.add(() -> {
                        access.desc = desc;
                        if (scratch) {
                            method.instructions.remove(alloc);
                            method.instructions.remove(init.getPrevious());
                            method.instructions.set(init, supplier(type));
                            method.instructions.insertBefore(access, new MethodInsnNode(INVOKESTATIC, "java/lang/ThreadLocal",
                                    "withInitial", "(Ljava/util/function/Supplier;)Ljava/lang/ThreadLocal;"));
                        } else {
                            boolean jdk = api.startsWith("java/util/");
                            method.instructions.insertBefore(access, new MethodInsnNode(INVOKESTATIC,
                                    jdk ? "java/util/Collections" : api + "s", jdk ? "synchronized" + api.substring(10) : "synchronize",
                                    "(" + desc + ")" + desc));
                        }
                    });
                } else if (scratch) {
                    if (!straight) return false;
                    var next = op.getNext();
                    if (reset && next instanceof FieldInsnNode read && read.getOpcode() == GETFIELD && read.owner.equals(type)
                            && read.desc.length() == 1) {
                        // No object escapes via a coordinate read.
                    } else {
                        int args = 0;
                        while (literal(next)) { args++; next = next.getNext(); }
                        if (!(next instanceof MethodInsnNode call) || !call.owner.equals(type) || !call.name.equals("set")
                                || args != 3 || Type.getArgumentCount(call.desc) != 3 || call.getNext().getOpcode() != POP) return false;
                        reset = true;
                    }
                    edits.add(() -> {
                        access.desc = LOCAL;
                        method.instructions.insert(access, new TypeInsnNode(CHECKCAST, type));
                        method.instructions.insert(access, new MethodInsnNode(INVOKEVIRTUAL, "java/lang/ThreadLocal", "get", "()Ljava/lang/Object;"));
                    });
                } else {
                    // The backing implementation, null policy and order stay intact. No views, callbacks or iterators.
                    var next = op.getNext();
                    int arguments = 0;
                    while (literal(next)) {
                        arguments++;
                        next = next.getNext();
                        if (next instanceof MethodInsnNode box && box.getOpcode() == INVOKESTATIC && box.name.equals("valueOf")
                                && (box.owner.equals("java/lang/Integer") || box.owner.equals("java/lang/Long"))) next = next.getNext();
                    }
                    if (!(next instanceof MethodInsnNode call) || !call.owner.equals(type)
                            || !call.name.equals("put") && !call.name.equals("add") || Type.getArgumentCount(call.desc) != arguments
                            || call.getNext().getOpcode() != (Type.getReturnType(call.desc).getSize() == 2 ? POP2 : POP)) return false;
                    edits.add(() -> {
                        access.desc = desc;
                        call.owner = api;
                        call.itf = true;
                        call.setOpcode(INVOKEINTERFACE);
                    });
                }
            }
        }
        if (!initialized) return false;
        edits.add(() -> {
            field.desc = desc;
            if (scratch) field.signature = null;
            else if (field.signature != null) field.signature = field.signature.replace(type, api);
        });
        return true;
    }

    private static boolean literal(AbstractInsnNode op) {
        int code = op.getOpcode();
        return code >= ICONST_M1 && code <= SIPUSH || code >= ILOAD && code <= DLOAD
                || op instanceof LdcInsnNode c && (c.cst instanceof Number || c.cst instanceof String);
    }

    private static InvokeDynamicInsnNode supplier(String type) {
        var bootstrap = new Handle(H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                        + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;", false);
        return new InvokeDynamicInsnNode("get", "()Ljava/util/function/Supplier;", bootstrap,
                Type.getMethodType("()Ljava/lang/Object;"), new Handle(H_NEWINVOKESPECIAL, type, "<init>", "()V", false),
                Type.getMethodType("()L" + type + ";"));
    }
}
